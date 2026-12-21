package cn.vectory.calwidget.ui.common

import kotlinx.coroutines.CancellationException

/** Map operational failures to a caller-provided fallback without swallowing cancellation. */
internal inline fun <T> mapFailure(error: Exception, fallback: () -> T): T {
    if (error is CancellationException) throw error
    return fallback()
}
