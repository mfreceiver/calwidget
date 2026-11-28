package cn.vectory.calwidget.ui.quickcreate

import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import cn.vectory.calwidget.di.AppGraph
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class QuickCreateRequest(
    val date: String?,
    val time: String?,
    val calendarId: String?,
    val sessionId: String = UUID.randomUUID().toString(),
)

/** 日历导航项与挂件 Activity 各自持有一个宿主，配置变化期间保留当前会话。 */
internal class QuickCreateHost(private val handle: SavedStateHandle) : ViewModel() {
    private val current = MutableStateFlow(handle.get<Bundle>(REQUEST)?.let {
        QuickCreateRequest(it.getString("date"), it.getString("time"), it.getString("calendar"), checkNotNull(it.getString("id")))
    })
    val request = current.asStateFlow()
    private var store: ViewModelStore? = null
    private var editor: QuickCreateViewModel? = null
    private var nextRequest: QuickCreateRequest? = null

    fun open(request: QuickCreateRequest) {
        if (editor?.isSaving == true) {
            nextRequest = request
            return
        }
        replace(request)
    }

    private fun replace(request: QuickCreateRequest?) {
        store?.clear()
        store = null
        editor = null
        handle.remove<Bundle>(DRAFT)
        handle[REQUEST] = request?.let { bundleOf("id" to it.sessionId, "date" to it.date, "time" to it.time, "calendar" to it.calendarId) }
        current.value = request
    }

    fun editor(request: QuickCreateRequest): QuickCreateViewModel = editor ?: run {
        val sessionStore = ViewModelStore().also { store = it }
        ViewModelProvider(sessionStore, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                QuickCreateViewModel(AppGraph.events, AppGraph.calendars, AppGraph.settingsRepository, handle, request) as T
        })[QuickCreateViewModel::class.java].also { editor = it }
    }

    fun close(sessionId: String, saved: Boolean = false): Boolean {
        if (current.value?.sessionId != sessionId || editor?.isSaving == true) return false
        if (!saved && editor?.saved?.value != null) return false
        val next = nextRequest
        nextRequest = null
        replace(next)
        return next == null
    }

    override fun onCleared() {
        store?.clear()
    }

    companion object {
        private const val REQUEST = "quick_create_request"
        internal const val DRAFT = "quick_create_draft"
    }
}
