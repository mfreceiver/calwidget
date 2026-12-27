package cn.vectory.calwidget.ui.calendar

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import java.time.LocalDate

// 保留 Pager 的样条衰减、速度判向和单页限制。慢拖过三分之一即可翻页，松手从当前速度无回弹地吸附。
@Composable
internal fun calendarFlingBehavior(state: PagerState) = PagerDefaults.flingBehavior(
    state = state,
    snapPositionalThreshold = 1f / 3f,
    snapAnimationSpec = spring(stiffness = 700f, visibilityThreshold = 1f),
)

/**
 * 「今」/ 外部跳转的三个分支（月、周 Pager 共用，docs/DESIGN.md §7.1）：
 * - 静止且已对齐在目标页：没有新的滚动、不会有属于本次请求的落页回调，直接选中目标日期且不留目标；
 * - 已有滚动（拖动 / 回弹 / 无障碍翻页）恰好对齐在目标页：锚点仍是上一次落定的页，现在点选会被按旧网格拒绝，
 *   记下目标交给这次滚动的落页——落在目标页就选中它，被带到别的页就按普通翻页处理；
 * - 跨页：只负责滑动，选中目标由落页回调完成；被手势接管时按普通翻页处理。
 *
 * [landing] 是该 Pager 自己持有的目标日期：用户开始拖动即丢弃，只随「今」发起的那次滚动的落页带回一次。
 * 目标与请求都不跨界面重建保留：Pager 离开组合（切换视图 / 改周首日）时目标随之消失。
 */
@Composable
internal fun ApplyPagerJump(
    pagerState: PagerState,
    jump: LocalDate?,
    pageFor: (LocalDate) -> Int,
    landing: MutableState<LocalDate?>,
    onSamePage: (LocalDate) -> Unit,
    onPageSettled: (page: Int, target: LocalDate?) -> Unit,
    onJumpConsumed: () -> Unit,
) {
    LaunchedEffect(jump) {
        val date = jump ?: return@LaunchedEffect
        val page = pageFor(date)
        var completed = false
        try {
            if (pagerState.currentPage == page && pagerState.currentPageOffsetFraction == 0f) {
                // 已经对齐在目标页：与 animateScrollToPage 的提前返回条件完全相同，保证只要进入下面的动画分支就一定会开始一次新的滚动。
                if (pagerState.isScrollInProgress) {
                    landing.value = date
                    completed = true
                } else {
                    landing.value = null
                    onSamePage(date)
                }
            } else {
                landing.value = date
                pagerState.animateScrollToPage(page, animationSpec = tween(260, easing = FastOutSlowInEasing))
                // 正常滑到目标页：立刻按本次请求上报落页并消费目标（拖动接管已把目标清掉，这里带回的就是普通翻页）。
                val target = landing.value
                landing.value = null
                onPageSettled(page, target)
                completed = true
            }
        } finally {
            // 滑动没能开始或没能正常结束（切换视图 / 改周首日使本 Pager 被替换、协程在赋值与滑动之间被取消）就丢弃目标；
            // 依附已有滚动的分支正常结束（completed 为 true）：目标留给那次滚动的落页。
            if (!completed) landing.value = null
            onJumpConsumed()
        }
    }
}
