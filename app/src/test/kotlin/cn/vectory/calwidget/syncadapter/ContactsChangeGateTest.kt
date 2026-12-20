package cn.vectory.calwidget.syncadapter

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 系统通讯录变化通知的回环抑制门（[ContactsChangeGate]）。 */
class ContactsChangeGateTest {

    @Test
    fun neverRunBefore_alwaysRequests() {
        assertTrue(ContactsChangeGate.shouldRequest(nowMs = 5_000L, lastRunFinishedAtMs = 0L, settleWindowMs = 10_000L))
    }

    @Test
    fun changeInsideSettleWindowOfOwnRun_isSuppressed() {
        assertFalse(ContactsChangeGate.shouldRequest(nowMs = 15_000L, lastRunFinishedAtMs = 14_000L, settleWindowMs = 10_000L))
        assertFalse(ContactsChangeGate.shouldRequest(nowMs = 23_999L, lastRunFinishedAtMs = 14_000L, settleWindowMs = 10_000L))
    }

    @Test
    fun changeAfterSettleWindow_isRequested() {
        assertTrue(ContactsChangeGate.shouldRequest(nowMs = 24_000L, lastRunFinishedAtMs = 14_000L, settleWindowMs = 10_000L))
        assertTrue(ContactsChangeGate.shouldRequest(nowMs = 120_000L, lastRunFinishedAtMs = 14_000L, settleWindowMs = 10_000L))
    }
}
