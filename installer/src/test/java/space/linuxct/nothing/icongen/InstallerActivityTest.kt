package space.linuxct.nothing.icongen

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.widget.Button
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.view.allViews
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class InstallerActivityTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val pm get() = shadowOf(app.packageManager)
    private fun signature(value: Int) = Shadow.newInstanceOf(SigningInfo::class.java).also {
        Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(value.toByte()))))
    }

    @Test fun launcherIntentsCannotGrantAccessInstallOrTransferPairing() {
        pm.getInternalMutablePackageInfo(app.packageName).signingInfo = signature(1)
        val input = Intent(Intent.ACTION_MAIN).putExtra("secure", true).putExtra("transfer", true)
            .putExtra("install", true).putExtra("apk", "untrusted.apk")
        val activity = Robolectric.buildActivity(InstallerActivity::class.java, input).setup()
        try {
            val views = activity.get().window.decorView.allViews.toList()
            assertTrue(views.filterIsInstance<TextView>().any { it.text.contains("Not installed") })
            val choices = views.filterIsInstance<CompoundButton>()
            assertEquals(setOf("Secure settings", "System settings", "Use this pairing for updates"),
                choices.map { it.contentDescription }.toSet())
            assertFalse(choices.any { it.isChecked })
            choices.single { it.contentDescription == "System settings" }.toggle()
            assertEquals(listOf("System settings"), choices.filter { it.isChecked }.map { it.contentDescription })
            assertNull(shadowOf(app).nextStartedService)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse(WirelessAdbAccess.hasIdentity(app))
        } finally { activity.pause().stop().destroy() }
    }

    @Test fun differentPublisherBlocksSetupBeforePairing() {
        pm.getInternalMutablePackageInfo(app.packageName).signingInfo = signature(1)
        pm.installPackage(PackageInfo().apply {
            packageName = WirelessPeer.GENERATOR
            versionName = "1.0.0.1"
            setLongVersionCode(1)
            signingInfo = signature(2)
        })
        val activity = Robolectric.buildActivity(InstallerActivity::class.java).setup()
        try {
            val views = activity.get().window.decorView.allViews.filter { it.isShown }.toList()
            assertTrue(views.filterIsInstance<TextView>().any { it.text.contains("different signature") })
            assertTrue(views.filterIsInstance<Button>().any { it.text == "Check again" })
            assertFalse(views.filterIsInstance<CompoundButton>().any())
            assertNull(shadowOf(app).nextStartedService)
        } finally { activity.pause().stop().destroy() }
    }
}
