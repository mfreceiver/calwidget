package cn.vectory.calwidget.ui.calendar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.time.YearMonth

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun YearPicker(
    year: Int,
    bounds: ClosedRange<YearMonth>,
    onSettle: (Int) -> Unit,
    onSelect: (YearMonth) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val paging = remember(bounds) { YearPaging(bounds) }
    // 重建时以 ViewModel 保存的落定年份为准。
    val pager = remember(paging) { PagerState(paging.pageFor(year)) { paging.pageCount } }
    val scope = rememberCoroutineScope()
    val latestOnSettle by rememberUpdatedState(onSettle)
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { latestOnSettle(paging.yearFor(it)) }
    }

    val visiblePage = pager.currentPage
    val visibleYear = paging.yearFor(visiblePage)
    val moveToPage: (Int) -> Boolean = { target ->
        if (pager.isScrollInProgress) {
            false
        } else {
            scope.launch { pager.animateScrollToPage(target) }
            true
        }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        visibleYear.toString(),
                        Modifier.semantics {
                            heading()
                            customActions = buildList {
                                if (visiblePage > 0) {
                                    add(CustomAccessibilityAction("上一年") { moveToPage(visiblePage - 1) })
                                }
                                if (visiblePage < paging.pageCount - 1) {
                                    add(CustomAccessibilityAction("下一年") { moveToPage(visiblePage + 1) })
                                }
                            }
                        },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回日历")
                    }
                },
            )
        },
    ) { padding ->
        HorizontalPager(
            state = pager,
            flingBehavior = calendarFlingBehavior(pager),
            beyondViewportPageCount = 1,
            key = paging::yearFor,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) { page ->
            val pageYear = paging.yearFor(page)
            val months = remember(pageYear, bounds) { yearMonths(pageYear, bounds).chunked(3) }
            val canChoose = !pager.isScrollInProgress && pager.settledPage == page && year == pageYear
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                for (row in months) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (cell in row) {
                            YearMonthButton(cell, canChoose, Modifier.weight(1f)) {
                                if (!pager.isScrollInProgress && pager.settledPage == page) onSelect(cell.month)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun YearMonthButton(cell: YearMonthCell, canChoose: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val month = cell.month
    val shape = MaterialTheme.shapes.medium
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier, shape = shape, color = colors.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 88.dp)
                .clip(shape)
                .clickable(enabled = cell.enabled && canChoose, role = Role.Button, onClick = onClick)
                .semantics(mergeDescendants = true) {
                    val date = "${month.year}年${month.monthValue}月，${cell.days}天"
                    contentDescription = if (cell.enabled) "$date，打开月视图" else "$date，不可选"
                }
                .padding(horizontal = 4.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            Text(
                "${month.monthValue}月", Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                color = if (cell.enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
            )
            Text(
                "${cell.days}天", Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                color = if (cell.enabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.38f),
            )
        }
    }
}
