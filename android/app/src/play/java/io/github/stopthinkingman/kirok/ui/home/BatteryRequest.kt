package io.github.stopthinkingman.kirok.ui.home

import android.content.Context
import android.content.Intent
import android.provider.Settings

/** The Play edition may not ask directly: it opens the list where the user finds the app. */
object BatteryRequest {
    const val DIRECT = false

    fun open(context: Context) {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
