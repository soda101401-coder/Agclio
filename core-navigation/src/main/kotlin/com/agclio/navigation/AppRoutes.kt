package com.agclio.navigation

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation3.runtime.NavKey
import com.agclio.AppViewMode
import kotlinx.serialization.Serializable

/**
 * AntiGem CN 统一 Navigation 3 路由契约：
 * 所有主功能入口通过类型安全 NavKey 表达，解耦功能页面间的直接跳转依赖。
 */
sealed interface AppRoute : NavKey {
    @Serializable data object Chat : AppRoute
    @Serializable data object Ide : AppRoute
    @Serializable data object Terminal : AppRoute
    @Serializable data object Files : AppRoute
    @Serializable data object Run : AppRoute
    @Serializable data object Video : AppRoute
}

fun AppViewMode.toAppRoute(): AppRoute = when (this) {
    AppViewMode.CHAT -> AppRoute.Chat
    AppViewMode.IDE -> AppRoute.Ide
    AppViewMode.TERMINAL -> AppRoute.Terminal
    AppViewMode.FILES -> AppRoute.Files
    AppViewMode.RUN -> AppRoute.Run
    AppViewMode.VIDEO -> AppRoute.Video
}

fun AppRoute.toViewModeOrNull(): AppViewMode? = when (this) {
    AppRoute.Chat -> AppViewMode.CHAT
    AppRoute.Ide -> AppViewMode.IDE
    AppRoute.Terminal -> AppViewMode.TERMINAL
    AppRoute.Files -> AppViewMode.FILES
    AppRoute.Run -> AppViewMode.RUN
    AppRoute.Video -> AppViewMode.VIDEO
}

/** 统一导航动作契约，由主宿主（MainActivity）通过 LocalAppNavigator 提供。 */
interface AppNavigator {
    /** Open the existing Runtime settings; never introduce a separate installer route. */
    fun openRuntimeSetup() = Unit
    fun navigateTo(route: AppRoute)
    fun navigateBack(): Boolean = false
}

object NoOpAppNavigator : AppNavigator {
    override fun navigateTo(route: AppRoute) = Unit
}

val LocalAppNavigator = staticCompositionLocalOf<AppNavigator> { NoOpAppNavigator }
