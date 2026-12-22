package com.thunderstream.app.subtitle

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

@Serializable
data class AndroidSavedSubtitlePref(
    val mediaKey: String,
    val subtitleName: String = "",
    val cachedSrtPath: String = "",
    val offsetMs: Long = 0L,
    val speed: Float = 1.0f,
    val anchorVideoMs: Long = 0L,
    val fontSizeSp: Int = 20,
    val visible: Boolean = true,
    val mode: String = "EXTERNAL", // "EXTERNAL", "EMBEDDED", "NONE"
    val embeddedTrackId: Int = -1,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Lightweight per-video subtitle preference & offline UTF-8 SRT cache for Android,
 * so applied online/sidecar/local subtitles, embedded track choices, "关闭字幕" state,
 * and time-shift/speed adjustments automatically restore after closing or restarting the app.
 */
class AndroidSubtitlePrefsStore(context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    private val rootDir = File(context.applicationContext.filesDir, "subtitles").apply { mkdirs() }
    private val indexFile = File(rootDir, "subtitles.json")
    private val lock = Any()

    fun get(mediaKey: String): AndroidSavedSubtitlePref? = synchronized(lock) {
        loadAllLocked()[mediaKey]
    }

    fun savePref(pref: AndroidSavedSubtitlePref) {
        synchronized(lock) {
            val map = loadAllLocked().toMutableMap()
            map[pref.mediaKey] = pref
            writeAllLocked(map)
        }
    }

    fun saveExternalSubtitle(
        mediaKey: String,
        subtitleName: String,
        cues: List<SubtitleCue>,
        syncConfig: SubtitleSyncConfig
    ) {
        synchronized(lock) {
            val hash = Integer.toHexString(mediaKey.hashCode())
            val srtFile = File(rootDir, "sub_$hash.srt")
            srtFile.writeText(serializeCuesToSrt(cues), Charsets.UTF_8)

            val map = loadAllLocked().toMutableMap()
            map[mediaKey] = AndroidSavedSubtitlePref(
                mediaKey = mediaKey,
                subtitleName = subtitleName,
                cachedSrtPath = srtFile.absolutePath,
                offsetMs = syncConfig.offsetMs,
                speed = syncConfig.speed,
                anchorVideoMs = syncConfig.anchorVideoMs,
                fontSizeSp = syncConfig.fontSizeSp,
                visible = syncConfig.visible,
                mode = "EXTERNAL",
                embeddedTrackId = -1,
                updatedAt = System.currentTimeMillis()
            )
            writeAllLocked(map)
        }
    }

    private fun loadAllLocked(): Map<String, AndroidSavedSubtitlePref> {
        if (!indexFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, AndroidSavedSubtitlePref>>(indexFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyMap())
    }

    private fun writeAllLocked(map: Map<String, AndroidSavedSubtitlePref>) {
        runCatching {
            val tmp = File(rootDir, "subtitles.json.tmp")
            tmp.writeText(json.encodeToString(map), Charsets.UTF_8)
            if (indexFile.exists()) indexFile.delete()
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(json.encodeToString(map), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun serializeCuesToSrt(cues: List<SubtitleCue>): String {
        val sb = StringBuilder(cues.size * 64)
        for ((idx, cue) in cues.withIndex()) {
            sb.append(idx + 1).append('\n')
            sb.append(formatSrtTime(cue.startMs)).append(" --> ").append(formatSrtTime(cue.endMs)).append('\n')
            sb.append(cue.text).append("\n\n")
        }
        return sb.toString()
    }

    private fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val mins = (safe % 3_600_000L) / 60_000L
        val secs = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
    }
}
