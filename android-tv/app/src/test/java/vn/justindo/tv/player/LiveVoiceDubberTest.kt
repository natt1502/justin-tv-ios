package vn.justindo.tv.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.justindo.tv.core.runCatchingCancellable
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveVoiceDubberTest {

    @Test
    fun cleanForSpeechStripsTagsAndAnnotations() {
        val raw = "{\\an8}<i>[nhạc kịch tính]</i>\n- Xin chào (cười)!\n- Hôm nay thế nào?"
        val cleaned = LiveVoiceDubber.cleanForSpeech(raw)
        assertEquals("Xin chào ! Hôm nay thế nào?", cleaned)
        assertEquals("", LiveVoiceDubber.cleanForSpeech("[nhạc] ♪♪ ..."))
    }

    @Test
    fun parseWavPcmSupportsStandardAndExtraChunks() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val out = ByteArrayOutputStream()
        fun writeLeInt(v: Int) {
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        }
        fun writeLeShort(v: Short) {
            out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v).array())
        }
        // RIFF + LIST chunk before data
        val totalSize = 4 + (8 + 16) + (8 + 4) + (8 + pcm.size)
        out.write("RIFF".toByteArray())
        writeLeInt(totalSize)
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        writeLeInt(16)
        writeLeShort(1)
        writeLeShort(1)
        writeLeInt(48000)
        writeLeInt(48000 * 2)
        writeLeShort(2)
        writeLeShort(16)
        out.write("LIST".toByteArray())
        writeLeInt(4)
        out.write("INFO".toByteArray())
        out.write("data".toByteArray())
        writeLeInt(pcm.size)
        out.write(pcm)

        val parsed = LiveVoiceDubber.parseWavPcm(out.toByteArray())
        assertNotNull(parsed)
        assertEquals(48000, parsed!!.sampleRate)
        assertEquals(1, parsed.channels)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(pcm.size, parsed.dataLength)
        assertNull(LiveVoiceDubber.parseWavPcm(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun runCatchingCancellableRethrowsCancellationAndCatchesRuntime() {
        var rethrown = false
        try {
            runBlocking {
                runCatchingCancellable<Unit> {
                    throw CancellationException("job cancelled")
                }
            }
        } catch (_: CancellationException) {
            rethrown = true
        }
        assertTrue(rethrown)

        val failed = runCatchingCancellable<Int> {
            throw IllegalStateException("network down")
        }
        assertTrue(failed.isFailure)
        assertEquals("network down", failed.exceptionOrNull()?.message)
    }

    @Test
    fun choosePrefetchVoicePlanKeepsNativeVietnameseWhenLeadTimeSufficient() {
        val hoaimy = DubVoiceCatalog.resolveVoice("hoaimy")
        val namminh = DubVoiceCatalog.resolveVoice("namminh")
        val ava = DubVoiceCatalog.resolveVoice("ava_ml")

        val nativeHoaiMy = LiveVoiceDubber.choosePrefetchVoicePlan(
            profile = hoaimy,
            leadTimeMs = 10_000L,
            nativePrefetchBackedOff = false
        )
        assertEquals("vi-VN-HoaiMyNeural", nativeHoaiMy.edgeVoice)
        assertEquals(14_500L, nativeHoaiMy.timeoutMs)
        assertTrue(nativeHoaiMy.allowNativeFallback)

        val nativeNamMinh = LiveVoiceDubber.choosePrefetchVoicePlan(
            profile = namminh,
            leadTimeMs = 6_000L,
            nativePrefetchBackedOff = false
        )
        assertEquals("vi-VN-NamMinhNeural", nativeNamMinh.edgeVoice)
        assertEquals(14_500L, nativeNamMinh.timeoutMs)

        val urgentFallback = LiveVoiceDubber.choosePrefetchVoicePlan(
            profile = hoaimy,
            leadTimeMs = 3_000L,
            nativePrefetchBackedOff = false
        )
        assertEquals("en-US-AvaMultilingualNeural", urgentFallback.edgeVoice)
        assertEquals(3_500L, urgentFallback.timeoutMs)
        assertEquals(false, urgentFallback.allowNativeFallback)

        val backedOffFallback = LiveVoiceDubber.choosePrefetchVoicePlan(
            profile = namminh,
            leadTimeMs = 15_000L,
            nativePrefetchBackedOff = true
        )
        assertEquals("en-US-BrianMultilingualNeural", backedOffFallback.edgeVoice)
        assertEquals(3_500L, backedOffFallback.timeoutMs)

        val multilingual = LiveVoiceDubber.choosePrefetchVoicePlan(
            profile = ava,
            leadTimeMs = 2_000L,
            nativePrefetchBackedOff = false
        )
        assertEquals("en-US-AvaMultilingualNeural", multilingual.edgeVoice)
        assertEquals(6_000L, multilingual.timeoutMs)
    }

    @Test
    fun offlineTranslatorContainsNonLatinDetectsExtendedScripts() {
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("नमस्ते"))
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("Γεια"))
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("שלום"))
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("សួស្តី"))
        assertEquals(false, OfflineSubtitleTranslator.containsNonLatinScript("Bonjour"))
    }
}
