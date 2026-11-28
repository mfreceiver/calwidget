package cn.vectory.calwidget.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountFormTest {

    @Test
    fun `三项均非空才算完整且首尾空白不计`() {
        assertTrue(AccountForm(" https://dav.example.com/ ", "mar", "secret").isComplete)
        assertFalse(AccountForm("", "mar", "secret").isComplete)
        assertFalse(AccountForm("https://dav", "   ", "secret").isComplete)
        assertFalse(AccountForm("https://dav", "mar", "").isComplete)
        assertFalse(AccountForm("https://dav", "mar", "   ").isComplete)
    }

    @Test
    fun `trimmed 只去地址与用户名两端的空白而密码原样保留`() {
        val form = AccountForm("  https://dav  ", " mar ", " pass ").trimmed
        assertEquals("https://dav", form.serverUrl)
        assertEquals("mar", form.username)
        assertEquals(" pass ", form.password)
    }

    @Test
    fun `指纹对地址与用户名的空白不敏感但对密码敏感`() {
        val a = AccountForm("https://dav", "mar", "secret")
        assertEquals(a.fingerprint, AccountForm("  https://dav  ", "mar ", "secret").fingerprint)
        assertNotEquals(a.fingerprint, AccountForm("https://dav", "mar", "Secret").fingerprint)
        assertNotEquals(a.fingerprint, AccountForm("https://dav", "mar2", "secret").fingerprint)
        assertEquals(64, a.fingerprint.length)
    }

    @Test
    fun `仅当指纹与已测试成功的凭据一致时允许保存`() {
        val verified = AccountForm("https://dav", "mar", "secret").fingerprint
        assertTrue(AccountForm(" https://dav ", "mar", "secret").isVerified(verified))
        assertFalse(AccountForm("https://dav", "mar", "other").isVerified(verified))
        assertFalse(AccountForm("https://dav", "mar", "secret").isVerified(null))
        assertFalse(AccountForm("", "mar", "secret").isVerified(verified))
    }

    @Test
    fun `指纹不包含明文凭据`() {
        val fingerprint = AccountForm.fingerprint("https://dav.example.com", "mar@example.com", "hunter2")
        assertFalse(fingerprint.contains("mar"))
        assertFalse(fingerprint.contains("hunter2"))
        assertTrue(fingerprint.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `已保存账户支持密码留空不修改但拒绝纯空白`() {
        assertTrue(AccountForm("https://dav", "mar", "").isCompleteAllowingSavedPassword(hasSavedAccount = true))
        assertFalse(AccountForm("https://dav", "mar", "").isCompleteAllowingSavedPassword(hasSavedAccount = false))
        assertFalse(AccountForm("https://dav", "mar", "   ").isCompleteAllowingSavedPassword(hasSavedAccount = true))
        assertTrue(AccountForm("https://dav", "mar", "newpass").isCompleteAllowingSavedPassword(hasSavedAccount = true))
    }

    @Test
    fun `已保存账户留空指纹与明文隔离且能正确校验改动`() {
        val savedFp = AccountForm.savedPasswordFingerprint("https://dav", "mar")
        val blankFp = AccountForm.fingerprint("https://dav", "mar", "")
        assertNotEquals(savedFp, blankFp)
        assertEquals(savedFp, AccountForm(" https://dav ", "mar ", "").effectiveFingerprint(hasSavedAccount = true))
        assertTrue(AccountForm(" https://dav ", "mar", "").isVerifiedAllowingSavedPassword(savedFp, hasSavedAccount = true))
        assertFalse(AccountForm("https://dav", "mar", "typed").isVerifiedAllowingSavedPassword(savedFp, hasSavedAccount = true))
        assertFalse(AccountForm("https://other", "mar", "").isVerifiedAllowingSavedPassword(savedFp, hasSavedAccount = true))

        val newPassFp = AccountForm("https://dav", "mar", "newpass").effectiveFingerprint(hasSavedAccount = true)
        assertTrue(AccountForm("https://dav", "mar", "newpass").isVerifiedAllowingSavedPassword(newPassFp, hasSavedAccount = true))
        assertFalse(AccountForm("https://dav", "mar", "").isVerifiedAllowingSavedPassword(newPassFp, hasSavedAccount = true))
    }
}
