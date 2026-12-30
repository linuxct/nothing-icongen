package space.linuxct.nothing.icongen

import android.content.Context

internal object WirelessSetupFeedback {
    const val authorized = "Wireless ADB authorization confirmed for IconGen updates. Settings permissions were not changed. Return to IconGen and retry the update with Wireless debugging enabled."

    fun post(context: Context, title: String, message: String, success: Boolean, pairOnly: Boolean) {
        if (success && !pairOnly) BackgroundMonitorService.sync(context, refresh = true)
        val kind = if (success) IconPackBuildService.ResultKind.SUCCESS else IconPackBuildService.ResultKind.ERROR
        IconPackBuildService.postResult(context, title, message, kind)
    }
}
