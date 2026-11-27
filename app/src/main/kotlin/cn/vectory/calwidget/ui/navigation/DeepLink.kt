package cn.vectory.calwidget.ui.navigation

import android.content.Context
import android.content.Intent
import cn.vectory.calwidget.MainActivity

/** 外部入口（挂件、通知、「进入主应用」）→ 主界面路由。MainActivity 在 onCreate/onNewIntent 读取 EXTRA_ROUTE 并导航。 */
object DeepLink {
    const val EXTRA_ROUTE = "cn.vectory.calwidget.extra.ROUTE"

    fun intent(context: Context, route: String): Intent =
        Intent(context.applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ROUTE, route)
}
