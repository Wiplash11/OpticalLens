package com.optik.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.optik.app.agents.DetailAgent
import com.optik.app.agents.Pixels
import com.optik.app.agents.SharpenAgent
import com.optik.app.agents.ToneAgent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves photos into the phone gallery under Pictures/OPTIKKI, keeping the camera's EXIF data. */
object PhotoSaver {

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
    )

    fun newName(): String =
        "OPTIKKI_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"

    /** Writes [bitmap] as JPEG, copies EXIF from [exifSource] and publishes it to the gallery. */
    fun saveProcessed(
        context: Context, bitmap: Bitmap, exifSource: File, workDir: File,
        upright: Boolean = false, software: String = "OPTIKKI",
    ): Uri {
        val out = File(workDir, "processed_${System.nanoTime()}.jpg")
        return try {
            writeJpeg(bitmap, exifSource, out, upright, software)
            publish(context, out)
        } finally { out.delete() }
    }

    /** Writes [bitmap] to [out] with the EXIF data of [exifSource]. */
    fun writeJpeg(bitmap: Bitmap, exifSource: File, out: File, upright: Boolean, software: String = "OPTIKKI") {
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val src = ExifInterface(exifSource.absolutePath)
        val dst = ExifInterface(out.absolutePath)
        for (tag in EXIF_TAGS) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
        // The bitmap was already rotated upright: tell the gallery not to rotate it again.
        if (upright) dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        dst.setAttribute(ExifInterface.TAG_SOFTWARE, software)
        dst.saveAttributes()
    }

    /** The centre of a photo, 1/[zoom] of its width and height (not rotated). */
    fun decodeCentre(file: File, zoom: Float): Bitmap {
        val raw = BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalStateException("Foto konnte nicht gelesen werden")
        if (zoom <= 1.01f) return raw
        val w = (raw.width / zoom).toInt()
        val h = (raw.height / zoom).toInt()
        val cut = Bitmap.createBitmap(raw, (raw.width - w) / 2, (raw.height - h) / 2, w, h)
        if (cut !== raw) raw.recycle()
        return cut
    }

    /**
     * Lets the AI redraw [file] (its centre when [zoom] > 1), balances the light and replaces the gallery photo [uri].
     * Without the AI model the classic filter is used. Returns false if the photo was left as it is.
     */
    fun enhance(context: Context, file: File, uri: Uri, zoom: Float, upright: Boolean, light: Boolean, progress: (Int) -> Unit): Boolean {
        var bmp = decodeCentre(file, zoom)
        val out = File(context.cacheDir, "ai_${System.nanoTime()}.jpg")
        try {
            val agent = DetailAgent.get(context)
            // Zoomed sections grow up to 4x, but never beyond the size of a normal photo.
            val grow = when {
                zoom > 1.01f -> minOf(zoom, DetailAgent.SCALE.toFloat())
                maxOf(bmp.width, bmp.height) < 3000 -> minOf(3000f / maxOf(bmp.width, bmp.height), 2f)
                else -> 1f
            }
            val w = (bmp.width * grow).toInt()
            val h = (bmp.height * grow).toInt()
            if (agent != null) {
                val src = Pixels(bmp.width, bmp.height, IntArray(bmp.width * bmp.height))
                bmp.getPixels(src.data, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                bmp.recycle()
                val r = agent.enhance(src, w, h, AI_BUDGET_MS, progress).pixels
                if (light) ToneAgent.balance(r)
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.setPixels(r.data, 0, w, 0, 0, w, h)
                SharpenAgent.process(bmp, clarityOnly = true)
            } else {
                val big = Bitmap.createScaledBitmap(bmp, w, h, true).copy(Bitmap.Config.ARGB_8888, true)
                bmp.recycle()
                bmp = big
                SharpenAgent.process(bmp)
                if (light) {
                    val p = Pixels(w, h, IntArray(w * h))
                    bmp.getPixels(p.data, 0, w, 0, 0, w, h)
                    if (ToneAgent.balance(p)) bmp.setPixels(p.data, 0, w, 0, 0, w, h)
                }
            }
            writeJpeg(bmp, file, out, upright)
            context.contentResolver.openOutputStream(uri, "wt")?.use { os -> out.inputStream().use { it.copyTo(os) } }
                ?: return false
            return true
        } finally {
            bmp.recycle()
            out.delete()
        }
    }

    /** Rough limit for one photo; slower phones get a smaller working size instead of a longer wait. */
    private const val AI_BUDGET_MS = 25_000L

    /** Publishes an unmodified camera JPEG to the gallery. */
    fun publish(context: Context, file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, newName())
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/OPTIKKI")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Galerie nicht erreichbar")
        try {
            resolver.openOutputStream(uri)!!.use { os -> file.inputStream().use { it.copyTo(os) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
