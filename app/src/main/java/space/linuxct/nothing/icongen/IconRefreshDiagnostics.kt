package space.linuxct.nothing.icongen

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.time.Instant

/** Keep the last actual mode transition separate from startup, install and manual refreshes. */
internal object IconRefreshDiagnostics {
    private const val DETECTED = "mode_changed_at"
    private const val DARK = "mode_dark"
    private const val DEFERRED = "refresh_deferred"
    private const val RESULT = "refresh_result"

    private fun prefs(context: Context) = context.getSharedPreferences("theme_refresh", Context.MODE_PRIVATE)

    fun detected(context: Context, dark: Boolean) {
        prefs(context).edit().putLong(DETECTED, System.currentTimeMillis()).putBoolean(DARK, dark)
            .remove(RESULT).remove(DEFERRED).apply()
    }

    fun pending(context: Context): Long? {
        val prefs = prefs(context)
        if (prefs.contains(RESULT) || !prefs.contains(DETECTED)) return null
        return prefs.getLong(DETECTED, 0)
    }

    fun deferred(context: Context) {
        if (pending(context) != null) prefs(context).edit().putBoolean(DEFERRED, true).apply()
    }

    /** Called on the service main thread. A previous refresh can finish after a newer change. */
    fun finish(context: Context, event: Long?, result: String) {
        if (event != null && pending(context) == event) prefs(context).edit().putString(RESULT, result).apply()
    }

    /** Only these fields go to the clipboard. No build logs, app inventory or wireless identity. */
    fun report(context: Context): String = buildString {
        fun version(pkg: String): String = try {
            val info = context.packageManager.getPackageInfo(pkg, 0)
            "${info.versionName ?: "unknown"} (${info.longVersionCode})"
        } catch (_: PackageManager.NameNotFoundException) {
            "not installed"
        }
        val installed = ThemeRefreshController.isPackInstalled(context)
        val prefs = prefs(context)
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("OS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.DISPLAY} / ${Build.VERSION.INCREMENTAL}")
        appendLine("Nothing Launcher: ${version(NothingLauncherCompatibility.PACKAGE)}")
        appendLine("IconGen: ${version(context.packageName)}")
        appendLine("Pack installed: $installed")
        appendLine("Pack selected: ${installed && IconPackSelector.isSelected(context)}")
        appendLine("Theme changes: ${if (ThemeRefreshController.isEnabled(context)) "on" else "off"}")
        if (!prefs.contains(DETECTED)) {
            append("Last theme change: none recorded")
        } else {
            val mode = if (prefs.getBoolean(DARK, false)) "dark" else "light"
            val deferred = prefs.getBoolean(DEFERRED, false)
            appendLine("Last theme change: $mode at ${Instant.ofEpochMilli(prefs.getLong(DETECTED, 0))}")
            appendLine("Deferred until unlock: $deferred")
            append("Theme refresh: ").append(prefs.getString(RESULT, null) ?: if (deferred) "waiting for unlock" else "pending")
        }
    }
}
