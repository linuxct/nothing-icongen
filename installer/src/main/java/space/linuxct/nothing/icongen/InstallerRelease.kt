package space.linuxct.nothing.icongen

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.android.apksig.ApkVerifier
import java.io.File

/** Only our own diagnostics may be displayed. Package metadata and ADB output are untrusted. */
internal class SetupProblem(val detail: String) : Exception()

internal data class InstallerRelease(val expected: WirelessPeer.Release, val installed: WirelessPeer.Release?) {
    enum class Action { INSTALL, UPDATE, SETUP }

    val action: Action = when {
        expected.signers.isEmpty() || expected.code <= 0 || expected.name.isBlank() ->
            throw SetupProblem("Invalid Installer release. Get the official APK from GitHub Releases.")
        installed == null -> Action.INSTALL
        installed.signers != expected.signers -> throw SetupProblem(
            "Installed IconGen has a different signature. Use the installer from its publisher. No changes were made.")
        installed == expected -> Action.SETUP
        installed.code >= expected.code || !newerName(expected.name, installed.name) -> throw SetupProblem(
            "This Installer can’t replace the installed version. Get the latest matching Installer. Downgrades aren’t supported.")
        else -> Action.UPDATE
    }

    fun validateArchive(packageName: String, archive: WirelessPeer.Release, verified: Set<String>) {
        if (packageName != WirelessPeer.GENERATOR || archive != expected || verified != expected.signers) {
            throw SetupProblem("The included APK doesn’t match this Installer. Get both from the same official release.")
        }
    }

    fun recheck(context: Context) {
        if (read(context) != this) throw SetupProblem("Installed IconGen changed. Review the current version and try again.")
    }

    fun requireInstalled(context: Context) {
        if (read(context).installed != expected) throw SetupProblem(
            "Android hasn’t confirmed this IconGen version. Check the installed version before retrying.")
    }

    /** Use a private, bounded snapshot of the immutable asset for both apksig and ADB sync. */
    fun verify(context: Context, file: File, checkActive: () -> Unit) {
        context.assets.openFd("IconGen.apk").use { asset ->
            require(asset.length in 1024L..AdbSyncTransfer.MAX_FILE_SIZE)
            asset.createInputStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        checkActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(file.length() == asset.length)
        }
        checkActive()
        val verified = ApkVerifier.Builder(file)
            .setMinCheckedPlatformVersion(Build.VERSION.SDK_INT)
            .setMaxCheckedPlatformVersion(Build.VERSION.SDK_INT)
            .build().verify()
        require(verified.isVerified)
        val info = requireNotNull(context.packageManager.getPackageArchiveInfo(file.absolutePath,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())))
        validateArchive(info.packageName, WirelessPeer.release(info),
            verified.signerCertificates.map { WirelessPeer.fingerprint(it.encoded) }.toSet())
    }

    companion object {
        /** Releases use dotted numeric names. Do not silently downgrade one with a larger build code. */
        private fun newerName(candidate: String, current: String): Boolean {
            val next = candidate.split('.').map { it.toLongOrNull() ?: return false }
            val old = current.split('.').map { it.toLongOrNull() ?: return false }
            for (index in 0 until maxOf(next.size, old.size)) {
                val order = (next.getOrNull(index) ?: 0L).compareTo(old.getOrNull(index) ?: 0L)
                if (order != 0) return order > 0
            }
            return false
        }

        fun read(context: Context): InstallerRelease {
            require(context.packageName == WirelessPeer.INSTALLER)
            val self = WirelessPeer.installed(context, WirelessPeer.INSTALLER)
            val installed = try {
                WirelessPeer.release(WirelessPeer.installed(context, WirelessPeer.GENERATOR))
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            return InstallerRelease(WirelessPeer.release(self), installed)
        }
    }
}
