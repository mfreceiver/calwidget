package cn.vectory.calwidget.ui.settings

/**
 * 同步页定位门控（契约 §6：带 focus 进入时把对应卡片滚到可见位置，只定位一次，未知值忽略）。
 *
 * 定位请求只有在两件事同时成立后才会被消耗：
 * 1. 状态已加载——首帧 [SyncUiState] 尚未读到本地同步状态时，目标卡片（如联系人冲突行）可能根本未挂载；
 * 2. 目标节点已完成布局——否则 `bringIntoView()` 无处可滚，请求却被白白消耗。
 *
 * 请求一旦被消耗即清除：从子页返回或配置变更后不会再次滚动。纯逻辑、无 Compose 依赖，便于 JVM 单测。
 */
internal class SyncFocusLocator(requested: Boolean) {
    private var pending: Boolean = requested

    /** 是否仍有一次未消耗的定位请求。 */
    val isPending: Boolean get() = pending

    /**
     * 判断此刻是否应当执行定位；返回 true 的同时消耗本次请求，之后不再返回 true。
     * 未带定位参数进入（[requested] 为 false）时永远不定位。
     */
    fun consume(stateLoaded: Boolean, targetLaidOut: Boolean): Boolean {
        if (!pending) return false
        if (!stateLoaded || !targetLaidOut) return false
        pending = false
        return true
    }
}
