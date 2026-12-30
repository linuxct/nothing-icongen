package space.linuxct.nothing.icongen

import android.app.Application
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PackReplacementTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val pack = PackageChangeReceiver.PACK_PACKAGE
    private val archive get() = File(app.filesDir, "pending_iconpack.apk")
    private val pm get() = shadowOf(app.packageManager)

    private fun info(code: Long, signer: Int?) = PackageInfo().apply {
        packageName = pack
        applicationInfo = ApplicationInfo().apply { packageName = pack }
        setLongVersionCode(code)
        if (signer != null) signingInfo = Shadow.newInstanceOf(SigningInfo::class.java).also {
            Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(signer.toByte()))))
        }
    }

    @Before fun setUp() {
        for (name in listOf("install_state", "build_queue", "permission_setup")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        BuildCoordinator.reset()
        pm.setCanRequestPackageInstalls(false)
        pm.installPackage(info(42, 1))
        archive.writeText("fixture")
        pm.setPackageArchiveInfo(archive.path, info(43, 2))
    }

    @After fun tearDown() {
        archive.delete()
        app.getSystemService(JobScheduler::class.java).cancelAll()
        IconPackInstaller.statusListener = null
        BuildCoordinator.reset()
    }

    @Test fun onlyConfirmedMismatchOffersRemovalAndCancellationKeepsTheOldPack() {
        IconPackInstaller.install(app, archive, 1, "pack-source")
        assertTrue(IconPackInstaller.needsReplacement(app))
        assertTrue(IconPackInstaller.hasPendingOperation(app))
        assertNull(IconPackInstaller.pendingApk(app))
        assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(app.packageManager.packageInstaller.mySessions.isEmpty())
        val intent = requireNotNull(IconPackInstaller.replacementIntent(app))
        assertEquals(Intent.ACTION_DELETE, intent.action)
        assertEquals("package:$pack", intent.dataString)
        BuildCoordinator.reset()
        IconPackInstaller.restoreState(app)
        assertTrue(IconPackInstaller.needsReplacement(app))
        assertEquals(BuildCoordinator.Phase.WAITING_PERMISSION, BuildCoordinator.state.phase)
        IconPackInstaller.resumePendingInstall(app)
        assertTrue(app.packageManager.packageInstaller.mySessions.isEmpty())
        BuildCoordinator.stopAll(app)
        assertNull(IconPackInstaller.replacementIntent(app))
        assertFalse(IconPackInstaller.hasPendingOperation(app))
        assertTrue(ThemeRefreshController.isPackInstalled(app))
    }

    @Test fun removalWhileAwayRecoversTheExactSavedApkThroughTheOrdinaryPermissionGate() {
        IconPackInstaller.install(app, archive, 1, "pack-source")
        assertTrue(IconPackInstaller.needsReplacement(app))
        pm.removePackage(pack)
        BuildCoordinator.reset()
        IconPackInstaller.restoreState(app)
        assertFalse(IconPackInstaller.needsReplacement(app))
        assertNull(IconPackInstaller.replacementIntent(app))
        assertEquals(archive, IconPackInstaller.pendingApk(app))
        assertNull(IconPackInstaller.pendingReapply(app))
        val prefs = app.getSharedPreferences("install_state", Context.MODE_PRIVATE)
        assertEquals("pack-source", prefs.getString("build_fingerprint", null))
        assertEquals(1L, prefs.getLong("build_request", 0))
    }

    @Test fun matchingMissingAndChangedSignersCannotCauseUninstallation() {
        for (signer in listOf(1, null)) {
            pm.setPackageArchiveInfo(archive.path, info(43, signer))
            IconPackInstaller.install(app, archive)
            assertFalse(IconPackInstaller.needsReplacement(app))
            assertNull(IconPackInstaller.replacementIntent(app))
        }
        pm.setPackageArchiveInfo(archive.path, info(43, 2))
        IconPackInstaller.install(app, archive)
        assertTrue(IconPackInstaller.needsReplacement(app))
        pm.installPackage(info(42, 2))
        assertNull(IconPackInstaller.replacementIntent(app))
    }
}
