package ai.antigem

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/** 顶层 Navigation 3 入口键；详细功能与设置路由契约统一定义于 :core-navigation 的 [ai.antigem.navigation.AppRoute]。 */
@Serializable data object Main : NavKey
