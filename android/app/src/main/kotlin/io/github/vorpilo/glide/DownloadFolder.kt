package io.github.vorpilo.glide

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

private const val MAX_NAME_BYTES = 200 // Android allows 255 and adds a few of its own

/** Saves files in Download/Glide, where every file app finds them. Android asks for no permission. */
class DownloadFolder(private val context: Context) : Folder {
    private val resolver = context.contentResolver
    private val storage = context.getSystemService(StorageManager::class.java)
    private val saved = context.getSharedPreferences("saved", Context.MODE_PRIVATE)
    private val unfinished = context.getSharedPreferences("unfinished", Context.MODE_PRIVATE)

    override fun tidy() {
        for (address in unfinished.all.values) resolver.delete((address as String).toUri(), null, null)
        unfinished.edit { clear() }
    }

    override fun create(id: String, name: String, size: Long): Part {
        makeRoom(size)
        val details = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, shorten(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Glide")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val folder = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val address = provider { resolver.insert(folder, details) } ?: throw IOException("Android made no file")
        unfinished.edit { putString(id, address.toString()) }
        val file = resolver.openFileDescriptor(address, "w") ?: throw IOException("Android opened no file")
        return Unfinished(id, address, file)
    }

    /** Lets Android clear old cache files of other apps when a big file needs the space. */
    private fun makeRoom(size: Long) {
        val place = context.getExternalFilesDir(null) ?: throw IOException("the storage is not ready")
        val volume = storage.getUuidForPath(place)
        if (size > storage.getAllocatableBytes(volume)) throw NoSpaceException()
        if (size > 0) storage.allocateBytes(volume, size)
    }

    override fun holds(id: String) = find(id) != null

    override fun keep(ids: Set<String>) {
        saved.edit { saved.all.keys.filterNot(ids::contains).forEach { remove(it) } }
    }

    /** Where a saved file is, or null once the user moved or deleted it. */
    fun find(id: String): Uri? {
        val address = saved.getString(id, null)?.toUri() ?: return null
        return try {
            resolver.openFileDescriptor(address, "r")?.use { address }
        } catch (_: FileNotFoundException) {
            null
        }
    }

    private inner class Unfinished(
        private val id: String,
        private val address: Uri,
        file: ParcelFileDescriptor,
    ) : Part {
        private val stream = ParcelFileDescriptor.AutoCloseOutputStream(file)

        override fun write(bytes: ByteArray, from: Int) = noticeFullPhone(stream) {
            write(bytes, from, bytes.size - from)
        }

        override fun finish() {
            stream.use { noticeFullPhone(it) { fd.sync() } }
            val visible = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (provider { resolver.update(address, visible, null, null) } == 0) {
                throw IOException("the file is gone")
            }
            saved.edit { putString(id, address.toString()) }
            unfinished.edit { remove(id) }
        }

        override fun discard() {
            try {
                stream.close()
            } catch (_: IOException) {
                // Closing can report bytes that found no room. They are not wanted any more.
            }
            resolver.delete(address, null, null)
            unfinished.edit { remove(id) }
        }
    }

    private fun noticeFullPhone(stream: FileOutputStream, action: FileOutputStream.() -> Unit) {
        try {
            stream.action()
        } catch (error: IOException) {
            val isFull = (error.cause as? ErrnoException)?.errno == OsConstants.ENOSPC
            throw if (isFull) NoSpaceException(error) else error
        }
    }

    /** Android's file list reports a name or place it cannot use with these two exceptions. */
    private fun <T> provider(action: () -> T): T = try {
        action()
    } catch (error: IllegalArgumentException) {
        throw IOException(error)
    } catch (error: IllegalStateException) {
        throw IOException(error)
    }
}

/** Cuts a name that is too long for Android, but keeps its ending. */
fun shorten(name: String): String {
    if (name.toByteArray().size <= MAX_NAME_BYTES) return name
    val ending = name.substringAfterLast('.', "").let { if (it.length in 1..12) ".$it" else "" }
    var room = MAX_NAME_BYTES - ending.toByteArray().size
    val start = StringBuilder()
    for (letter in name.removeSuffix(ending).codePoints()) {
        val text = Character.toString(letter)
        room -= text.toByteArray().size
        if (room < 0) break
        start.append(text)
    }
    return start.toString() + ending
}
