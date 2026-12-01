package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.series.oracle.Sample
import cn.vectory.calwidget.core.series.oracle.absoluteDateFold
import cn.vectory.calwidget.core.series.oracle.absoluteDateGap
import cn.vectory.calwidget.core.series.oracle.allDayMixedReferences
import cn.vectory.calwidget.core.series.oracle.enumerate
import cn.vectory.calwidget.core.series.oracle.floatingDateReference
import cn.vectory.calwidget.core.series.oracle.hasUnsupportedRange
import cn.vectory.calwidget.core.series.oracle.interruptedOverrides
import cn.vectory.calwidget.core.series.oracle.losingRange
import cn.vectory.calwidget.core.series.oracle.masterOnly
import cn.vectory.calwidget.core.series.oracle.samples
import cn.vectory.calwidget.core.series.oracle.yearlyMonthDaySample
import cn.vectory.calwidget.core.series.oracle.yearlyWeekNumberSample
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OracleDifferentialTest {
    @Test
    fun finiteEnumerationsMatchFullOccurrenceTuplesIn2000Samples() {
        samples(2000).forEachIndexed { index, fixture ->
            fixture.checking(index) { assertMatchesOracle(it) }
        }
    }

    @Test
    fun yearlyWeekNumberBorrowsStartWeekday() {
        assertMatchesOracle(yearlyWeekNumberSample, listOf("d:2024-01-03", "d:2025-01-01"))
    }

    @Test
    fun yearlyMonthDayBorrowsStartMonth() {
        assertMatchesOracle(yearlyMonthDaySample, listOf("d:2024-03-15", "d:2025-03-15"))
    }

    @Test
    fun mixedValuesMatchIndependentEnumerationInBothSystemZones() {
        val samples = listOf(allDayMixedReferences, absoluteDateFold, absoluteDateGap, floatingDateReference,
            allDayMixedReferences.copy(exclusions = allDayMixedReferences.dates))
        for (zone in listOf("UTC", "America/Los_Angeles").map(ZoneId::of)) {
            for (sample in samples) {
                val local = sample.copy(zone = zone)
                assertMatchesOracle(local)
                assertMatchesOracle(local.masterOnly())
            }
        }
    }

    @Test
    fun losingRangeIsUnsupportedBeforeChoosingTheWinningOverride() {
        val sample = losingRange
        val exactOverrideOnly = sample.copy(resources = sample.resources.map { row ->
            row.copy(components = row.components.map { it.copy(ridRange = null) })
        })
        assertMatchesOracle(exactOverrideOnly, listOf("d:2024-06-01", "d:2024-06-02"))
        for (unsupported in listOf(sample, sample.copy(resources = sample.resources.take(1)))) {
            assertTrue(unsupported.hasUnsupportedRange())
            val series = TestSeries(unsupported)
            val reason = StopReason.UNSUPPORTED
            assertEquals(ExpansionResult<ResolvedOccurrence>(emptyList(), Completeness.Partial(setOf(reason))),
                series.expand(unsupported.wide))
            assertEquals(ResolveResult.Indeterminate(reason), series.resolve(series.id("d:2024-06-02")))
            assertEquals(CountResult.Unknown(reason), series.count())
        }
    }

    @Test
    fun interruptedScanMatchesTheProvenInWindowSubset() {
        val sample = interruptedOverrides
        assertMatchesOracle(sample)
        val expected = enumerate(sample).filter { it.intersects(sample.wide) }
        assertInterruptedScan(TestSeries(sample), sample.wide, expected, maxSteps = 6)
    }

    private fun assertMatchesOracle(sample: Sample, expectedSlots: List<String>? = null) {
        val expected = enumerate(sample)
        expectedSlots?.let { assertEquals(it, expected.map { occurrence -> occurrence.slot }) }
        val series = TestSeries(sample)
        for (window in listOf(sample.wide, sample.left, sample.right)) {
            val actual = series.expand(window)
            assertEquals(Completeness.Complete, actual.completeness)
            assertEquals(
                expected.filter { it.intersects(window) }.sortedBy { it.slot },
                actual.items.map(ResolvedOccurrence::tuple).sortedBy { it.slot },
            )
        }
        assertEquals(CountResult.Exact(expected.size.toLong()), series.count())
    }
}
