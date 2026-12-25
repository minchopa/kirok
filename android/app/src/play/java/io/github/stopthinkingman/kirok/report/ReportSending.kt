package io.github.stopthinkingman.kirok.report

import android.content.Context

/** The Play source set sends no error reports: no address, no worker, no switch. */
object ReportSending {
    const val offered = false

    fun afterStart(context: Context) = Unit
    fun soon(context: Context) = Unit
    fun cancel(context: Context) = Unit
}
