package ai.antigem.navigation

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation3.runtime.NavKey
import ai.antigem.AppViewMode
import kotlinx.serialization.Serializable

/**
 * AntiGem CN 统一 Navigation 3 路由契约：
 * 所有主功能入口与设置分区通过类型安全 NavKey 表达，解耦功能页面间的直接跳转依赖。
 */
sealed interface AppRoute : NavKey {
    @Serializable data object Chat : AppRoute
    @Serializable data object Ide : AppRoute
    @Serializable data object Terminal : AppRoute
    @Serializable data object Browser : AppRoute
    @Serializable data object Notes : AppRoute
    @Serializable data object Files : AppRoute
    @Serializable data object Run : AppRoute
    @Serializable data class Settings(val sectionId: String? = null, val detailId: String? = null) : AppRoute
}

fun AppViewMode.toAppRoute(): AppRoute = when (this) {
    AppViewMode.CHAT -> AppRoute.Chat
    AppViewMode.IDE -> AppRoute.Ide
    AppViewMode.TERMINAL -> AppRoute.Terminal
    AppViewMode.BROWSER -> AppRoute.Browser
    AppViewMode.NOTES -> AppRoute.Notes
    AppViewMode.FILES -> AppRoute.Files
    AppViewMode.RUN -> AppRoute.Run
}

fun AppRoute.toViewModeOrNull(): AppViewMode? = when (this) {
    AppRoute.Chat -> AppViewMode.CHAT
    AppRoute.Ide -> AppViewMode.IDE
    AppRoute.Terminal -> AppViewMode.TERMINAL
    AppRoute.Browser -> AppViewMode.BROWSER
    AppRoute.Notes -> AppViewMode.NOTES
    AppRoute.Files -> AppViewMode.FILES
    AppRoute.Run -> AppViewMode.RUN
    is AppRoute.Settings -> null
}

/** 统一导航动作契约，由主宿主（MainActivity / FloatingChatActivity）通过 LocalAppNavigator 提供。 */
interface AppNavigator {
    val settingsRoute: AppRoute.Settings? get() = null
    fun dismissSettings() = Unit
    fun navigateTo(route: AppRoute)
    fun openSettings(sectionId: String? = null, detailId: String? = null) =
        navigateTo(AppRoute.Settings(sectionId, detailId))
    fun navigateBack(): Boolean = false
}

object NoOpAppNavigator : AppNavigator {
    override fun navigateTo(route: AppRoute) = Unit
}

val LocalAppNavigator = staticCompositionLocalOf<AppNavigator> { NoOpAppNavigator }
