package space.linuxct.nothing.icongen

import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.app.job.JobScheduler
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.res.Configuration
import android.os.Process
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.core.view.allViews
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class IconRefreshTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val pack = PackageChangeReceiver.PACK_PACKAGE

    @Before fun setUp() {
        BuildCoordinator.reset()
        for (name in listOf("install_state", "build_queue", "permission_setup", "theme_refresh")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        OnboardingState.markComplete(app)
        AppUpdateChecker.setEnabled(app, false)
        for (name in listOf(pack, NothingLauncherCompatibility.PACKAGE)) {
            shadowOf(app.packageManager).installPackage(PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply { packageName = name }
                setLongVersionCode(50006012)
                versionName = "5.0.6"
            })
        }
        Settings.System.putString(app.contentResolver, "nothing_icon_pack", pack)
    }

    @After fun tearDown() {
        app.getSystemService(JobScheduler::class.java).cancelAll()
        BuildCoordinator.reset()
    }

    private fun access(allowed: Boolean) {
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_WRITE_SETTINGS,
            Process.myUid(), app.packageName, if (allowed) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED)
    }

    @Test fun homeOpensLauncherWithoutPermissionOrBuildAndUpdatesOnReturn() {
        Settings.System.putString(app.contentResolver, "nothing_icon_pack", "user.choice")
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val home = activity.get().window.decorView
            val button = home.allViews.filterIsInstance<Button>().single { it.text == "Choose in launcher" }
            button.performClick()
            val intent = shadowOf(activity.get()).nextStartedActivity
            assertEquals("com.nothing.launcher.icon_pack_picker", intent.action)
            assertEquals(NothingLauncherCompatibility.PACKAGE, intent.`package`)
            assertNull(app.getSystemService(JobScheduler::class.java).getPendingJob(BuildCoordinator.JOB_ID))
            activity.pause()
            Settings.System.putString(app.contentResolver, "nothing_icon_pack", pack)
            activity.resume()
            assertEquals("Update icon pack", button.text.toString())
        } finally { activity.pause().stop().destroy() }
    }

    @Test fun buildDetailsCopyOnlyTheVisibleDeviceAndRefreshReport() {
        ThemeRefreshController.setEnabled(app, false)
        BuildCoordinator.update { it.copy(error = "DO NOT COPY build details /private/path") }
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            activity.get().window.decorView.allViews.single { it.contentDescription == "More options" }.performClick()
            val menu = ShadowDialog.getLatestDialog().window!!.decorView.allViews.filterIsInstance<TextView>().toList()
            assertTrue(menu.any { it.text == "Refresh icons" })
            val details = menu.single { it.text == "Build details" }
            ((details.parent as android.view.View).parent as android.view.View).performClick()
            val dialog = ShadowDialog.getLatestDialog().window!!.decorView
            dialog.allViews.filterIsInstance<Button>().single { it.text == "Copy diagnostics" }.performClick()
            val copied = app.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
            assertTrue(dialog.allViews.filterIsInstance<TextView>().any { it.text.toString() == copied })
            assertTrue(copied.contains("Nothing Launcher: 5.0.6 (50006012)"))
            assertTrue(copied.contains("Pack installed: true\nPack selected: true"))
            assertTrue(copied.contains("Last theme change: none recorded"))
            assertFalse(copied.contains("DO NOT COPY"))
        } finally { activity.pause().stop().destroy() }
    }

    @Test fun detectedChangesRetainUnlockDeferralAndFailuresAcrossLaterUnrelatedRefreshes() {
        access(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        val service = Robolectric.buildService(BackgroundMonitorService::class.java).create().startCommand(0, 1)
        try {
            val current = app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val dark = current != Configuration.UI_MODE_NIGHT_YES
            fun change(toDark: Boolean) = service.get().onConfigurationChanged(Configuration().apply {
                uiMode = if (toDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            })
            assertTrue(IconRefreshDiagnostics.report(app).contains("none recorded"))
            change(dark)
            val first = requireNotNull(IconRefreshDiagnostics.pending(app))
            assertTrue(IconRefreshDiagnostics.report(app).contains("Theme refresh: waiting for unlock"))
            IconRefreshDiagnostics.finish(app, first, "completed")
            assertTrue(IconRefreshDiagnostics.report(app).contains("Deferred until unlock: true\nTheme refresh: completed"))
            access(false)
            change(!dark)
            ThemeRefreshController.recordStatus(app, "unrelated install")
            val report = IconRefreshDiagnostics.report(app)
            assertTrue(report.contains("Deferred until unlock: false\nTheme refresh: failed (Settings access missing)"))
            assertFalse(report.contains("unrelated install"))
        } finally { service.destroy() }
    }
}
