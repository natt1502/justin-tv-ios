package vn.justindo.tv.player

data class TimedDubCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object DubSubtitleTimeline {
    private val TS_LINE_REGEX =
        Regex("""((?:\d{1,2}:)?\d{2}:\d{2}[.,]\d{3})\s*-->\s*((?:\d{1,2}:)?\d{2}:\d{2}[.,]\d{3})""")

    fun parseSrtOrVtt(raw: String): List<TimedDubCue> {
        val normalized = raw.trimStart('\uFEFF').replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isBlank()) return emptyList()

        val blocks = normalized.split(Regex("""\n\s*\n"""))
        val result = ArrayList<TimedDubCue>(blocks.size)
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }
            val tsIdx = lines.indexOfFirst { TS_LINE_REGEX.containsMatchIn(it) }
            if (tsIdx < 0) continue

            val head = lines.firstOrNull()?.trim().orEmpty()
            if (tsIdx > 0 && (head.startsWith("NOTE", ignoreCase = true) ||
                    head.startsWith("STYLE", ignoreCase = true) ||
                    head.startsWith("REGION", ignoreCase = true))
            ) {
                continue
            }

            val m = TS_LINE_REGEX.find(lines[tsIdx]) ?: continue
            val startMs = parseTimestampMs(m.groupValues[1]) ?: continue
            val rawEndMs = parseTimestampMs(m.groupValues[2]) ?: continue
            val endMs = rawEndMs.coerceAtLeast(startMs + 600L)

            val text = lines.drop(tsIdx + 1)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (text.isBlank()) continue
            result.add(TimedDubCue(startMs = startMs, endMs = endMs, text = text))
        }
        result.sortBy { it.startMs }
        return result
    }

    fun findUpcomingCues(
        cues: List<TimedDubCue>,
        positionMs: Long,
        lookaheadMs: Long = 24_000L,
        maxCount: Int = 4
    ): List<TimedDubCue> {
        if (cues.isEmpty() || maxCount <= 0) return emptyList()
        val floorMs = positionMs - 300L
        val ceilMs = positionMs + lookaheadMs
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs < floorMs) lo = mid + 1 else hi = mid
        }
        val out = ArrayList<TimedDubCue>(maxCount)
        var idx = lo
        while (idx < cues.size && out.size < maxCount) {
            val cue = cues[idx]
            if (cue.startMs > ceilMs) break
            out.add(cue)
            idx++
        }
        return out
    }

    fun slotBudgetMsFor(cues: List<TimedDubCue>, positionMs: Long): Long {
        if (cues.isEmpty()) return 0L
        var lo = 0
        var hi = cues.size - 1
        var anchorIdx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs - 500L <= positionMs) {
                anchorIdx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (anchorIdx < 0) return 0L
        var idx = anchorIdx
        var matchedIdx = -1
        while (idx >= 0 && idx >= anchorIdx - 4) {
            val c = cues[idx]
            if (positionMs <= c.endMs + 400L) {
                matchedIdx = idx
                break
            }
            idx--
        }
        if (matchedIdx < 0) return 0L

        val cue = cues[matchedIdx]
        val nextStart = cues.getOrNull(matchedIdx + 1)?.startMs ?: (cue.endMs + 800L)
        val limitEnd = minOf(cue.endMs + 450L, nextStart - 80L)
        return (limitEnd - positionMs).coerceIn(1_000L, 12_000L)
    }

    fun computeAutoFitSpeed(
        audioDurationMs: Int,
        slotBudgetMs: Long,
        elapsedFetchMs: Long,
        textLength: Int
    ): Float {
        val base = when {
            textLength > 100 -> 1.26f
            textLength > 60 -> 1.18f
            textLength > 30 -> 1.12f
            else -> 1.06f
        }
        if (slotBudgetMs > 0L && audioDurationMs > 0) {
            val remainingMs = (slotBudgetMs - elapsedFetchMs.coerceAtLeast(0L) - 120L).coerceAtLeast(750L)
            val needed = audioDurationMs.toFloat() / remainingMs.toFloat()
            return maxOf(1.04f, needed).coerceIn(1.04f, 1.42f)
        }
        return if (elapsedFetchMs > 350L) (base + 0.08f).coerceAtMost(1.36f) else base
    }

    private fun parseTimestampMs(raw: String): Long? {
        val clean = raw.trim().replace(',', '.')
        val parts = clean.split(':')
        val (hours, mins, secPart) = when (parts.size) {
            2 -> Triple(0L, parts[0].toLongOrNull() ?: return null, parts[1])
            3 -> Triple(
                parts[0].toLongOrNull() ?: return null,
                parts[1].toLongOrNull() ?: return null,
                parts[2]
            )
            else -> return null
        }
        val secPieces = secPart.split('.')
        if (secPieces.size != 2) return null
        val secs = secPieces[0].toLongOrNull() ?: return null
        val ms = secPieces[1].padEnd(3, '0').take(3).toLongOrNull() ?: return null
        return ((hours * 3600L + mins * 60L + secs) * 1000L) + ms
    }
}
