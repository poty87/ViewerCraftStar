package io.github.poty87.viewercraftstar

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.Build

/**
 * La finestra in modalità HDR finché c'è a schermo almeno una foto con gain map (JPEG Ultra HDR): lo schermo può allora
 * mostrare le luci più chiare del bianco normale. Un contatore, perché il visore tiene composte anche le pagine accanto.
 */
object HdrWindow {
    private var count = 0

    fun acquire(activity: Activity) { count++; apply(activity) }

    fun release(activity: Activity) { count = maxOf(0, count - 1); apply(activity) }

    private fun apply(activity: Activity) {
        if (Build.VERSION.SDK_INT < 34) return
        val mode = if (count > 0) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
        if (activity.window.colorMode != mode) activity.window.colorMode = mode
    }

    fun activityOf(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
