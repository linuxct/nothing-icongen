package space.linuxct.nothing.icongen

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Process
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowSigningInfo

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], shadows = [WirelessAdbAccessTest.NumericInetAddresses::class])
class WirelessPairingImportTest {
    @Test fun onlyTheSameSignedInstallerUidCanTransferOnceAndItCannotReplaceAPairing() {
        val context: Application = RuntimeEnvironment.getApplication()
        val pm = shadowOf(context.packageManager)
        val uid = Process.myUid() + 1
        val service = Robolectric.buildService(WirelessPairingImportService::class.java).create()
        val remote = IWirelessSetup.Stub.asInterface(service.get().onBind(Intent()))
        val file = WirelessAdbAccess.identityFile(context)
        val original = AdbIdentity.load(context)
        val bytes = file.readBytes()
        assertTrue(file.delete())
        var reads = 0
        val source = object : IWirelessIdentity.Stub() {
            override fun take(): ByteArray { reads++; return bytes.clone() }
        }
        val info = pm.getInternalMutablePackageInfo(context.packageName)
        fun signature(value: Int) = Shadow.newInstanceOf(SigningInfo::class.java).also {
            Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(value.toByte()))))
        }
        info.signingInfo = signature(1)
        fun setInstaller(signer: Int, code: Long = info.longVersionCode) {
            pm.installPackage(PackageInfo().apply {
                packageName = WirelessPeer.INSTALLER
                applicationInfo = ApplicationInfo().apply { packageName = WirelessPeer.INSTALLER; this.uid = uid }
                versionName = info.versionName
                setLongVersionCode(code)
                signingInfo = signature(signer)
            })
        }
        fun adopt() = remote.adopt(source, "127.0.0.1", 37001)
        try {
            ShadowBinder.setCallingUid(uid)
            setInstaller(2)
            assertThrows(SecurityException::class.java) { adopt() }
            setInstaller(1, info.longVersionCode + 1)
            assertThrows(SecurityException::class.java) { adopt() }
            setInstaller(1)
            ShadowBinder.setCallingUid(uid + 1)
            assertThrows(SecurityException::class.java) { adopt() }
            assertEquals(0, reads)
            assertFalse(WirelessAdbAccess.hasIdentity(context))
            ShadowBinder.setCallingUid(uid)
            assertTrue(adopt())
            assertFalse(adopt())
            assertEquals(1, reads)
            assertArrayEquals(original.certificate.encoded, AdbIdentity.load(context).certificate.encoded)
            assertTrue(remote.status() and IWirelessSetup.HAS_IDENTITY != 0)
        } finally {
            bytes.fill(0)
            file.delete()
            ShadowBinder.setCallingUid(Process.myUid())
            service.destroy()
        }
    }
}
