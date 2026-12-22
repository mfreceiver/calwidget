package cn.vectory.calwidget.core.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncDecisionsTest {
    @Test fun sourceContinuationNeverFallsBackFromAnExistingPair() {
        val tag = "\"same\""
        assertFalse(mayResumeSourceDelete(tag, tag, { true }, { false }, { error("不得回退") }))
        assertTrue(mayResumeSourceDelete(tag, tag, { false }, { error("无配对") }, { true }))
        assertFalse(mayResumeSourceDelete(tag, "W/$tag", { error("弱标签必须提前停止") }, { true }, { true }))
    }
}
