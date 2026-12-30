package space.linuxct.nothing.icongen

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class Choices(val secure: Boolean = false, val system: Boolean = false, val transfer: Boolean = false) {
    val grants = (if (secure) IWirelessSetup.SECURE_SETTINGS else 0) or
        (if (system) IWirelessSetup.SYSTEM_SETTINGS else 0)
    val any = grants != 0 || transfer

    fun grantsConfirmed(status: Int) = status and grants == grants

    fun describe(status: Int) = buildString {
        if (secure) append(if (status and IWirelessSetup.SECURE_SETTINGS != 0) "Secure settings granted. " else "Secure settings not granted. ")
        if (system) append(if (status and IWirelessSetup.SYSTEM_SETTINGS != 0) "System settings allowed. " else "System settings not allowed. ")
    }
}

/** Pairing runs in the bounded foreground service. Installation starts only on a separate user tap. */
internal class InstallerController(private val app: Application) : AndroidViewModel(app) {
    data class State(val message: String = "", val busy: Boolean = false, val complete: Boolean = false)
    val state = MutableLiveData(State())
    var choices = Choices()
    private val main = Handler(Looper.getMainLooper())
    private var operation: Operation? = null

    fun start(release: InstallerRelease) {
        if (operation != null || WirelessSetupService.isRunning(app)) return
        val work = Operation(release, choices)
        operation = work
        state.value = State("Checking the included APK and signing certificate…", busy = true)
        main.postDelayed(work.timeout, 240_000)
        work.thread.start()
    }

    fun cancel() = operation?.cancel("Setup stopped.")

    override fun onCleared() {
        cancel()
    }

    private inner class Operation(private val release: InstallerRelease, private val selected: Choices) {
        private val client = WirelessAdbClient(app)
        @Volatile private var cancelled: String? = null
        private var committed = false
        private var confirmed = false
        private var receipt = ""
        private var recovery = "Couldn’t verify the included APK. Check free space and download the official Installer again."
        val timeout = Runnable { cancel("Setup timed out.") }
        val thread = Thread({ run() }, "IconGen-install")

        fun cancel(message: String) {
            cancelled = message
            client.cancel(message)
            thread.interrupt()
        }

        private fun checkActive() {
            if (cancelled != null) throw CancellationException()
        }

        private fun stage(message: String, onFailure: String) {
            checkActive()
            recovery = onFailure
            main.post { if (operation === this) state.value = State(receipt + message, busy = true) }
        }

        private fun run() {
            val result = try {
                val file = File.createTempFile("icongen-", ".apk", app.cacheDir)
                try {
                    release.verify(app, file, ::checkActive)
                    release.recheck(app)
                    stage("Connecting to this phone…", "Couldn’t connect. Check trusted Wi-Fi and Wireless debugging, then retry. If Android forgot Installer, pair again.")
                    val endpoint = discover()
                    checkActive()
                    client.authorize(endpoint)
                    if (release.action != InstallerRelease.Action.SETUP) {
                        stage("Sending the verified APK to Android…", "Transfer failed. Check free space and Wireless debugging, then retry.")
                        client.install(endpoint, file) {
                            release.recheck(app)
                            stage("Waiting for Android to finish installing…", "Android didn’t confirm installation.")
                            committed = true
                        }
                    }
                    release.requireInstalled(app)
                    confirmed = true
                    receipt = "IconGen ${release.expected.name} is installed. "
                    if (selected.any) setup(endpoint)
                    State(receipt + "Turn off Wireless debugging when finished. You can remove Installer.", complete = true)
                } finally {
                    file.delete()
                }
            } catch (_: WirelessAdbInstallRejectedException) {
                State("Android rejected installation. Check available storage and device policy, then retry.")
            } catch (error: Exception) {
                val message = cancelled ?: (error as? SetupProblem)?.detail ?: recovery
                val outcome = when {
                    committed && !confirmed -> " Android may still finish. Check the installed version before retrying."
                    confirmed && selected.any -> " Check access in IconGen before retrying."
                    else -> ""
                }
                State(receipt + message + outcome)
            } catch (_: LinkageError) {
                State("Installer couldn’t load its libraries. Use the official arm64 release on a supported phone.")
            }
            main.post {
                main.removeCallbacks(timeout)
                operation = null
                state.value = result
            }
        }

        private fun discover(): WirelessAdbEndpoint {
            val ready = CountDownLatch(1)
            var endpoint: WirelessAdbEndpoint? = null
            val discovery = WirelessAdbDiscovery(app, main, onEndpoint = { kind, value ->
                if (kind == WirelessAdbDiscovery.Kind.CONNECT && value != null && endpoint == null) {
                    endpoint = value
                    ready.countDown()
                }
            }, onFailure = {})
            main.post { if (cancelled == null) discovery.start() }
            return try {
                if (ready.await(8, TimeUnit.SECONDS)) checkNotNull(endpoint)
                else checkNotNull(WirelessAdbAccess.lastEndpoint(app))
            } finally {
                main.post { discovery.stop() }
            }
        }

        private fun setup(endpoint: WirelessAdbEndpoint) {
            stage("Checking selected access…", "Couldn’t reach IconGen. Open it once, return here and retry setup.")
            val connection = GeneratorConnection(app, release)
            connection.connected { service ->
                checkActive()
                var status = service.status()
                if (!selected.grantsConfirmed(status)) {
                    stage("Applying selected Settings access…", "Couldn’t confirm the requested permissions.")
                    try {
                        client.grantInstalled(endpoint,
                            selected.secure && status and IWirelessSetup.SECURE_SETTINGS == 0,
                            selected.system && status and IWirelessSetup.SYSTEM_SETTINGS == 0,
                        ) { release.requireInstalled(app) }
                    } finally {
                        status = service.status()
                        receipt += selected.describe(status)
                    }
                    if (!selected.grantsConfirmed(status)) throw SetupProblem("Check device policy or use Settings access in IconGen.")
                } else receipt += selected.describe(status)
                if (selected.transfer) {
                    stage("Saving the pairing in IconGen…", "Couldn’t confirm pairing transfer. Retry or pair inside IconGen.")
                    receipt += when {
                        status and IWirelessSetup.HAS_IDENTITY != 0 -> "IconGen kept its existing identity. "
                        connection.transfer(service, endpoint, ::checkActive) -> "Pairing moved to IconGen for future updates. "
                        else -> "IconGen kept its existing identity. "
                    }
                }
            }
        }
    }
}
