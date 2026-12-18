package vn.justindo.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeNeuralTtsTest {

    @Test
    fun secMsGecV2MatchesPythonEdgeTtsGoldenVectors() {
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeNeuralTts.generateSecMsGecV2(1700000000.0)
        )
        assertEquals(
            "B029A7426816F097-4579D112DC47FC3BF432B499C0A282F427C659474AF9BF5FA33CE2C003F9E9C2",
            EdgeNeuralTts.generateSecMsGecV2(1750000123.4)
        )
        assertEquals(
            "EFA505D7ABCCCD29-D0D2AA3770665377EB7B95FEA43873A8C82CD3976A3864EAAD0AEE5D03BB9942",
            EdgeNeuralTts.generateSecMsGecV2(1797613500.0)
        )
    }

    @Test
    fun ssmlAndFullVoiceNameFormatAndEscapeXml() {
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)",
            EdgeNeuralTts.toFullVoiceName("vi-VN-HoaiMyNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (en-US, AvaMultilingualNeural)",
            EdgeNeuralTts.toFullVoiceName("en-US-AvaMultilingualNeural")
        )
        val ssml = EdgeNeuralTts.buildSsml(
            "vi-VN-NamMinhNeural",
            ProsodyParams(rate = "+5%", pitch = "-2Hz", volume = "+0%"),
            "Anh & Em <100%> \"ngay\" 'bây giờ'"
        )
        assertTrue(ssml.contains("Microsoft Server Speech Text to Speech Voice (vi-VN, NamMinhNeural)"))
        assertTrue(ssml.contains("<prosody pitch='-2Hz' rate='+5%' volume='+0%'>"))
        assertTrue(ssml.contains("Anh &amp; Em &lt;100%&gt; &quot;ngay&quot; &apos;bây giờ&apos;"))
    }

    @Test
    fun dubVoiceCatalogResolvesIdsShortNamesAndLegacyNames() {
        assertEquals(9, DubVoiceCatalog.VOICES.size)
        assertEquals("hoaimy", DubVoiceCatalog.resolveVoice(null).id)
        assertEquals("namminh", DubVoiceCatalog.resolveVoice("Hải Đăng").id)
        assertEquals("Hải Đăng", DubVoiceCatalog.resolveVoice("Hải Đăng").shortName)
        assertEquals("namminh", DubVoiceCatalog.resolveVoice("Nam Minh").id)
        assertEquals("en-US-BrianMultilingualNeural", DubVoiceCatalog.resolveVoice("thienminh").fallbackEdgeVoice)
        assertEquals("hoaimy", DubVoiceCatalog.resolveVoice("Mai Anh").id)
        assertEquals("thienminh", DubVoiceCatalog.resolveVoice("Thiện Minh").id)
        assertEquals("andrew_ml", DubVoiceCatalog.resolveVoice("Quang Sơn").id)
        assertEquals("ava_ml", DubVoiceCatalog.resolveVoice("Ava").id)
        assertEquals("hoaimy", DubVoiceCatalog.resolveVoice("unknown-voice-xyz").id)
        assertEquals("dramatic", DubVoiceCatalog.resolveStyle("dramatic").id)
        assertEquals("expressive", DubVoiceCatalog.resolveStyle("unknown").id)
    }

    @Test
    fun computeProsodyAppliesEmotionAndBounds() {
        val voice = DubVoiceCatalog.resolveVoice("hoaimy")
        val expressive = DubVoiceCatalog.resolveStyle("expressive")
        val dramatic = DubVoiceCatalog.resolveStyle("dramatic")

        val excited = DubVoiceCatalog.computeProsody(voice, expressive, "Không thể nào?!")
        assertEquals("+5Hz", excited.pitch)
        assertEquals("+11%", excited.rate)
        assertEquals("+6%", excited.volume)

        val whisper = DubVoiceCatalog.computeProsody(voice, expressive, "Cuối cùng...")
        assertEquals("-3Hz", whisper.pitch)
        assertEquals("-5%", whisper.rate)
        assertEquals("-4%", whisper.volume)

        val longSentence = "Đây là một câu thoại rất dài trong phim hành động để kiểm tra tốc độ đọc tự động không bị trễ nhịp khi phụ đề tiếp theo xuất hiện!"
        val longProsody = DubVoiceCatalog.computeProsody(voice, dramatic, longSentence)
        assertTrue(longProsody.rate.removeSuffix("%").toInt() in 20..40)
        assertTrue(longProsody.pitch.removeSuffix("Hz").toInt() in -15..15)
    }
}
