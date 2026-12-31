package com.agclio.ui.designsystem

enum class DsEdge { Top, Bottom }

/** Light chat headers use the canvas-color fade directly; floating controls still sample glass. */
internal fun dsUseSampledEdgeBackdrop(
    edge: DsEdge,
    isDark: Boolean,
    preferCanvasFadeInLight: Boolean,
): Boolean = !preferCanvasFadeInLight || isDark || edge != DsEdge.Top
