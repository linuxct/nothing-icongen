package space.linuxct.nothing.icongen

import android.app.AppOpsManager
import android.app.Service
import android.content.Intent
import android.os.IBinder

/** Signature-protected, write-only pairing handoff. No command execution or credential export. */
class WirelessPairingImportService : Service() {
    private val binder = object : IWirelessSetup.Stub() {
        override fun status(): Int {
            WirelessPeer.enforceCaller(this@WirelessPairingImportService, WirelessPeer.INSTALLER)
            val grants = WirelessGrantStatus.read(this@WirelessPairingImportService)
            var flags = 0
            if (grants.secureSettings) flags = flags or IWirelessSetup.SECURE_SETTINGS
            if (grants.writeSettings && grants.writeSettingsMode == AppOpsManager.MODE_ALLOWED) {
                flags = flags or IWirelessSetup.SYSTEM_SETTINGS
            }
            if (WirelessAdbAccess.hasIdentity(this@WirelessPairingImportService)) {
                flags = flags or IWirelessSetup.HAS_IDENTITY
            }
            return flags
        }

        override fun adopt(source: IWirelessIdentity, host: String, port: Int): Boolean {
            val app = this@WirelessPairingImportService
            WirelessPeer.enforceCaller(app, WirelessPeer.INSTALLER)
            if (WirelessAdbAccess.hasIdentity(app)) return false
            try {
                val endpoint = WirelessAdbEndpoint.parse(host, port.toString())
                val bytes = source.take()
                try {
                    if (!AdbIdentity.adoptIfAbsent(app, bytes)) return false
                    WirelessAdbAccess.remember(app, endpoint)
                    return true
                } finally {
                    bytes.fill(0)
                }
            } catch (_: Exception) {
                // Don't marshal key-store errors, addresses or remote callback failures into Binder logs.
                throw IllegalStateException("Unable to save pairing")
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = binder
}
