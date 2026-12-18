package vn.justindo.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DubSubtitleTimelineTest {

    @Test
    fun parseSrtWithBomAndMultiline() {
        val srt = "\uFEFF1\r\n00:00:01,500 --> 00:00:04,200\r\nXin chào mọi người!\r\nHôm nay đi đâu đây?\r\n\r\n2\r\n00:00:05,000 --> 00:00:07,000\r\nĐi thôi.\r\n"
        val cues = DubSubtitleTimeline.parseSrtOrVtt(srt)
        assertEquals(2, cues.size)
        assertEquals(1500L, cues[0].startMs)
        assertEquals(4200L, cues[0].endMs)
        assertEquals("Xin chào mọi người!\nHôm nay đi đâu đây?", cues[0].text)
        assertEquals(5000L, cues[1].startMs)
    }

    @Test
    fun parseWebVttShortTimestampsAndSkipNotes() {
        val vtt = """
            WEBVTT

            NOTE ignore this comment
            00:01.000 --> 00:02.500 align:start

            00:05.200 --> 00:08.100 align:middle
            Line one
            Line two

            01:02:03.400 --> 01:02:06.900
            Late line
        """.trimIndent()
        val cues = DubSubtitleTimeline.parseSrtOrVtt(vtt)
        assertEquals(2, cues.size)
        assertEquals(5200L, cues[0].startMs)
        assertEquals(8100L, cues[0].endMs)
        assertEquals("Line one\nLine two", cues[0].text)
        assertEquals(3723400L, cues[1].startMs)
    }

    @Test
    fun findUpcomingCuesRespectsWindowAndLimit() {
        val cues = listOf(
            TimedDubCue(1_000L, 2_500L, "A"),
            TimedDubCue(6_000L, 8_000L, "B"),
            TimedDubCue(12_000L, 14_000L, "C"),
            TimedDubCue(18_000L, 20_000L, "D"),
            TimedDubCue(25_000L, 27_000L, "E"),
            TimedDubCue(40_000L, 42_000L, "F")
        )
        val upcoming = DubSubtitleTimeline.findUpcomingCues(cues, positionMs = 5_800L, lookaheadMs = 24_000L, maxCount = 3)
        assertEquals(listOf("B", "C", "D"), upcoming.map { it.text })
    }

    @Test
    fun slotBudgetClipsBeforeNextCue() {
        val cues = listOf(
            TimedDubCue(10_000L, 13_000L, "First"),
            TimedDubCue(13_100L, 15_000L, "Second")
        )
        val budget = DubSubtitleTimeline.slotBudgetMsFor(cues, positionMs = 10_050L)
        assertEquals(2970L, budget)
        assertEquals(0L, DubSubtitleTimeline.slotBudgetMsFor(cues, positionMs = 20_000L))
    }

    @Test
    fun computeAutoFitSpeedCatchesUpWithoutExceedingMax() {
        val fastCatchUp = DubSubtitleTimeline.computeAutoFitSpeed(
            audioDurationMs = 3600,
            slotBudgetMs = 3000L,
            elapsedFetchMs = 400L,
            textLength = 50
        )
        assertTrue("Expected > 1.25x catchup, got $fastCatchUp", fastCatchUp > 1.25f)
        assertTrue("Expected <= 1.42x clamp, got $fastCatchUp", fastCatchUp <= 1.42f)

        val livePace = DubSubtitleTimeline.computeAutoFitSpeed(
            audioDurationMs = -1,
            slotBudgetMs = 0L,
            elapsedFetchMs = 0L,
            textLength = 70
        )
        assertEquals(1.18f, livePace, 0.001f)
    }
}
