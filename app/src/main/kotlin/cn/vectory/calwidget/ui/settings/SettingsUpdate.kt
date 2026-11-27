package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.AppSettings
import cn.vectory.calwidget.data.settings.SettingsRepository
import kotlinx.coroutines.CancellationException

/** 设置页共用的持久化入口：捕获非取消异常并转为用户可见提示（DataStore 写入失败等）。 */
internal suspend fun SettingsRepository.updateReporting(
    onError: (String) -> Unit,
    transform: (AppSettings) -> AppSettings,
) {
    try {
        update(transform)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError("保存失败：${e.message ?: e.javaClass.simpleName}")
    }
}
