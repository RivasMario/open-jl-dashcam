package io.github.rivasmario.opendashcam

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Writes GPS speed to SubRip subtitle files, one per hour, in the app's files folder
 * (Android/data/<package>/files/speed). Each cue is labelled with wall-clock time, so it can be
 * lined up with a clip and opened as a subtitle track in VLC. Speed only, never position.
 */
class SpeedLog(ctx: Context) {
    private val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "speed").apply { mkdirs() }
    private var writer: FileWriter? = null
    private var hourKey = ""
    private var hourStart = LocalDateTime.MIN
    private var index = 0

    @Synchronized
    fun add(value: Int, mph: Boolean) {
        val now = LocalDateTime.now()
        val key = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH"))
        if (key != hourKey) {
            close()
            hourKey = key
            hourStart = now.withMinute(0).withSecond(0).withNano(0)
            val f = File(dir, "$key.srt")
            index = if (f.exists()) f.readLines().count { it.contains(" --> ") } else 0
            writer = FileWriter(f, true)
        }
        val ms = java.time.Duration.between(hourStart, now).toMillis()
        index++
        val clock = now.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        writer?.apply {
            write("$index\n${ts(ms)} --> ${ts(ms + 1000)}\n$value ${if (mph) "mph" else "km/h"}  $clock\n\n")
            flush()
        }
    }

    @Synchronized
    fun close() {
        runCatching { writer?.close() }
        writer = null
        hourKey = ""
    }

    private fun ts(ms: Long) = "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
