package vn.justindo.tv.player

import vn.justindo.tv.core.SubtitleStylePrefs

data class SubViewport(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

object SubtitleStyleController {
    val SIZES = listOf(70, 85, 100, 115, 130, 150, 175)
    val COLORS = listOf("#FFFFFF", "#FFD54F", "#FFEE58", "#80DEEA", "#A5D6A7")
    val MODES = listOf("outline", "box", "shadow")
    val BOX_OPACITIES = listOf(45, 72, 90)
    val TEXT_OPACITIES = listOf(100, 85, 70)
    val ANCHORS = listOf("bottom", "letterbox", "top")
    val SETTINGS_OFFSETS = listOf(0, 2, 5, 8, 12, 16, 20, 25, 30)
    val BILINGUAL_ORDERS = listOf("translated_top", "original_top")
    val BILINGUAL_SCALES = listOf(65, 75, 80, 90, 100)
    val BILINGUAL_COLORS = listOf("#D6DCE5", "#FFE082", "#80DEEA", "#FFFFFF")

    private fun <T> stepList(list: List<T>, current: T, dir: Int, eq: (T, T) -> Boolean = { a, b -> a == b }): T {
        val idx = list.indexOfFirst { eq(it, current) }
        val base = if (idx < 0) 0 else idx
        val next = ((base + dir) % list.size + list.size) % list.size
        return list[next]
    }

    fun stepAnchor(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(positionAnchor = stepList(ANCHORS, prefs.positionAnchor, dir))

    fun stepOffset(prefs: SubtitleStylePrefs, dir: Int, step: Int = 2): SubtitleStylePrefs =
        prefs.copy(offsetPercent = (prefs.offsetPercent + dir * step).coerceIn(0, 35))

    fun stepSize(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(sizePercent = stepList(SIZES, prefs.sizePercent, dir))

    fun stepColor(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(textColorHex = stepList(COLORS, prefs.textColorHex, dir) { a, b -> a.equals(b, ignoreCase = true) })

    fun stepTextOpacity(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(textOpacityPercent = stepList(TEXT_OPACITIES, prefs.textOpacityPercent, dir))

    fun stepMode(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(styleMode = stepList(MODES, prefs.styleMode, dir))

    fun stepBoxOpacity(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(boxOpacityPercent = stepList(BOX_OPACITIES, prefs.boxOpacityPercent, dir))

    fun toggleBold(prefs: SubtitleStylePrefs): SubtitleStylePrefs =
        prefs.copy(bold = !prefs.bold)

    fun stepBilingualOrder(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(bilingualOrder = stepList(BILINGUAL_ORDERS, prefs.bilingualOrder, dir))

    fun stepBilingualScale(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(bilingualScalePercent = stepList(BILINGUAL_SCALES, prefs.bilingualScalePercent, dir))

    fun stepBilingualColor(prefs: SubtitleStylePrefs, dir: Int): SubtitleStylePrefs =
        prefs.copy(bilingualColorHex = stepList(BILINGUAL_COLORS, prefs.bilingualColorHex, dir) { a, b -> a.equals(b, ignoreCase = true) })

    fun computeSubtitleViewport(
        playerW: Int,
        playerH: Int,
        videoLeft: Int,
        videoTop: Int,
        videoRight: Int,
        videoBottom: Int,
        positionAnchor: String
    ): SubViewport {
        val left = videoLeft.coerceIn(0, playerW)
        val top = videoTop.coerceIn(0, playerH)
        val right = videoRight.coerceIn(left, playerW)
        val bottom = if (positionAnchor == "letterbox") {
            playerH.coerceAtLeast(top)
        } else {
            videoBottom.coerceIn(top, playerH)
        }
        return SubViewport(left, top, right, bottom)
    }

    fun computeBottomPaddingPx(
        viewportHeight: Int,
        playerH: Int,
        offsetPercent: Int,
        positionAnchor: String
    ): Int {
        if (positionAnchor == "top") return 0
        val clampedPct = offsetPercent.coerceIn(0, 35) / 100f
        val offsetPx = (viewportHeight.coerceAtLeast(0) * clampedPct).toInt()
        return if (positionAnchor == "letterbox") {
            val safeFloor = (playerH.coerceAtLeast(0) * 0.02f).toInt()
            safeFloor + offsetPx
        } else {
            offsetPx
        }
    }

    fun isSyntheticAiTranslatedTrack(id: String?, label: String?): Boolean {
        val l = label.orEmpty()
        val i = id.orEmpty()
        return l.contains("(AI 0ms)", ignoreCase = true) || i.contains("translated_subs", ignoreCase = true)
    }
}
