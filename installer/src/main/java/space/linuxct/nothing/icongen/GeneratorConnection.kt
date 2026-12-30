package space.linuxct.nothing.icongen

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Only the verified, explicit generator service can pull one identity during this call. */
internal class GeneratorConnection(private val context: Context, private val release: InstallerRelease) {
    private val component = ComponentName(WirelessPeer.GENERATOR, WirelessPeer.SERVICE)

    fun <T> connected(block: (IWirelessSetup) -> T): T {
        release.requireInstalled(context)
        val service = context.packageManager.getServiceInfo(component, 0)
        require(service.exported && service.permission == WirelessPeer.PERMISSION)
        val ready = CountDownLatch(1)
        var remote: IWirelessSetup? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (name == component) remote = IWirelessSetup.Stub.asInterface(binder)
                ready.countDown()
            }
            override fun onNullBinding(name: ComponentName) = ready.countDown()
            override fun onServiceDisconnected(name: ComponentName) = ready.countDown()
            override fun onBindingDied(name: ComponentName) = ready.countDown()
        }
        val intent = Intent().setComponent(component).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        try {
            check(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
            check(ready.await(15, TimeUnit.SECONDS))
            release.requireInstalled(context)
            return block(checkNotNull(remote))
        } finally {
            context.unbindService(connection)
        }
    }

    fun transfer(service: IWirelessSetup, endpoint: WirelessAdbEndpoint, checkActive: () -> Unit): Boolean {
        val identity = WirelessAdbAccess.identityFile(context)
        require(identity.length() in 1..AdbIdentity.MAX_BYTES.toLong())
        val bytes = identity.readBytes()
        val available = AtomicBoolean(true)
        val source = object : IWirelessIdentity.Stub() {
            override fun take(): ByteArray {
                // Authenticate the actual remote UID even if a package changed during bind.
                WirelessPeer.enforceCaller(context, WirelessPeer.GENERATOR)
                checkActive()
                if (!available.compareAndSet(true, false)) throw SecurityException("Pairing transfer expired")
                return bytes
            }
        }
        return try {
            checkActive()
            release.requireInstalled(context)
            val adopted = service.adopt(source, requireNotNull(endpoint.address.hostAddress), endpoint.port)
            if (adopted) {
                check(!available.get() && service.status() and IWirelessSetup.HAS_IDENTITY != 0)
                // Only discard the sender’s key after durable acceptance. No installer is needed to update.
                if (!identity.delete()) throw SetupProblem("Pairing saved in IconGen. Remove Installer to delete its local copy.")
                context.getSharedPreferences(WirelessSetupService.PREFS, Context.MODE_PRIVATE).edit().clear().apply()
            }
            adopted
        } finally {
            available.set(false)
            bytes.fill(0)
        }
    }
}
