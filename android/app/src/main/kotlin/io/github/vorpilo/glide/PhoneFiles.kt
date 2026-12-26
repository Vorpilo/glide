package io.github.vorpilo.glide

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Reads the files that the user chose. */
class PhoneFiles(private val context: Context) {
    private val resolver = context.contentResolver

    /** Looks up a chosen file. Throws IOException if it cannot be read or has no known size. */
    fun find(address: Uri): Source {
        var name: String? = null
        var size = -1L
        var taken = 0L
        guarded { resolver.query(address, null, null, null, null) }?.use { row ->
            if (!row.moveToFirst()) return@use
            fun <T> read(column: String, get: (Int) -> T): T? =
                row.getColumnIndex(column).takeIf { it >= 0 && !row.isNull(it) }?.let(get)
            name = read(OpenableColumns.DISPLAY_NAME, row::getString)
            size = read(OpenableColumns.SIZE, row::getLong) ?: size
            taken = read(MediaStore.MediaColumns.DATE_TAKEN, row::getLong) ?: taken
        }
        // The size on disk counts. Other apps sometimes tell an old one.
        open(address).use { if (it.statSize >= 0) size = it.statSize }
        if (size < 0) throw IOException("its size is unknown")
        return Chosen(address, nameFor(name ?: "File", resolver.getType(address), taken), size)
    }

    private fun open(address: Uri): ParcelFileDescriptor =
        guarded { resolver.openFileDescriptor(address, "r") } ?: throw IOException("Android opened no file")

    private fun <T> guarded(action: () -> T): T = try {
        action()
    } catch (error: SecurityException) {
        throw IOException(error) // the permission to read it is over
    }

    private inner class Chosen(
        private val address: Uri,
        override val name: String,
        override val size: Long,
    ) : Source {
        override fun open(offset: Long): InputStream {
            val stream = ParcelFileDescriptor.AutoCloseInputStream(open(address))
            try {
                // Some apps hand out a pipe, which cannot jump. Skipping works for both.
                var left = offset
                while (left > 0) {
                    val skipped = stream.skip(left)
                    if (skipped <= 0) throw IOException("the file got shorter")
                    left -= skipped
                }
            } catch (error: IOException) {
                stream.close()
                throw error
            }
            return stream
        }
    }
}

private val moment = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")

/** Android's photo picker hides the real name behind a number, so the time it was taken takes over. */
fun nameFor(name: String, type: String?, taken: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val stem = name.substringBeforeLast('.')
    val ending = name.substringAfterLast('.', "").ifEmpty {
        type?.let(MimeTypeMap.getSingleton()::getExtensionFromMimeType).orEmpty()
    }
    val full = if (ending.isEmpty()) "" else ".$ending"
    if (taken <= 0 || !stem.all(Char::isDigit)) return stem + full
    val kind = if (type.orEmpty().startsWith("video/")) "Video" else "Photo"
    return "$kind ${moment.withZone(zone).format(Instant.ofEpochMilli(taken))}$full"
}
