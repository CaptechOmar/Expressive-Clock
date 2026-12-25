package app.materialclock.alarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import app.materialclock.R
import app.materialclock.data.ClockStore
import app.materialclock.ui.sheets.SILENT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The ringer.
 *
 * ## Why this one *is* a foreground service
 *
 * Unlike the timer and stopwatch notifications, which are a timestamp the platform renders, a
 * ringing alarm is genuine ongoing work: a looping `MediaPlayer` and a repeating vibration that
 * must keep running with the screen off and the app long since swapped out. That is what a
 * foreground service is for. It is started from an exact alarm's broadcast, which grants the
 * temporary allowlist that makes a background start legal.
 *
 * The declared type is `mediaPlayback`, an honest description of what it does; there is no
 * alarm-specific type in the enum.
 *
 * ## Audio
 *
 * `USAGE_ALARM` is the whole ballgame. It routes to the alarm stream, so the alarm sounds at alarm
 * volume rather than media volume, it survives Do Not Disturb, and it keeps playing when the user
 * is on a call. `setLooping` because an alarm that plays a four-second ringtone once is not one.
 *
 * ## Giving up
 *
 * [app.materialclock.data.AlarmSettings.silenceAfterMinutes] is enforced here rather than by the
 * UI, because by then there may be no UI. When it expires the service stops itself, which is also
 * what makes the notification disappear.
 */
