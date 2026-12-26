package io.github.vorpilo.glide

import android.app.Application
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.edit
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Holds the one session, so that turning the phone or leaving the screen does not end it. */
class GlideApp : Application() {
    private val scope = MainScope()
    val folder by lazy { DownloadFolder(this) }

    val session by lazy {
        val networks = Networks(this)
        Session(scope, device(), Build.MODEL, folder, networks::toward)
    }

    /** A random name for this phone, so that the PC can tell phones apart. */
    private fun device(): String {
        val preferences = getSharedPreferences("glide", MODE_PRIVATE)
        return preferences.getString("device", null)
            ?: newID().also { preferences.edit { putString("device", it) } }
    }

    fun send(addresses: List<Uri>) {
        scope.launch {
            val files = PhoneFiles(this@GlideApp)
            val chosen = withContext(Dispatchers.IO) {
                addresses.mapNotNull {
                    try {
                        files.find(it)
                    } catch (_: IOException) {
                        null // counted below
                    }
                }
            }
            session.sendFiles(chosen)
            val refused = addresses.size - chosen.size
            if (refused > 0) say("The phone could not read $refused of the files you chose.")
        }
    }

    fun say(words: String) = Toast.makeText(this, words, Toast.LENGTH_LONG).show()
}
