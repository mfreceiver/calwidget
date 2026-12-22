package cn.vectory.calwidget.widget

import cn.vectory.calwidget.ui.quickcreate.QuickCreateActivity

/** 保留桌面已绑定的组件名和 Intent 契约。 */
class WidgetQuickCreateActivity : QuickCreateActivity() {
    companion object {
        const val EXTRA_DATE = QuickCreateActivity.EXTRA_DATE
        const val EXTRA_TIME = QuickCreateActivity.EXTRA_TIME
        const val EXTRA_CALENDAR_ID = QuickCreateActivity.EXTRA_CALENDAR_ID
        const val EXTRA_MODE = QuickCreateActivity.EXTRA_MODE
        const val EXTRA_WIDGET_ID = QuickCreateActivity.EXTRA_WIDGET_ID
        const val MODE_EVENT = QuickCreateActivity.MODE_EVENT
        const val MODE_TODO = QuickCreateActivity.MODE_TODO
        const val MODE_SWITCHABLE = QuickCreateActivity.MODE_SWITCHABLE
    }
}
