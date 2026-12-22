package cn.vectory.calwidget.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.storage.AddressBookRecord
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AddressBookDisplayComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val book = AddressBookRecord(
        "team", Account.SINGLE_ACCOUNT_ID, "/team/", "跨部门联合项目组及外部合作伙伴通讯录",
        false, false, false, null, null, true, 0, 0L, localColor = "#316BE0",
    )
    private val actions = mutableListOf<String>()

    private fun show(displayEnabled: Boolean, remoteReadonly: Boolean) {
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                Column(Modifier.width(280.dp).verticalScroll(rememberScrollState())) {
                    AddressBookDisplayRow(
                        book.copy(remoteReadonly = remoteReadonly), displayEnabled,
                        onVisible = { actions += "visible=$it" },
                        onPickColor = { actions += "color" },
                        onResetColor = { actions += "reset" },
                        onReadonly = { actions += "readonly=$it" },
                    )
                }
            }
        }
        compose.onNodeWithTag("address-book-visible-team").assertDoesNotExist()
        compose.onNodeWithText(book.displayName).assertIsDisplayed().performClick()
    }

    @Test fun narrowRowKeepsDisplayControlsSeparateFromServerProtection() {
        show(displayEnabled = true, remoteReadonly = true)
        compose.onNodeWithTag("address-book-readonly-team").assertIsOn().assertIsNotEnabled()
        compose.onNodeWithTag("address-book-visible-team").performScrollTo().performClick()
        compose.onNodeWithTag("address-book-color-team").performScrollTo().performClick()
        compose.onNodeWithText("恢复默认颜色").performScrollTo().performClick()
        compose.onNodeWithTag("address-book-team").performScrollTo().performClick()
        compose.onNodeWithTag("address-book-color-team").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("visible=false", "color", "reset"), actions) }
    }

    @Test fun systemTakeoverDisablesDisplayChoicesButAllowsLocalProtection() {
        show(displayEnabled = false, remoteReadonly = false)
        compose.onNodeWithTag("address-book-visible-team").assertIsNotEnabled()
        compose.onNodeWithTag("address-book-color-team").assertIsNotEnabled()
        compose.onNodeWithText("恢复默认颜色").assertIsNotEnabled()
        compose.onNodeWithTag("address-book-readonly-team").assertIsOff().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("readonly=true"), actions) }
    }
}
