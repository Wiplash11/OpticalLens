package com.optik.app

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.util.Locale

/**
 * Photos that still wait for the AI. They are kept as files, so a photo is sharpened later
 * if Android stops the app before the AI is done.
 */
class AiQueue(context: Context) {

    data class Job(val file: File, val uri: Uri, val zoom: Float, val upright: Boolean, val light: Boolean, val tries: Int)

    private val dir = File(context.filesDir, "ki-warteschlange").apply { mkdirs() }

    fun add(photo: File, uri: Uri, zoom: Float, upright: Boolean, light: Boolean): Job {
        val job = Job(photo, uri, zoom, upright, light, 0)
        val target = File(dir, name(job))
        if (!photo.renameTo(target)) {
            photo.copyTo(target, overwrite = true)
            photo.delete()
        }
        return job.copy(file = target)
    }

    /** Call right before the work starts: a photo that made the app crash twice is not tried again. */
    fun started(job: Job): Job {
        val next = job.copy(tries = job.tries + 1)
        val target = File(dir, name(next))
        return if (job.file.renameTo(target)) next.copy(file = target) else job
    }

    fun done(job: Job) { job.file.delete() }

    /** Unfinished photos of an earlier start, oldest first. */
    fun waiting(): List<Job> = dir.listFiles().orEmpty().sortedBy { it.lastModified() }.mapNotNull { f ->
        val job = parse(f)
        if (job == null || job.tries >= MAX_TRIES) { f.delete(); null } else job
    }

    private fun name(j: Job) = String.format(
        Locale.US, "%d_%.3f_%b_%b_%d.jpg", ContentUris.parseId(j.uri), j.zoom, j.upright, j.light, j.tries)

    private fun parse(f: File): Job? = try {
        val p = f.name.removeSuffix(".jpg").split("_")
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, p[0].toLong())
        Job(f, uri, p[1].toFloat(), p[2].toBoolean(), p[3].toBoolean(), p[4].toInt())
    } catch (_: Exception) {
        null
    }

    companion object { const val MAX_TRIES = 2 }
}
