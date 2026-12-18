package vn.justindo.tv.player

import vn.justindo.tv.core.I18n
import kotlin.math.roundToInt

data class DubVoiceProfile(
    val id: String,
    val shortName: String,
    val edgeVoice: String,
    val fallbackEdgeVoice: String,
    val basePitchHz: Int,
    val baseRatePct: Int,
    val vieneuVoice: String,
    val isMale: Boolean
) {
    fun displayLabel(): String = "$shortName · ${I18n.dubVoiceDesc(id)}"
}

data class DubEmotionStyle(
    val id: String,
    val pitchDeltaHz: Int,
    val rateDeltaPct: Int,
    val volumeDeltaPct: Int,
    val dynamicProsody: Boolean
)

data class ProsodyParams(
    val rate: String,
    val pitch: String,
    val volume: String
)

object DubVoiceCatalog {
    const val DEFAULT_VOICE_ID = "hoaimy"
    const val DEFAULT_STYLE_ID = "expressive"

    val VOICES: List<DubVoiceProfile> = listOf(
        DubVoiceProfile(
            id = "hoaimy",
            shortName = "Hoài My",
            edgeVoice = "vi-VN-HoaiMyNeural",
            fallbackEdgeVoice = "en-US-AvaMultilingualNeural",
            basePitchHz = 0,
            baseRatePct = 2,
            vieneuVoice = "Mai Anh",
            isMale = false
        ),
        DubVoiceProfile(
            id = "namminh",
            shortName = "Hải Đăng",
            edgeVoice = "vi-VN-NamMinhNeural",
            fallbackEdgeVoice = "en-US-BrianMultilingualNeural",
            basePitchHz = -2,
            baseRatePct = 2,
            vieneuVoice = "Hải Đăng",
            isMale = true
        ),
        DubVoiceProfile(
            id = "thuydung",
            shortName = "Thùy Dung",
            edgeVoice = "vi-VN-HoaiMyNeural",
            fallbackEdgeVoice = "en-US-AvaMultilingualNeural",
            basePitchHz = -4,
            baseRatePct = -4,
            vieneuVoice = "Thùy Dung",
            isMale = false
        ),
        DubVoiceProfile(
            id = "thienminh",
            shortName = "Thiện Minh",
            edgeVoice = "vi-VN-NamMinhNeural",
            fallbackEdgeVoice = "en-US-BrianMultilingualNeural",
            basePitchHz = -7,
            baseRatePct = -3,
            vieneuVoice = "Thiện Minh",
            isMale = true
        ),
        DubVoiceProfile(
            id = "ngochuyen",
            shortName = "Ngọc Huyền",
            edgeVoice = "vi-VN-HoaiMyNeural",
            fallbackEdgeVoice = "en-US-EmmaMultilingualNeural",
            basePitchHz = 6,
            baseRatePct = 7,
            vieneuVoice = "Ngọc Huyền",
            isMale = false
        ),
        DubVoiceProfile(
            id = "ava_ml",
            shortName = "Ava",
            edgeVoice = "en-US-AvaMultilingualNeural",
            fallbackEdgeVoice = "en-US-EmmaMultilingualNeural",
            basePitchHz = 0,
            baseRatePct = 2,
            vieneuVoice = "Mỹ Duyên",
            isMale = false
        ),
        DubVoiceProfile(
            id = "emma_ml",
            shortName = "Emma",
            edgeVoice = "en-US-EmmaMultilingualNeural",
            fallbackEdgeVoice = "en-US-AvaMultilingualNeural",
            basePitchHz = 1,
            baseRatePct = 4,
            vieneuVoice = "Ngọc Trân",
            isMale = false
        ),
        DubVoiceProfile(
            id = "andrew_ml",
            shortName = "Andrew",
            edgeVoice = "en-US-AndrewMultilingualNeural",
            fallbackEdgeVoice = "en-US-BrianMultilingualNeural",
            basePitchHz = -2,
            baseRatePct = 2,
            vieneuVoice = "Quang Sơn",
            isMale = true
        ),
        DubVoiceProfile(
            id = "brian_ml",
            shortName = "Brian",
            edgeVoice = "en-US-BrianMultilingualNeural",
            fallbackEdgeVoice = "en-US-AvaMultilingualNeural",
            basePitchHz = -1,
            baseRatePct = 3,
            vieneuVoice = "Thái Sơn",
            isMale = true
        )
    )

