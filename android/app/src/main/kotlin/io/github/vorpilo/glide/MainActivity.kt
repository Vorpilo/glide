package io.github.vorpilo.glide

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The header is dark in both themes.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        // Android would lay a white strip behind its own buttons.
        window.isNavigationBarContrastEnforced = false
        super.onCreate(savedInstanceState)
        val app = application as GlideApp
        setContent { GlideTheme { GlideScreen(app.session, { open(app, it) }, app::send, app::say) } }
        keepConnected(app.session)
    }

    /** Android lets an app start such a service only while it is on the screen. */
    private fun keepConnected(session: Session) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                session.state.map { it.online }.distinctUntilChanged().filter { it }.collect {
                    startForegroundService(Intent(this@MainActivity, GlideService::class.java))
                }
            }
        }
    }

    private fun open(app: GlideApp, item: Item) {
        val file = app.folder.find(item.id)
        if (file == null) {
            app.say("This file is no longer in Download/Glide.")
            return
        }
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(file, contentResolver.getType(file))
        try {
            startActivity(view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            app.say("No app on this phone opens this kind of file. It is in Download/Glide.")
        }
    }
}