class AlarmService : Service() {

    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    // Everything here runs on the main thread, the same thread onDestroy runs on. That is the
    // point: a Dismiss that lands while a ring is still being set up can no longer interleave
    // with it. With the old Default-dispatcher scope, onDestroy could run between "the store was
    // read" and "the player was started", cancel nothing, and the player then started on a
    // service that was already gone: audio with no notification and nothing left to stop it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ringJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifications.ensureChannels(this)
        when (intent?.action) {
            ACTION_START -> startRinging(intent.getLongExtra(AlarmReceiver.EXTRA_ID, -1L))
            ACTION_START_TIMER -> startTimerChime()
            else -> {
                // Started with startForegroundService, so a promise was made to call startForeground.
                foreground(timerNotification(this))
                stopSelf()
            }
        }
        // Not sticky: a restarted ringer with no intent has no idea which alarm it is, and an
        // alarm that resurrects itself after the user killed the app is a bug report.
        return START_NOT_STICKY
    }

    private var ringingId = -1L
    private var current: android.app.Notification? = null

    private fun startRinging(id: Long) {
        // Already ringing this very alarm: a duplicate delivery. Restarting would only cut the
        // sound off and start it again.
        if (ringing.value && ringingId == id) {
            // startForegroundService still has to be answered with startForeground.
            current?.let(::foreground)
            return
        }
        ringingId = id
        // A second alarm (or a snooze coming due) while one is already ringing replaces it. The
        // old audio must be released first: this service has one `player` field, and overwriting
        // it used to leak the first MediaPlayer, which then kept ringing after Dismiss.
        quiet()
        ringing.value = true
        currentAlarmId = id
        // The notification goes up synchronously, before anything is read, so the service is
        // never in the "promised a foreground notification, has not posted one" state that a quick
        // Dismiss would otherwise turn into a crash, and so the ring screen appears at once.
        foreground(ringingNotification(this, id, "Alarm", update = false))

        ringJob = scope.launch {
            val store = ClockStore(applicationContext)
            val alarm = store.alarmsNow().firstOrNull { it.id == id }
            val settings = store.settingsNow()
            val label = alarm?.label?.ifBlank { null }
            if (label != null) {
                runCatching {
                    NotificationManagerCompat.from(this@AlarmService)
                        .notify(Notifications.ID_RINGING, ringingNotification(this@AlarmService, id, label, update = true))
                }
            }

            val sound = alarm?.soundUri
            // "Silent" is a stored marker, not a URI; parsing it used to fail and fall back to the
            // default tone, so a silent alarm rang at full volume.
            if (sound != SILENT) play(sound?.let(Uri::parse) ?: defaultAlarmUri())
            if (alarm?.vibrate != false) vibrate(ALARM_PATTERN)

            // 0 is "Never". Multiplying it out would `delay(0)` and stop the service on the
            // next dispatch, so the alarm would silence itself the instant it started ringing.
            val minutes = settings.alarms.silenceAfterMinutes
            if (minutes > 0) {
                delay(minutes * 60_000L)
                stopSelf()
            }
        }
    }

    private fun startTimerChime() {
        quiet()
        ringing.value = true
        currentAlarmId = -1L
        foreground(timerNotification(this))
        ringJob = scope.launch {
            val settings = ClockStore(applicationContext).settingsNow()
            val sound = settings.timers.soundUri
            if (sound != SILENT) play(sound?.let(Uri::parse) ?: defaultAlarmUri())
            if (settings.timers.vibrate) vibrate(TIMER_PATTERN)
            val minutes = settings.alarms.silenceAfterMinutes
            if (minutes > 0) {
                delay(minutes * 60_000L)
                stopSelf()
            }
        }
    }

    private fun foreground(n: android.app.Notification) {
        current = n
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(Notifications.ID_RINGING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(Notifications.ID_RINGING, n)
        }
    }

    /** Stops whatever is currently sounding, without touching the notification or the service. */
    private fun quiet() {
        ringJob?.cancel()
        ringJob = null
        releasePlayer()
        vibrator?.cancel()
    }

    private fun releasePlayer() {
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
    }

    /**
     * Asynchronous prepare, started only if this is still the current player when it is ready.
     * `prepare()` on a content URI or a file on slow storage can take a long time, and while it
     * blocked, a Dismiss could destroy the service with the audio still about to start.
     * Releasing a player that is preparing cancels it, so nothing starts after Dismiss.
     */
    private fun play(uri: Uri, isFallback: Boolean = false) {
        releasePlayer()
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            p.setDataSource(this, uri)
            p.isLooping = true
            p.setOnPreparedListener { if (player === it) it.start() }
            // A ringtone the user picked can be deleted, or live on an unmounted SD card. Silence
            // is not an acceptable alarm, so fall back rather than let it fail quietly.
            p.setOnErrorListener { mp, _, _ ->
                if (player === mp && !isFallback) play(defaultAlarmUri(), isFallback = true)
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            if (!isFallback) play(defaultAlarmUri(), isFallback = true) else releasePlayer()
        }
    }

    private fun vibrate(pattern: LongArray) {
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService<VibratorManager>()?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService<Vibrator>()
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        // Index 0 restarts the pattern from its first element, i.e. repeat forever.
        vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0), attrs)
    }

    override fun onDestroy() {
        ringing.value = false
        scope.cancel()
        releasePlayer()
        vibrator?.cancel()
        vibrator = null
        NotificationManagerCompat.from(this).cancel(Notifications.ID_RINGING)
        super.onDestroy()
    }

    private fun defaultAlarmUri(): Uri =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

    companion object {
        const val ACTION_START = "app.materialclock.RING"
        const val ACTION_START_TIMER = "app.materialclock.RING_TIMER"

        /** Half a second on, half off: insistent without being a klaxon. */
        private val ALARM_PATTERN = longArrayOf(0, 500, 500)
        private val TIMER_PATTERN = longArrayOf(0, 300, 200, 300, 900)

        /** True from the moment a ring starts until the service is gone. The ring screen watches it. */
        val ringing = kotlinx.coroutines.flow.MutableStateFlow(false)

        /**
         * The alarm that is ringing, or -1 for a timer chime or nothing. Read only while [ringing] is
         * true, so a stale value after a stop is harmless. A voice "snooze" needs it because the
         * request does not say which alarm.
         */
        @Volatile
        var currentAlarmId: Long = -1L

        fun stop(context: Context) {
            context.stopService(Intent(context, AlarmService::class.java))
            // Belt and braces: if the service was already gone, a stale ringing notification
            // must not outlive it.
            NotificationManagerCompat.from(context).cancel(Notifications.ID_RINGING)
        }

        private fun ringingNotification(context: Context, id: Long, label: String, update: Boolean) =
            Notifications.promote(NotificationCompat.Builder(context, Notifications.CHANNEL_ALARM), "Alarm")
                // An update (the label arriving) must not re-fire the full-screen intent.
                .setOnlyAlertOnce(update)
                .setSmallIcon(R.drawable.ic_stat_alarm)
                .setContentTitle(label)
                .setContentText("Alarm")
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                // The full-screen intent is what wakes the device and puts the dismiss screen in
                // front of a locked phone. It degrades to a heads-up banner where the permission
                // is not held. That is still usable, since both actions are on the notification.
                .setFullScreenIntent(AlarmRingActivity.intent(context, id, label), true)
                .setContentIntent(AlarmRingActivity.intent(context, id, label))
                .addAction(0, "Snooze", Notifications.broadcast(context, ClockActionReceiver.ACTION_SNOOZE, 10, id))
                .addAction(0, "Dismiss", Notifications.broadcast(context, ClockActionReceiver.ACTION_DISMISS, 11, id))
                .build()

        private fun timerNotification(context: Context) =
            Notifications.promote(NotificationCompat.Builder(context, Notifications.CHANNEL_ALARM), "Time's up")
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle("Timer")
                .setContentText("Time's up")
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(Notifications.openApp(context, Notifications.TAB_TIMERS))
                .addAction(0, "Stop", Notifications.broadcast(context, ClockActionReceiver.ACTION_TIMER_CANCEL, 24))
                .build()
    }
}
