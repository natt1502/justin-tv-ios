package vn.justindo.tv.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.justindo.tv.core.SubtitleStylePrefs

class SubtitleStyleControllerTest {

    @Test
    fun subtitleStylePrefsJsonRoundTripAndDefaultBoxAlpha() {
        val boxDefault = SubtitleStylePrefs(styleMode = "box")
        val defaultJson = boxDefault.toPlayerJson()
        assertEquals("#B8000000", defaultJson.getString("background"))

        val custom = SubtitleStylePrefs(
            sizePercent = 130,
            textColorHex = "#FFD54F",
            styleMode = "box",
            offsetPercent = 14,
            bold = false,
            boxOpacityPercent = 45,
            textOpacityPercent = 85,
            positionAnchor = "letterbox",
            bilingualOrder = "original_top",
            bilingualScalePercent = 75,
            bilingualColorHex = "#FFE082"
        )
        val roundTripped = SubtitleStylePrefs.fromPlayerJson(custom.toPlayerJson())
        assertEquals(custom, roundTripped)

        val legacy = SubtitleStylePrefs.fromPlayerJson(
            JSONObject()
                .put("size", 125)
                .put("text", "#FFFFFF")
                .put("background", "#00000000")
                .put("outline", "#FF000000")
                .put("offset", 9)
        )
        assertEquals(125, legacy.sizePercent)
        assertEquals("outline", legacy.styleMode)
        assertEquals("bottom", legacy.positionAnchor)
        assertEquals("translated_top", legacy.bilingualOrder)
        assertEquals(80, legacy.bilingualScalePercent)
    }

    @Test
    fun steppersClampOffsetAndCycleOptions() {
        var p = SubtitleStylePrefs.DEFAULT
        assertEquals(3, SubtitleStyleController.stepOffset(p, -1, 2).offsetPercent)
        assertEquals(0, SubtitleStyleController.stepOffset(p, -1, 10).offsetPercent)
        assertEquals(35, SubtitleStyleController.stepOffset(p, +1, 50).offsetPercent)

        p = SubtitleStyleController.stepAnchor(p, +1)
        assertEquals("letterbox", p.positionAnchor)
        p = SubtitleStyleController.stepAnchor(p, +1)
        assertEquals("top", p.positionAnchor)
        p = SubtitleStyleController.stepAnchor(p, +1)
        assertEquals("bottom", p.positionAnchor)

        assertEquals(115, SubtitleStyleController.stepSize(p, +1).sizePercent)
        assertEquals(85, SubtitleStyleController.stepSize(p, -1).sizePercent)
        assertEquals("original_top", SubtitleStyleController.stepBilingualOrder(p, +1).bilingualOrder)
        assertEquals(90, SubtitleStyleController.stepBilingualScale(p, +1).bilingualScalePercent)
        assertFalse(SubtitleStyleController.toggleBold(p).bold)
    }

    @Test
    fun cinemaLetterboxExpandsBelow21By9VideoFrameWithSafeFloor() {
        val inside = SubtitleStyleController.computeSubtitleViewport(
            playerW = 1920,
            playerH = 1080,
            videoLeft = 0,
            videoTop = 138,
            videoRight = 1920,
            videoBottom = 942,
            positionAnchor = "bottom"
        )
        assertEquals(942, inside.bottom)
        assertEquals(804, inside.height)

        val letterbox = SubtitleStyleController.computeSubtitleViewport(
            playerW = 1920,
            playerH = 1080,
            videoLeft = 0,
            videoTop = 138,
            videoRight = 1920,
            videoBottom = 942,
            positionAnchor = "letterbox"
        )
        assertEquals(1080, letterbox.bottom)
        assertEquals(942, letterbox.height)

        assertEquals(21, SubtitleStyleController.computeBottomPaddingPx(letterbox.height, 1080, 0, "letterbox"))
        assertEquals(0, SubtitleStyleController.computeBottomPaddingPx(inside.height, 1080, 10, "top"))
    }

    @Test
    fun bilingualOrderAndSyntheticAiTrackFilter() {
        assertEquals(
            "Xin chào\nHello",
            LiveSubtitleTranslator.buildBilingualPlain("Xin chào", "Hello", "translated_top")
        )
        assertEquals(
            "Hello\nXin chào",
            LiveSubtitleTranslator.buildBilingualPlain("Xin chào", "Hello", "original_top")
        )
        assertEquals(
            "Hello",
            LiveSubtitleTranslator.buildBilingualPlain("Hello", "hello", "original_top")
        )

        assertTrue(SubtitleStyleController.isSyntheticAiTranslatedTrack("ext:1", "✨ Tiếng Việt (AI 0ms)"))
        assertTrue(SubtitleStyleController.isSyntheticAiTranslatedTrack("file:///data/cache/translated_subs/12_vi.srt", "Sub"))
        assertFalse(SubtitleStyleController.isSyntheticAiTranslatedTrack("ext:2", "English · ★ Khớp 100%"))
    }
}
