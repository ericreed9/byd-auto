package com.hubery.byd.auto.manager

import com.hubery.byd.auto.sdk.BYDAutoAcDevice

enum class WindDirectionPart {
    FACE,
    FOOT,
    DEFROST
}

data class WindDirections(
    val face: Boolean,
    val foot: Boolean,
    val defrost: Boolean
)

/**
 * 空调悬浮面板纯逻辑工具（无 Android 视图依赖，可独立单测）。
 */
object AcPanelLogic {

    const val AUTO_HIDE_DELAY_MS = 5_000L
    const val DEFAULT_NAV_BAR_GAP_DP = 10
    const val CARD_WIDTH_RATIO = 0.76f
    const val CARD_HEIGHT_RATIO = 0.84f

    data class CardLayout(
        val width: Int,
        val height: Int,
        val topMargin: Int
    )

    /**
     * 计算紧凑悬浮卡片尺寸与顶部位置，并让卡片底部贴近导航栏上方。
     */
    fun computeCardLayoutPx(
        rootWidth: Int,
        rootHeight: Int,
        navBarTopInRoot: Int?,
        topGapPx: Int,
        bottomGapPx: Int
    ): CardLayout {
        val safeRootWidth = rootWidth.coerceAtLeast(1)
        val safeRootHeight = rootHeight.coerceAtLeast(1)
        val safeTopGap = topGapPx.coerceAtLeast(0)
        val safeBottomGap = bottomGapPx.coerceAtLeast(0)
        val safeNavTop = navBarTopInRoot?.coerceIn(0, safeRootHeight) ?: safeRootHeight
        val availableBottom = (safeNavTop - safeBottomGap).coerceAtLeast(safeTopGap + 1)
        val maxCardHeight = (availableBottom - safeTopGap).coerceAtLeast(1)
        val width = (safeRootWidth * CARD_WIDTH_RATIO).toInt().coerceIn(1, safeRootWidth)
        val height = (safeRootHeight * CARD_HEIGHT_RATIO).toInt().coerceIn(1, maxCardHeight)
        val topMargin = availableBottom - height
        return CardLayout(width = width, height = height, topMargin = topMargin)
    }

    /**
     * 根据悬浮层窗口底边与导航栏顶边的屏幕坐标计算卡片底部外边距，
     * 避免系统已排除导航栏区域时再叠加大块空白，同时兼容沉浸模式下的重叠避让。
     */
    fun computeCardBottomMarginPx(
        overlayBottomY: Int,
        navBarTopY: Int?,
        navBarHeightPx: Int,
        gapPx: Int
    ): Int {
        val safeGap = gapPx.coerceAtLeast(0)
        if (navBarTopY == null || overlayBottomY <= 0 || navBarTopY <= 0) {
            return safeGap
        }
        val rawOverlap = (overlayBottomY - navBarTopY).coerceAtLeast(0)
        val boundedOverlap = if (navBarHeightPx > 0) {
            rawOverlap.coerceAtMost(navBarHeightPx)
        } else {
            rawOverlap
        }
        return boundedOverlap + safeGap
    }

    fun decodeWindMode(mode: Int): WindDirections = when (mode) {
        BYDAutoAcDevice.AC_WINDMODE_FACE -> WindDirections(face = true, foot = false, defrost = false)
        BYDAutoAcDevice.AC_WINDMODE_FACEFOOT -> WindDirections(face = true, foot = true, defrost = false)
        BYDAutoAcDevice.AC_WINDMODE_FOOT -> WindDirections(face = false, foot = true, defrost = false)
        BYDAutoAcDevice.AC_WINDMODE_FOOTDEFROST -> WindDirections(face = false, foot = true, defrost = true)
        BYDAutoAcDevice.AC_WINDMODE_DEFROST -> WindDirections(face = false, foot = false, defrost = true)
        BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST -> WindDirections(face = true, foot = true, defrost = true)
        BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST -> WindDirections(face = true, foot = false, defrost = true)
        else -> WindDirections(face = false, foot = false, defrost = false)
    }

    fun encodeWindMode(directions: WindDirections): Int = when {
        directions.face && directions.foot && directions.defrost -> BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST
        directions.face && directions.foot -> BYDAutoAcDevice.AC_WINDMODE_FACEFOOT
        directions.face && directions.defrost -> BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST
        directions.foot && directions.defrost -> BYDAutoAcDevice.AC_WINDMODE_FOOTDEFROST
        directions.face -> BYDAutoAcDevice.AC_WINDMODE_FACE
        directions.foot -> BYDAutoAcDevice.AC_WINDMODE_FOOT
        directions.defrost -> BYDAutoAcDevice.AC_WINDMODE_DEFROST
        else -> BYDAutoAcDevice.AC_WINDMODE_FACE
    }

    /**
     * 切换前排出风方向之一；不允许关闭最后一个保持开启的方向。
     */
    fun toggleFrontWindDirection(currentMode: Int, part: WindDirectionPart): Int {
        val current = decodeWindMode(currentMode)
        if (!current.face && !current.foot && !current.defrost) {
            return encodeWindMode(
                WindDirections(
                    face = part == WindDirectionPart.FACE,
                    foot = part == WindDirectionPart.FOOT,
                    defrost = part == WindDirectionPart.DEFROST
                )
            )
        }
        val next = when (part) {
            WindDirectionPart.FACE -> current.copy(face = !current.face)
            WindDirectionPart.FOOT -> current.copy(foot = !current.foot)
            WindDirectionPart.DEFROST -> current.copy(defrost = !current.defrost)
        }
        if (!next.face && !next.foot && !next.defrost) {
            return encodeWindMode(current)
        }
        return encodeWindMode(next)
    }

    fun clampTemp(temp: Int): Int =
        temp.coerceIn(BYDAutoAcDevice.TEMP_MIN_C, BYDAutoAcDevice.TEMP_MAX_C)

    fun stepTemp(current: Int, delta: Int, fallback: Int = 24): Int {
        val base = if (current in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C) {
            current
        } else {
            clampTemp(fallback)
        }
        return clampTemp(base + delta)
    }

    fun formatTempMain(temp: Int): String = when {
        temp <= 0 -> "--"
        temp <= BYDAutoAcDevice.TEMP_MIN_C -> "LO"
        temp >= BYDAutoAcDevice.TEMP_MAX_C -> "HI"
        else -> temp.toString()
    }

    fun formatTempNeighbor(current: Int, delta: Int): String {
        if (current !in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C) return ""
        val target = current + delta
        if (target !in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C) return ""
        return when {
            target == BYDAutoAcDevice.TEMP_MIN_C -> "LO"
            target == BYDAutoAcDevice.TEMP_MAX_C -> "HI"
            else -> target.toString()
        }
    }

    fun clampWindLevel(level: Int): Int = level.coerceIn(1, 7)
}
