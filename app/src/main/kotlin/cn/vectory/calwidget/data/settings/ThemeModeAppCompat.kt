package cn.vectory.calwidget.data.settings

import androidx.appcompat.app.AppCompatDelegate
import cn.vectory.calwidget.core.model.ThemeMode

/**
 * 主题设置 → AppCompat 夜间模式。
 *
 * AppCompat 夜间模式只用于让 `values-night` 等 Android 资源（窗口背景、悬浮卡片底色）与 Compose 配色一致；
 * Compose 侧始终直接按 [ThemeMode] 选择配色。设置后 Activity 自身的配置（`isSystemInDarkTheme`）即与目标一致：
 * 「跟随系统」映射为 FOLLOW_SYSTEM，由 AppCompat 按系统状态应用。
 */
fun ThemeMode.toAppCompatNightMode(): Int = when (this) {
    ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
    ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
}

/**
 * 进程内首次同步：仅当 AppCompat 尚未指定默认夜间模式时，按已持久化的主题设置设置一次。
 *
 * 必须在任何 Activity 创建之前（`Application.onCreate`）调用——此时 [AppCompatDelegate.setDefaultNightMode]
 * 不会触发 recreate。切勿在 Compose 组合阶段（如 `LaunchedEffect`）调用：设置流的首帧占位值与随后的真实值不同，
 * 每次重建都会先按占位值再按真实值切换夜间模式，而 AppCompat 1.7.0 在 Activity 已创建时通过 recreate 应用变更，
 * 二者相互触发形成无限重建。用户在设置页修改主题时由 `ViewSettingsViewModel` 持久化成功后即时同步。
 */
fun applyAppCompatNightModeOnce(themeMode: ThemeMode) {
    if (AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_UNSPECIFIED) {
        AppCompatDelegate.setDefaultNightMode(themeMode.toAppCompatNightMode())
    }
}
