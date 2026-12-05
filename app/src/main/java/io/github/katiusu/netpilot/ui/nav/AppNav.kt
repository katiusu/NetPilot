package io.github.katiusu.netpilot.ui.nav

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.staticCompositionLocalOf
import top.yukonga.miuix.kmp.nav.core.NavController
import top.yukonga.miuix.kmp.nav.core.NavKey

/**
 * 应用内路由表。
 *
 * 为什么用 sealed interface + data object：miuix 的 [top.yukonga.miuix.kmp.nav.core.NavEntryBuilder]
 * 按 key 的运行时类注册 entry，并且默认用 key 自身的 toString() 当内容键与 rememberSaveable
 * 命名空间。data object 的 toString() 带包名且值稳定，正好满足这两点；字符串路由做不到。
 */
sealed interface AppRoute : NavKey {
    /** 栈底：横向 pager 主界面（首页/功能/监控/日志/设置 5 页）。 */
    data object Home : AppRoute

    data object DataCard : AppRoute

    data object QuickActions : AppRoute

    data object About : AppRoute

    data object License : AppRoute

    data object FeatureSub : AppRoute
}

/**
 * 对 [NavController] 的薄包装：只暴露「进栈 / 弹栈 / 还能不能退」，界面层不直接碰栈。
 */
class AppNav(private val controller: NavController) {

    fun open(route: AppRoute) {
        controller.push(route)
    }

    /**
     * 弹一层。
     *
     * @return false 表示已经在栈底（只剩 Home），调用方应自己 finish()。
     */
    fun back(): Boolean = controller.pop()

    val canBack: Boolean get() = controller.backStack.size > 1
}

/**
 * 应用内导航入口。
 *
 * 为 null 表示当前组合不在 NavDisplay 里（例如从独立子页 Activity 启动的组合），
 * 此时调用方必须回退到 startActivity，见 [openRoute]。
 */
val LocalAppNav = staticCompositionLocalOf<AppNav?> { null }

/**
 * 优先走应用内导航栈，拿不到 [LocalAppNav] 时回退到启动原来的 Activity。
 *
 * 子页 Activity 仍然保留（磁贴 / 快捷方式 / Tasker 会从外部拉起它们），所以同一条路径
 * 必须同时支持「栈内推一个新页面」与「外部起一个 Activity」两种运行环境。
 */
fun openRoute(
    context: Context,
    nav: AppNav?,
    route: AppRoute,
    fallbackActivity: Class<out Activity>,
) {
    if (nav != null) {
        nav.open(route)
    } else {
        context.startActivity(Intent(context, fallbackActivity))
    }
}
