package space.linuxct.nothing.icongen

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import java.security.MessageDigest

/** Current signers only. Neither past rotation certificates nor a shared UID authorize IPC. */
internal object WirelessPeer {
    const val GENERATOR = "space.linuxct.nothing.icongen"
    const val INSTALLER = "$GENERATOR.installer"
    const val SERVICE = "$GENERATOR.WirelessPairingImportService"
    const val PERMISSION = "$GENERATOR.permission.ADOPT_PAIRING"

    data class Release(val name: String, val code: Long, val signers: Set<String>)

    fun fingerprint(certificate: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(certificate).joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    fun release(info: PackageInfo): Release {
        require(info.sharedUserId == null)
        val signers = info.signingInfo?.apkContentsSigners.orEmpty().map { fingerprint(it.toByteArray()) }.toSet()
        require(signers.isNotEmpty())
        return Release(requireNotNull(info.versionName), info.longVersionCode, signers)
    }

    fun installed(context: Context, packageName: String): PackageInfo = context.packageManager.getPackageInfo(
        packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
    )

    /** Called on the Binder thread for *each* request, not in Service.onBind (which runs as us). */
    fun enforceCaller(context: Context, expected: String) {
        val uid = Binder.getCallingUid()
        val valid = try {
            val peer = installed(context, expected)
            peer.packageName == expected && peer.applicationInfo?.uid == uid &&
                release(peer) == release(installed(context, context.packageName))
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
        if (!valid) throw SecurityException("Unauthorized setup caller")
    }
}
