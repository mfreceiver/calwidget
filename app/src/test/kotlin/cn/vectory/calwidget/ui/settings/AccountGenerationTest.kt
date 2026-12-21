package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.model.Account
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountGenerationTest {

    private fun account(serverUrl: String = "https://dav.example.com/", username: String = "alice", generation: Int = 3) =
        Account(
            id = Account.SINGLE_ACCOUNT_ID,
            serverUrl = serverUrl,
            username = username,
            displayName = username,
            principalUrl = null,
            homeSetUrl = "/alice/",
            createdAtMs = 1L,
            updatedAtMs = 1L,
            accountGeneration = generation,
        )

    @Test
    fun firstAccountStartsAtOne() {
        assertEquals(1, nextAccountGeneration(null, "https://dav.example.com/", "alice"))
    }

    @Test
    fun sameIdentityPreservesGeneration() {
        assertEquals(
            3,
            nextAccountGeneration(account(), "https://dav.example.com/", "alice"),
        )
    }

    @Test
    fun changedServerBumpsGeneration() {
        assertEquals(
            4,
            nextAccountGeneration(account(), "https://other.example.com/", "alice"),
        )
    }

    @Test
    fun changedUsernameBumpsGeneration() {
        assertEquals(
            4,
            nextAccountGeneration(account(), "https://dav.example.com/", "bob"),
        )
    }
}
