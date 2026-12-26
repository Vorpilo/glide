package io.github.vorpilo.glide

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val CHANNEL = "connection"
private const val NOTICE = 1
private val patience = 10.minutes // the PC forgets this phone after the same time
private val refresh = 1.seconds
private val refreshAwake = 1.minutes

/**
 * Keeps the connection alive while the screen is off or another app is open. It ends with the
 * session: when the PC lets this phone go or stays away, or when the user closes the app.
 */
class GlideService : Service() {
    private lateinit var scope: CoroutineScope
    private lateinit var awake: PowerManager.WakeLock
    private val session get() = (application as GlideApp).session

    override fun onCreate() {
        super.onCreate()
        scope = MainScope()
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glide:files")
        awake.setReferenceCounted(false)
        val notices = getSystemService(NotificationManager::class.java)
        notices.createNotificationChannel(
            NotificationChannel(CHANNEL, "Connection to your PC", NotificationManager.IMPORTANCE_LOW),
        )
        val state = session.state
        ServiceCompat.startForeground(
            this, NOTICE, notice(state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        scope.launch {
            state.map(::notice).conflate().collect {
                notices.notify(NOTICE, it)
                delay(refresh)
            }
        }
        scope.launch { state.map { it.isBusy }.distinctUntilChanged().collectLatest(::stayAwake) }
        scope.launch {
            state.map { it.gate to it.online }.distinctUntilChanged().collectLatest { (gate, online) ->
                if (gate == null && !online) {
                    delay(patience)
                    session.disconnect() // comes back here with a gate
                } else if (gate != null) {
                    session.part()
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /** The user closed the app from the list of recent ones. */
    override fun onTaskRemoved(rootIntent: Intent?) = session.disconnect()

    override fun onDestroy() {
        scope.cancel()
        if (awake.isHeld) awake.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun stayAwake(busy: Boolean) {
        while (busy) {
            awake.acquire((refreshAwake * 2).inWholeMilliseconds) // runs out by itself if the app dies
            delay(refreshAwake)
        }
        if (awake.isHeld) awake.release()
    }

    private fun notice(state: State): Notification {
        val moving = state.items.find { state.files[it.id]?.step == Step.MOVING }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notice)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (moving == null) {
            val title = when {
                state.online -> "Connected to ${state.pc}"
                state.gate == null -> "Looking for your PC"
                else -> "Disconnected"
            }
            return builder.setContentTitle(title).build()
        }
        val percent = if (moving.size == 0L) 0 else (state.files.getValue(moving.id).done * 100 / moving.size).toInt()
        val waiting = state.files.values.count { it.step == Step.QUEUED }
        return builder.setContentTitle(if (moving.from == Side.PC) "Saving ${moving.name}" else "Sending ${moving.name}")
            .setContentText("Do not close Glide until this is finished.")
            .setSubText(if (waiting == 0) "$percent%" else "$percent% · $waiting more to go")
            .setProgress(100, percent, false)
            .build()
    }
}
