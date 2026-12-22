package com.thunderstream.app.subtitle

import kotlin.math.roundToLong

data class SubtitleSyncConfig(
    /**
     * Subtitle speed multiplier (字幕速度 / 时间轴缩放倍率).
     * 1.0f = normal speed.
     * > 1.0f = subtitle progresses faster (use when subtitles fall behind dialogue).
     * < 1.0f = subtitle progresses slower (use when subtitles run ahead of dialogue).
     */
    val speed: Float = 1.0f,
    /**
     * Constant time shift in milliseconds (字幕时间偏移).
     * Positive = show earlier cues sooner (advance subtitle); negative = delay subtitle.
     */
    val offsetMs: Long = 0L,
    /**
     * Optional anchor timestamp in video milliseconds.
     * Speed scaling pivots around [anchorVideoMs], so locking the current moment
     * fixes gradual drift without breaking sync at the current scene.
     */
    val anchorVideoMs: Long = 0L,
    val fontSizeSp: Int = 20,
    val visible: Boolean = true
) {
    fun mapVideoTimeToSubtitleTime(videoTimeMs: Long): Long {
        val delta = videoTimeMs - anchorVideoMs
        val scaledDelta = (delta.toDouble() * speed.toDouble()).roundToLong()
        return anchorVideoMs + scaledDelta + offsetMs
    }
}

data class SubtitleSpeedPreset(
    val label: String,
    val description: String,
    val speed: Float
)

/**
 * High-performance subtitle lookup & timing synchronization engine.
 * Supports real-time subtitle speed scaling, anchor-point drift correction,
 * millisecond offset shifts, and O(log N) cue queries for smooth 60fps UI overlay.
 */
object SubtitleSyncEngine {

    val SPEED_PRESETS = listOf(
        SubtitleSpeedPreset("0.959x", "25→23.976fps", 0.95904f),
        SubtitleSpeedPreset("0.999x", "24→23.976fps", 0.99900f),
        SubtitleSpeedPreset("1.000x", "原速", 1.00000f),
        SubtitleSpeedPreset("1.001x", "23.976→24fps", 1.00100f),
        SubtitleSpeedPreset("1.043x", "23.976→25fps", 1.04271f)
    )

    const val MIN_SPEED = 0.50f
    const val MAX_SPEED = 2.00f

    /**
     * Returns all active subtitle cues (joined by newline if overlapping, e.g. bilingual tracks)
     * at the given [videoPositionMs] under [config].
     */
    fun getActiveSubtitleText(
        cues: List<SubtitleCue>,
        videoPositionMs: Long,
        config: SubtitleSyncConfig
    ): String {
        if (!config.visible || cues.isEmpty()) return ""
        val subTimeMs = config.mapVideoTimeToSubtitleTime(videoPositionMs)
        if (subTimeMs < 0L) return ""

        // Binary search for the rightmost cue with startMs <= subTimeMs
        var low = 0
        var high = cues.lastIndex
        var candidate = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMs <= subTimeMs) {
                candidate = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (candidate < 0) return ""

        // Walk backward a short window to collect overlapping cues (e.g., top/bottom bilingual ASS cues)
        val active = mutableListOf<SubtitleCue>()
        var idx = candidate
        val windowFloor = (candidate - 12).coerceAtLeast(0)
        while (idx >= windowFloor) {
            val cue = cues[idx]
            if (subTimeMs in cue.startMs..cue.endMs) {
                active.add(cue)
            }
            idx--
        }
        if (active.isEmpty()) return ""
        return active.asReversed().joinToString("\n") { it.text }
    }
}
