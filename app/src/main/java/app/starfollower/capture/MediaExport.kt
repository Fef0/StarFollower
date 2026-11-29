package app.starfollower.capture

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves results into the shared gallery (Pictures/StarFollower) via MediaStore. */
object MediaExport {
    const val FOLDER = "StarFollower"

    data class ExifInfo(
        val exposureSec: Double, val iso: Int, val focalMm: Double, val fNumber: Double,
        val make: String = Build.MANUFACTURER, val model: String = Build.MODEL,
        val description: String = "", val lat: Double? = null, val lon: Double? = null,
    )

    fun saveJpeg(context: Context, bitmap: Bitmap, name: String, exif: ExifInfo?, alsoCopyTo: File? = null, quality: Int = 96): Uri? {
        alsoCopyTo?.let { f -> FileOutputStream(f).use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }; exif?.let { e -> writeExif(f, e) } }
        val uri = insert(context, "$name.jpg", "image/jpeg") ?: return null
        context.contentResolver.openOutputStream(uri)?.use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        if (exif != null) runCatching {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd -> writeExif(ExifInterface(pfd.fileDescriptor), exif) }
        }
        publish(context, uri)
        return uri
    }

    fun saveFile(context: Context, name: String, mime: String, writer: (OutputStream) -> Unit): Uri? {
        val uri = insert(context, name, mime) ?: return null
        context.contentResolver.openOutputStream(uri)?.use { writer(it) }
        publish(context, uri)
        return uri
    }

    private fun insert(context: Context, displayName: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        return context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }

    private fun publish(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= 29) {
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
    }

    private fun writeExif(file: File, e: ExifInfo) = runCatching { writeExif(ExifInterface(file), e) }

    private fun writeExif(x: ExifInterface, e: ExifInfo) {
        x.setAttribute(ExifInterface.TAG_MAKE, e.make)
        x.setAttribute(ExifInterface.TAG_MODEL, e.model)
        x.setAttribute(ExifInterface.TAG_SOFTWARE, "StarFollower")
        x.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, e.exposureSec.toString())
        x.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, e.iso.toString())
        x.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(e.focalMm * 1000).toInt()}/1000")
        x.setAttribute(ExifInterface.TAG_F_NUMBER, e.fNumber.toString())
        x.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, e.description)
        x.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()))
        if (e.lat != null && e.lon != null) x.setLatLong(e.lat, e.lon)
        x.saveAttributes()
    }
}