    val STYLES: List<DubEmotionStyle> = listOf(
        DubEmotionStyle(id = "expressive", pitchDeltaHz = 0, rateDeltaPct = 0, volumeDeltaPct = 0, dynamicProsody = true),
        DubEmotionStyle(id = "dramatic", pitchDeltaHz = 1, rateDeltaPct = 3, volumeDeltaPct = 4, dynamicProsody = true),
        DubEmotionStyle(id = "warm", pitchDeltaHz = -4, rateDeltaPct = -5, volumeDeltaPct = -2, dynamicProsody = true),
        DubEmotionStyle(id = "brisk", pitchDeltaHz = 0, rateDeltaPct = 12, volumeDeltaPct = 0, dynamicProsody = true)
    )

    private val LEGACY_MAP: Map<String, String> = mapOf(
        "hải đăng" to "namminh",
        "nam minh" to "namminh",
        "mai anh" to "hoaimy",
        "thiện minh" to "thienminh",
        "thùy dung" to "thuydung",
        "ngọc huyền" to "ngochuyen",
        "quang sơn" to "andrew_ml",
        "ngọc trân" to "emma_ml",
        "thái sơn" to "brian_ml",
        "mỹ duyên" to "ava_ml",
        "adam" to "brian_ml"
    )

    fun resolveVoice(keyOrLegacy: String?): DubVoiceProfile {
        val raw = keyOrLegacy?.trim().orEmpty()
        if (raw.isEmpty()) return VOICES.first()
        val lower = raw.lowercase()
        VOICES.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.shortName.equals(raw, ignoreCase = true) }
            ?.let { return it }
        LEGACY_MAP[lower]?.let { mappedId ->
            VOICES.firstOrNull { it.id == mappedId }?.let { return it }
        }
        return VOICES.first()
    }

    fun resolveStyle(key: String?): DubEmotionStyle {
        val raw = key?.trim().orEmpty()
        return STYLES.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: STYLES.first()
    }

    fun computeProsody(profile: DubVoiceProfile, style: DubEmotionStyle, text: String): ProsodyParams {
        val trimmed = text.trim()
        var pitchHz = profile.basePitchHz + style.pitchDeltaHz
        var ratePct = profile.baseRatePct + style.rateDeltaPct
        var volPct = style.volumeDeltaPct

        if (style.dynamicProsody && trimmed.isNotEmpty()) {
            val amp = if (style.id == "dramatic") 1.4f else 1.0f
            when {
                trimmed.contains("?!") || trimmed.contains("!?") -> {
                    pitchHz += (5f * amp).roundToInt()
                    ratePct += (9f * amp).roundToInt()
                    volPct += (6f * amp).roundToInt()
                }
                trimmed.contains('!') -> {
                    pitchHz += (4f * amp).roundToInt()
                    ratePct += (7f * amp).roundToInt()
                    volPct += (5f * amp).roundToInt()
                }
                trimmed.endsWith('?') -> {
                    pitchHz += (3f * amp).roundToInt()
                    ratePct += (2f * amp).roundToInt()
                }
                trimmed.contains("...") || trimmed.contains('…') -> {
                    pitchHz -= (3f * amp).roundToInt()
                    ratePct -= (7f * amp).roundToInt()
                    volPct -= (4f * amp).roundToInt()
                }
            }
            if (trimmed.length > 110) {
                ratePct += 16
            } else if (trimmed.length > 70) {
                ratePct += 9
            }
        }

        val clampedRate = ratePct.coerceIn(-25, 40)
        val clampedPitch = pitchHz.coerceIn(-15, 15)
        val clampedVol = volPct.coerceIn(-12, 15)

        return ProsodyParams(
            rate = formatSigned(clampedRate, "%"),
            pitch = formatSigned(clampedPitch, "Hz"),
            volume = formatSigned(clampedVol, "%")
        )
    }

    fun isSlowRegionalVoice(edgeVoice: String): Boolean {
        val v = edgeVoice.trim()
        return v.startsWith("vi-VN-", ignoreCase = true) || v.contains("Andrew", ignoreCase = true)
    }

    private fun formatSigned(value: Int, suffix: String): String {
        return if (value >= 0) "+$value$suffix" else "$value$suffix"
    }
}
