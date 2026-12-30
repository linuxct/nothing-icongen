package space.linuxct.nothing.icongen

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible

/** Launcher intents never supply an APK, options, credentials or authorization to install. */
class InstallerActivity : AppCompatActivity() {
    private val controller by viewModels<InstallerController>()
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val prefs by lazy { getSharedPreferences(WirelessSetupService.PREFS, MODE_PRIVATE) }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> render() }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed && notificationsAvailable()) startPairing() else render()
    }
    private lateinit var ui: LucentUi
    private lateinit var version: TextView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var options: LinearLayout
    private lateinit var primary: Button
    private lateinit var pairAgain: Button
    private lateinit var developer: View
    private lateinit var guidance: View
    private lateinit var open: Button
    private var release: InstallerRelease? = null
    private var problem = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = LucentUi(this)
        val root = ui.screen(this)
        ui.header(root, "IconGen Installer", "On this phone · Android 17 · arm64")
        val card = ui.card()
        version = ui.text("", 18f)
        status = ui.text("", 14f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ui.ink)
        }
        ui.add(card, version)
        ui.add(card, status, 10)
        ui.add(card, progress, 12)
        ui.add(root, card, 20)

        options = ui.column()
        val selected = controller.choices
        ui.toggle(options, "Secure settings", "Allow IconGen to change secure Android settings to apply rebuilt icons.", selected.secure, first = true) {
            controller.choices = controller.choices.copy(secure = it)
            render()
        }
        ui.toggle(options, "System settings", "Allow IconGen to change system settings for theme refresh.", selected.system) {
            controller.choices = controller.choices.copy(system = it)
            render()
        }
        ui.toggle(options, "Use this pairing for updates", "Move the ADB key into IconGen once. An existing key won’t be replaced.", selected.transfer, last = true) {
            controller.choices = controller.choices.copy(transfer = it)
            render()
        }
        ui.add(options, ui.text("All three are optional. Unselected permissions stay unchanged. Automatic icon refresh requires both Settings permissions.", 13f, muted = true), 12)
        ui.add(root, options, 20)

        primary = ui.button("Start pairing", primary = true) {
            when {
                controller.state.value?.busy == true -> controller.cancel()
                WirelessSetupService.isRunning(this) -> WirelessSetupService.stop(this)
                release == null -> review()
                controller.state.value?.complete == true && release?.action == InstallerRelease.Action.SETUP -> openGenerator()
                !WirelessAdbAccess.hasIdentity(this) -> requestPairing()
                else -> release?.let { controller.start(it) }
            }
        }
        ui.add(root, primary, 18)
        pairAgain = ui.button("Pair again") {
            if (controller.state.value?.complete == true && release?.action == InstallerRelease.Action.SETUP) {
                controller.state.value = InstallerController.State()
            } else requestPairing()
        }
        open = ui.button("Open IconGen") { openGenerator() }
        ui.add(root, pairAgain, 10)
        ui.add(root, open, 10)
        developer = ui.row("Open Developer options", "Enable Wireless debugging to reconnect. Turn it off when done.") { openDeveloperSettings() }
        ui.add(root, developer, 12)
        guidance = ui.card().also { steps ->
            ui.add(steps, ui.text("Pair on trusted Wi-Fi", 17f))
            ui.add(steps, ui.text("1. If Developer options is hidden, tap Build number seven times in Settings → About phone.", muted = true), 12)
            ui.add(steps, ui.text("2. Start pairing and allow notifications. Enable Wireless debugging, then choose Pair device with pairing code.", muted = true), 12)
            ui.add(steps, ui.text("3. Keep the dialog open. Expand Installer’s notification and reply with the six digits. Return here when pairing finishes.", muted = true), 12)
            ui.add(steps, ui.text("Setup stops after three minutes. Pairing grants powerful debugging access. To revoke it, forget IconGen under Wireless debugging.", 13f, muted = true), 16)
        }
        ui.add(root, guidance, 16)
        controller.state.observe(this) { if (it.busy) render() else review() }
    }

    override fun onResume() {
        super.onResume()
        notifications.cancel(WirelessSetupFeedback.RESULT_ID)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        review()
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        super.onPause()
    }

    private fun review() {
        release = try {
            InstallerRelease.read(this)
        } catch (error: Exception) {
            problem = (error as? SetupProblem)?.detail ?: "Couldn’t verify installed app signatures. Check the official releases and retry."
            null
        }
        render()
    }

    private fun render() {
        val work = controller.state.value ?: return
        val pairing = WirelessSetupService.isRunning(this)
        val busy = work.busy || pairing
        val saved = WirelessAdbAccess.hasIdentity(this)
        val current = release
        val same = current?.action == InstallerRelease.Action.SETUP
        val complete = work.complete && same
        val available = notificationsAvailable()
        val ready = !busy && current != null && !complete
        version.text = when (current?.action) {
            InstallerRelease.Action.INSTALL -> "IconGen ${current.expected.name} · Not installed"
            InstallerRelease.Action.UPDATE -> "Update IconGen ${current.installed!!.name} to ${current.expected.name}"
            InstallerRelease.Action.SETUP -> "IconGen ${current.expected.name} · Installed"
            null -> "Installation unavailable"
        }
        status.text = when {
            work.busy -> work.message
            current == null -> problem
            pairing -> WirelessSetupService.status(this)
            work.message.isNotEmpty() -> work.message
            !saved && !available -> "Allow notifications to enter the pairing code without leaving Settings. Pairing alone won’t install anything."
            !saved -> WirelessSetupService.status(this)
            else -> "${WirelessSetupService.status(this)}\n\nInstaller will reconnect before making changes. Leave Wireless debugging on."
        }
        progress.isVisible = busy
        options.isVisible = ready
        primary.text = when {
            work.busy -> "Stop setup"
            pairing -> "Stop pairing"
            current == null -> "Check again"
            complete -> "Open IconGen"
            !saved && !available -> "Enable pairing notifications"
            !saved -> "Start pairing"
            same -> "Reconnect and apply access"
            current.action == InstallerRelease.Action.UPDATE -> "Update IconGen"
            else -> "Install IconGen"
        }
        primary.isEnabled = !ready || !saved || !same || controller.choices.any
        pairAgain.isVisible = complete || (ready && saved)
        pairAgain.text = when {
            complete -> "Review access"
            available -> "Pair again"
            else -> "Enable notifications to pair again"
        }
        open.isVisible = ready && same
        developer.isVisible = !work.busy && current != null
        guidance.isVisible = !work.busy && current != null && !complete
    }

    private fun notificationsAvailable() = notifications.areNotificationsEnabled() &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
        notifications.getNotificationChannel(WirelessSetupService.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun requestPairing() {
        if (notificationsAvailable()) return startPairing()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!prefs.getBoolean("asked_notifications", false) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            prefs.edit().putBoolean("asked_notifications", true).apply()
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val settings = if (notifications.areNotificationsEnabled()) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, WirelessSetupService.CHANNEL)
        } else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        try {
            startActivity(settings.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun startPairing() {
        controller.state.value = InstallerController.State()
        if (WirelessSetupService.start(this, pairOnly = true)) openDeveloperSettings()
    }

    private fun openDeveloperSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            status.text = "Open Settings → Developer options → Wireless debugging."
        }
    }

    private fun openGenerator() {
        try {
            checkNotNull(release).requireInstalled(this)
            startActivity(Intent(Intent.ACTION_MAIN).setClassName(WirelessPeer.GENERATOR, "${WirelessPeer.GENERATOR}.MainActivity"))
        } catch (_: Exception) {
            review()
            status.text = "Couldn’t open IconGen. Check whether it’s enabled and try again."
        }
    }
}
