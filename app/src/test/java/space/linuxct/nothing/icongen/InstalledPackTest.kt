package space.linuxct.nothing.icongen

import android.app.Application
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.graphics.drawable.Drawable
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowUserManager.UserState

/** Exercise a real generated inventory through the durable queue, without running native AAPT. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], shadows = [
    LauncherOnlyAppfilterTest.HardLinkLinux::class, InstalledPackTest.Profiles::class,
    InstalledPackTest.UnreadableActivity::class,
])
class InstalledPackTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val queue get() = prefs("build_queue")
    private val pack = IconPackAssembler.PACKAGE_NAME
    private lateinit var root: File
    private lateinit var signature: Signature

    @Implements(LauncherApps::class)
    class Profiles {
        var activity: LauncherActivityInfo? = null
        @Implementation fun getProfiles() = listOf(Process.myUserHandle())
        @Implementation fun getActivityList(packageName: String?, user: UserHandle) = listOfNotNull(activity)
    }

    @Implements(LauncherActivityInfo::class)
    class UnreadableActivity {
        @Implementation fun getComponentName() = ComponentName("example.background", "example.background.New")
        @Implementation fun getLabel(): CharSequence = "Broken app"
        @Implementation fun getIcon(density: Int): Drawable = throw IllegalStateException("Unreadable artwork")
    }

    @Before fun setUp() {
        for (name in listOf("build_queue", "install_state", "auto_update", "package_monitor", "icon_preparation",
            "onboarding", "iconpack_versions")) prefs(name).edit().clear().commit()
        BuildCoordinator.reset()
        OnboardingState.markComplete(context)
        root = File(context.cacheDir, "installed-pack").apply { mkdirs() }
        val source = File(root, "source.apk").apply { writeText("readable source") }
        for (name in listOf(context.packageName, NothingLauncherCompatibility.PACKAGE)) {
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = name
                versionName = "5.0"
                applicationInfo = ApplicationInfo().apply { packageName = name; sourceDir = source.path }
            })
        }
        shadowOf(context.getSystemService(UserManager::class.java)).setUserState(
            Process.myUserHandle(), UserState.STATE_RUNNING_UNLOCKED)
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val subject = X500Name("CN=Installed pack test")
        val certificate = JcaX509CertificateConverter().getCertificate(JcaX509v3CertificateBuilder(
            subject, BigInteger.ONE, Date(0), Date(4_102_444_800_000L), subject, key.public)
            .build(JcaContentSignerBuilder("SHA256withRSA").build(key.private)))
        val password = "iconpack".toCharArray()
        KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("iconpack", key.private, password, arrayOf(certificate))
            File(context.filesDir, "iconpack-keystore.jks").outputStream().use { store(it, password) }
        }
        signature = Signature(certificate.encoded)
    }

    @After fun tearDown() {
        context.getSystemService(JobScheduler::class.java).cancelAll()
        BuildCoordinator.reset()
        root.deleteRecursively()
        File(context.filesDir, "iconpack-keystore.jks").delete()
        ThemeColors.invalidate()
    }

    private fun install(index: String, signer: Signature = signature) {
        val apk = File(root, "installed.apk")
        ZipOutputStream(apk.outputStream()).use {
            it.putNextEntry(ZipEntry(PackContents.INDEX))
            it.write(index.toByteArray())
            it.closeEntry()
        }
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pack
            setLongVersionCode(42)
            applicationInfo = ApplicationInfo().apply { packageName = pack; sourceDir = apk.path; publicSourceDir = apk.path }
            signingInfo = Shadow.newInstanceOf(SigningInfo::class.java).also {
                shadowOf(it).setSignatures(arrayOf(signer))
            }
        })
    }

    private fun baseline() {
        val resources = File(root, "manual")
        IconGeneratorEngine.generate(context, resources, false, PackageChangeMonitor.identities(context),
            BuildCoordinator.cancellation(context), ArrayList())
        install(File(resources, PackContents.INDEX).readText())
        BuildCoordinator.reset()
    }

    private fun startUpdate() {
        PackageChangeMonitor.observeCurrent(context)
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "example.background"
            setLongVersionCode(9)
        })
        PackageChangeMonitor.reconcile(context)
        queue.edit().remove("defer_until").commit()
    }

    @Test fun backgroundOnlyUpdateDoesNotReloadLauncherEvenWhenSelected() {
        baseline()
        Settings.System.putString(context.contentResolver, "nothing_icon_pack", pack)
        startUpdate()
        BuildCoordinator.runPending(context) { false }
        assertEquals(BuildCoordinator.Phase.DONE, BuildCoordinator.state.phase)
        assertEquals(1L, queue.getLong("completed", 0))
        assertNull(IconPackInstaller.pendingReapply(context))
        assertFalse(IconPackInstaller.hasPendingOperation(context))
    }

    @Test fun matchingUpdateSettlesOnlyItsSourceSnapshotAndRefreshesWithoutCompilingOrInstalling() {
        baseline()
        Settings.System.putString(context.contentResolver, "nothing_icon_pack", pack)
        val version = prefs("iconpack_versions").getLong("last_code", 0)
        PackageChangeMonitor.observeCurrent(context)
        val launcher = shadowOf(context.packageManager).getInternalMutablePackageInfo(NothingLauncherCompatibility.PACKAGE)
        launcher.lastUpdateTime++
        PackageChangeMonitor.reconcile(context)
        queue.edit().remove("defer_until").commit()
        val snapshot = PackageChangeMonitor.identities(context)
        BuildCoordinator.runPending(context) { false }
        assertEquals(BuildCoordinator.state.error, BuildCoordinator.Phase.DONE, BuildCoordinator.state.phase)
        assertEquals(1L, queue.getLong("completed", 0))
        assertEquals(PackageChangeMonitor.fingerprint(snapshot), prefs("package_monitor").getString("installed_fingerprint", null))
        assertTrue(DirtyIconQueue.snapshot(context).entries.isEmpty())
        assertEquals(version, prefs("iconpack_versions").getLong("last_code", 0))
        assertFalse(queue.contains("last_pack_install_uptime"))
        assertFalse(IconPackInstaller.hasPendingOperation(context))
        assertEquals(42L, IconPackInstaller.pendingReapplyVersion(context))
        assertFalse(IconPackInstaller.needsLauncherPreparation(context))

        IconPackInstaller.completeReapply(context, requireNotNull(IconPackInstaller.pendingReapply(context)))
        Settings.System.putString(context.contentResolver, "nothing_icon_pack", "another.pack")
        BuildCoordinator.start(context, "package:another")
        queue.edit().remove("defer_until").commit()
        BuildCoordinator.runPending(context) { false }
        assertEquals(BuildCoordinator.Phase.DONE, BuildCoordinator.state.phase)
        assertEquals(2L, queue.getLong("completed", 0))
        assertNull(IconPackInstaller.pendingReapply(context))
        assertEquals(version, prefs("iconpack_versions").getLong("last_code", 0))
    }

    @Test fun manualBuildCoalescedWithMatchingAutomaticUpdateStillReachesCompilation() {
        baseline()
        BuildCoordinator.start(context, "ui")
        startUpdate()
        assertEquals(2L, queue.getLong("requested", 0))
        stopAt(BuildCoordinator.Phase.COMPILING)
        assertNull(IconPackInstaller.pendingReapply(context))
        assertNull(prefs("package_monitor").getString("installed_fingerprint", null))
    }

    @Test fun stoppingBeforeComparisonCannotPublishSuccessOrARefresh() {
        baseline()
        Settings.System.putString(context.contentResolver, "nothing_icon_pack", pack)
        startUpdate()
        stopAt(BuildCoordinator.Phase.GENERATING)
        assertNull(IconPackInstaller.pendingReapply(context))
        assertNull(prefs("package_monitor").getString("installed_fingerprint", null))
    }

    private fun stopAt(phase: BuildCoordinator.Phase) {
        val listener: (BuildCoordinator.State) -> Unit = { if (it.phase == phase) BuildCoordinator.stopAll(context) }
        BuildCoordinator.addListener(listener)
        try { BuildCoordinator.runPending(context) { false } } finally { BuildCoordinator.removeListener(listener) }
        assertEquals(BuildCoordinator.state.error, BuildCoordinator.Phase.STOPPED, BuildCoordinator.state.phase)
    }

    @Test fun skippedNewActivityCannotTurnARenderFailureIntoAnInstalledMatch() {
        baseline()
        startUpdate()
        Shadow.extract<Profiles>(context.getSystemService(LauncherApps::class.java)).activity =
            Shadow.newInstanceOf(LauncherActivityInfo::class.java)
        BuildCoordinator.runPending(context) { false }
        assertEquals(BuildCoordinator.Phase.FAILED, BuildCoordinator.state.phase)
        assertNull(prefs("package_monitor").getString("installed_fingerprint", null))
        assertFalse(DirtyIconQueue.snapshot(context).entries.isEmpty())
        assertFalse(IconPackInstaller.hasPendingOperation(context))
    }

    @Test fun newerUpdateDuringComparisonKeepsItsOwnGenerationAndThePendingRefreshUnclaimed() {
        baseline()
        Settings.System.putString(context.contentResolver, "nothing_icon_pack", pack)
        startUpdate()
        val onProgress: (BuildCoordinator.State) -> Unit = {
            if (it.phase == BuildCoordinator.Phase.GENERATING) BuildCoordinator.start(context, "package:next")
        }
        BuildCoordinator.addListener(onProgress)
        try { BuildCoordinator.runPending(context) { false } } finally { BuildCoordinator.removeListener(onProgress) }
        assertEquals(2L, queue.getLong("requested", 0))
        assertEquals(0L, queue.getLong("completed", 0))
        assertEquals(BuildCoordinator.Phase.QUEUED, BuildCoordinator.state.phase)
        assertNull(IconPackInstaller.pendingReapply(context))
        assertNull(prefs("package_monitor").getString("installed_fingerprint", null))
    }

    @Test fun incompleteProfileCannotBeMistakenForAnUnchangedPack() {
        baseline()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserState(
            Process.myUserHandle(), UserState.STATE_RUNNING_LOCKED)
        startUpdate()
        BuildCoordinator.runPending(context) { false }
        assertEquals(BuildCoordinator.Phase.FAILED, BuildCoordinator.state.phase)
        assertFalse(IconPackInstaller.hasPendingOperation(context))
        assertNull(IconPackInstaller.pendingReapply(context))
        assertNull(prefs("package_monitor").getString("installed_fingerprint", null))
        assertFalse(DirtyIconQueue.snapshot(context).entries.isEmpty())
    }

    @Test fun newerUninstalledOutputCannotHideADayNightOrComponentChange() {
        val light = File(root, "light.png").apply { writeText("light") }
        val dark = File(root, "dark.png").apply { writeText("dark") }
        val first = IconPackAssembler.PackEntry("example/example.One", "One", light, dark)
        val second = first.copy(componentName = "example/example.Two")
        val resources = File(root, "candidate")
        fun prepare(vararg entries: IconPackAssembler.PackEntry) = IconPackAssembler.prepareUnlessInstalled(
            context, resources, entries.toList(), BuildCoordinator.cancellation(context), emptyMap(), automatic = true)
        assertNull(prepare(first, second))
        val index = File(resources, PackContents.INDEX).readText()
        install(index)
        assertEquals(42L, prepare(second, first))
        assertNull(prepare(first))
        assertNull(prepare(first, second.copy(componentName = "example/example.TWO")))
        dark.writeText("night only")
        assertNull(prepare(first, second))
        // A failed or declined installation leaves exactly this candidate on disk.
        assertNull(prepare(first, second))
        dark.writeText("dark")
        light.writeText("day only")
        assertNull(prepare(first, second))
        light.writeText("light")
        assertEquals(42L, prepare(first, second))
        install(index, Signature(byteArrayOf(1, 2, 3)))
        assertNull(prepare(first, second))
        install("truncated")
        assertNull(prepare(first, second))
        shadowOf(context.packageManager).removePackage(pack)
        assertNull(prepare(first, second))
    }
}
