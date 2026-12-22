package cn.vectory.calwidget.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.calwidget.ui.theme.CalWidgetTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CategoryPreferencesComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun compactChoiceSupportsAutomaticAndCancel() {
        val changes = mutableListOf<String?>()
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                PreferenceChoice("默认日历", listOf(Choice<String?>(null, "自动选择"), Choice<String?>("a", "工作")),
                    "a", { changes += it })
            }
        }
        compose.onNodeWithText("自动选择").assertDoesNotExist()
        compose.onNodeWithText("默认日历").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(0, changes.size) }
        compose.onNodeWithText("默认日历").performClick()
        compose.onNodeWithText("自动选择").performClick()
        compose.runOnIdle { assertEquals(listOf<String?>(null), changes) }
    }

    @Test fun revokedPermissionDoesNotClaimSystemContactsAreAvailable() {
        val state = SyncUiState(
            settings = cn.vectory.calwidget.core.model.AppSettings(
                contactsServerSyncEnabled = true, contactsSystemSyncEnabled = true,
            ),
            contactsSystemStatus = cn.vectory.calwidget.syncadapter.ContactsSystemSyncStatus(
                serverSyncEnabled = true, systemSyncRequested = true, accountExists = true, isSyncable = 1,
                systemSyncAuto = true, runtimePermissionGranted = false, masterSyncAuto = true,
            ),
        )
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                SuiteSyncCategoriesCard(state, null, {}, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("请在系统设置中允许访问通讯录").assertExists()
        compose.onNodeWithText("可在系统联系人和电话应用中使用").assertDoesNotExist()
    }

    @Test fun syncActionsAreVisibleAndDiagnosticsAreOptional() {
        val calls = mutableListOf<String>()
        val state = SyncUiState(hasAccount = true, todoPendingCount = 2)
        compose.setContent {
            CalWidgetTheme(darkTheme = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SyncStatusCard(state, {}, { calls += "sync" }, { calls += "reset" }, false, {}, {}, {}, {}, {})
                    SuiteSyncCategoriesCard(state, null, {}, {}, {}, { calls += "todos" }, {}, {})
                }
            }
        }
        compose.onNodeWithText("立即同步").assertIsDisplayed().performClick()
        compose.onNodeWithText("重置同步状态").assertDoesNotExist()
        compose.onNodeWithText("不会写入系统日历", substring = true).assertDoesNotExist()
        compose.onNodeWithText("同步到系统通讯录").assertIsNotEnabled()
        compose.onNodeWithText("同步待办").performScrollTo().performClick()
        compose.onNodeWithText("系统账户设置").assertDoesNotExist()
        compose.onNodeWithText("通讯录同步详情").performScrollTo().performClick()
        compose.onNodeWithText("系统账户设置").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("同步详情").performScrollTo().performClick()
        compose.onNodeWithText("不会写入系统日历", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("重置同步状态").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("sync", "todos", "reset"), calls) }
    }
}
