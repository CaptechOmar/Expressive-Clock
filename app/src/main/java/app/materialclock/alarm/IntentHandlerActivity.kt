package app.materialclock.alarm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.AlarmClock
import app.materialclock.MainActivity
import app.materialclock.core.Alarm
import app.materialclock.core.ClockTimer
import app.materialclock.core.TimerState
import app.materialclock.data.ClockStore
import app.materialclock.ui.sheets.SILENT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * The door for the standard Android alarm and timer intents, which is how Gemini, Google
 * Assistant, Bixby and other apps ask a clock app to do something ("set an alarm for 7").
 *
 * They never talk to the app directly. The assistant turns the sentence into one of the
 * `android.provider.AlarmClock` intents and the system hands it to whichever app registered for
 * it, so this activity is the whole integration.
 *
 * ## Why an activity and not a receiver
 *
 * Those intents are delivered with `startActivity`, so an activity is the only thing that can
 * receive them. It is translucent and finishes as soon as the store has been written, so a voice
 * command does not flash a screen. The app itself is only opened when the caller did not pass
 * `EXTRA_SKIP_UI`, or when the request was too incomplete to act on.
 *
 * ## Same path as the app
 *
 * Everything goes through [ClockStore] and then the schedulers, which is exactly what the view
 * model does, so an alarm made by voice is indistinguishable from one made on screen.
 *
 * ## One timer
 *
 * The app holds a single timer, so "set a timer" replaces whatever is running.
 */
class IntentHandlerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        val request = intent
        CoroutineScope(Dispatchers.Default).launch {
            // A malformed request from some other app must never crash the activity: it would be
            // reported as a crash of the clock, for something the clock did not do.
            val tab = runCatching { handle(app, request) }.getOrNull()
            runOnUiThread {
                if (tab != null) {
                    startActivity(
                        Intent(app, MainActivity::class.java)
                            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            .putExtra(Notifications.EXTRA_TAB, tab)
                    )
                }
                finish()
            }
        }
    }

    /** Returns the tab to open, or null when nothing should be shown. */
    private suspend fun handle(context: Context, request: Intent): String? {
        val store = ClockStore(context)
        return when (request.action) {
            AlarmClock.ACTION_SET_ALARM -> setAlarm(context, store, request)
            AlarmClock.ACTION_SET_TIMER -> setTimer(context, store, request)
            AlarmClock.ACTION_SHOW_TIMERS -> Notifications.TAB_TIMERS
            AlarmClock.ACTION_DISMISS_ALARM -> dismissAlarm(context, store, request)
            AlarmClock.ACTION_SNOOZE_ALARM -> snoozeAlarm(context, store, request)
            AlarmClock.ACTION_DISMISS_TIMER -> dismissTimer(context, store)
            else -> null
        }
    }

    /* ── Set alarm ──────────────────────────────────────────────────────────────────────────── */

    private suspend fun setAlarm(context: Context, store: ClockStore, request: Intent): String? {
        val hour = if (request.hasExtra(AlarmClock.EXTRA_HOUR)) {
            request.getIntExtra(AlarmClock.EXTRA_HOUR, -1)
        } else {
            -1
        }
        // No usable time is a request to *start* making an alarm, so show the app regardless of
        // EXTRA_SKIP_UI. There is nothing to create silently.
        if (hour !in 0..23) return Notifications.TAB_ALARMS

        val minutes = request.getIntExtra(AlarmClock.EXTRA_MINUTES, 0).coerceIn(0, 59)
        val days = request.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS)
            ?.mapNotNull(::calendarDay)
            ?.toSet()
            .orEmpty()
        val ringtone = request.getStringExtra(AlarmClock.EXTRA_RINGTONE)?.takeIf { it.isNotBlank() }
        val alarm = Alarm(
            id = store.nextId(),
            time = LocalTime.of(hour, minutes),
            label = request.getStringExtra(AlarmClock.EXTRA_MESSAGE).orEmpty(),
            days = days,
            enabled = true,
            vibrate = request.getBooleanExtra(AlarmClock.EXTRA_VIBRATE, true),
            // The platform's "silent" marker and this app's are the same string, but say so
            // explicitly rather than lean on that.
            soundUri = if (ringtone == AlarmClock.VALUE_RINGTONE_SILENT) SILENT else ringtone,
        )
        // Same ordering the editor uses, so the list does not jump when the app opens.
        store.updateAlarms { list ->
            (list + alarm).sortedWith(compareBy({ it.time.hour }, { it.time.minute }))
        }
        AlarmScheduler.schedule(context, alarm)
        return Notifications.TAB_ALARMS.takeUnless { request.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false) }
    }

    /** `Calendar.SUNDAY` is 1 and `Calendar.SATURDAY` is 7, which is not `DayOfWeek`'s numbering. */
    private fun calendarDay(day: Int): DayOfWeek? = when (day) {
        1 -> DayOfWeek.SUNDAY
        in 2..7 -> DayOfWeek.of(day - 1)
        else -> null
    }

    /* ── Set timer ──────────────────────────────────────────────────────────────────────────── */

    private suspend fun setTimer(context: Context, store: ClockStore, request: Intent): String? {
        val seconds = request.getIntExtra(AlarmClock.EXTRA_LENGTH, 0)
        // Documented range is 1 second to 24 hours. Anything else is not a timer.
        if (seconds !in 1..86_400) return Notifications.TAB_TIMERS

        val total = Duration.ofSeconds(seconds.toLong())
        val timer = ClockTimer(
            id = store.nextId(),
            label = request.getStringExtra(AlarmClock.EXTRA_MESSAGE)?.ifBlank { null } ?: "Timer",
            total = total,
            state = TimerState.RUNNING,
            deadlineElapsedMillis = SystemClock.elapsedRealtime() + total.toMillis(),
        )
        // Replaces a running timer: putTimer overwrites it and sync cancels its old expiry alarm.
        store.putTimer(timer)
        TimerScheduler.sync(context, timer)
        return Notifications.TAB_TIMERS.takeUnless { request.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false) }
    }

    private suspend fun dismissTimer(context: Context, store: ClockStore): String? {
        // The same three steps as the Cancel button on the timer notification.
        AlarmService.stop(context)
        store.putTimer(null)
        TimerScheduler.sync(context, null)
        return null
    }

    /* ── Dismiss and snooze ─────────────────────────────────────────────────────────────────── */

    private suspend fun dismissAlarm(context: Context, store: ClockStore, request: Intent): String? {
        val mode = request.getStringExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE)

        // "Stop the alarm" while it is ringing, or "dismiss my next alarm" when the next one is
        // the one making the noise: silence it rather than switching something else off.
        if (mode == SEARCH_MODE_ONGOING || (mode == AlarmClock.ALARM_SEARCH_MODE_NEXT && AlarmService.ringing.value)) {
            AlarmService.stop(context)
            return null
        }

        val now = ZonedDateTime.now()
        val armed = store.alarmsNow().filter { it.enabled }
        val targets: List<Alarm> = when (mode) {
            AlarmClock.ALARM_SEARCH_MODE_ALL -> armed
            AlarmClock.ALARM_SEARCH_MODE_NEXT -> listOfNotNull(
                armed.mapNotNull { a -> a.nextFire(now)?.let { a to it } }.minByOrNull { it.second }?.first
            )
            AlarmClock.ALARM_SEARCH_MODE_TIME -> {
                val h = request.getIntExtra(AlarmClock.EXTRA_HOUR, -1)
                val m = request.getIntExtra(AlarmClock.EXTRA_MINUTES, 0)
                // A spoken "7" arrives as hour 7 plus an AM/PM flag; without the flag the hour is
                // already 24-hour.
                val hour24 = if (request.hasExtra(AlarmClock.EXTRA_IS_PM) && h in 1..12) {
                    if (request.getBooleanExtra(AlarmClock.EXTRA_IS_PM, false)) h % 12 + 12 else h % 12
                } else {
                    h
                }
                armed.filter { it.time.hour == hour24 && it.time.minute == m }
            }
            AlarmClock.ALARM_SEARCH_MODE_LABEL -> {
                val wanted = request.getStringExtra(AlarmClock.EXTRA_MESSAGE).orEmpty()
                armed.filter { wanted.isNotBlank() && it.label.contains(wanted, ignoreCase = true) }
            }
            else -> emptyList()
        }
        if (targets.isEmpty()) return null

        // Switched off, not deleted: a spoken "cancel my work alarm" must not destroy a repeating
        // alarm that took a minute to set up. It is one tap to turn back on.
        val ids = targets.map { it.id }.toSet()
        store.updateAlarms { list ->
            list.map { if (it.id in ids) it.copy(enabled = false, snoozedUntilMillis = null) else it }
        }
        ids.forEach { AlarmScheduler.cancel(context, it) }
        return null
    }

    private suspend fun snoozeAlarm(context: Context, store: ClockStore, request: Intent): String? {
        // Same rule as the notification's Snooze button: nothing ringing means a stale request.
        if (!AlarmService.ringing.value) return null
        val id = AlarmService.currentAlarmId
        AlarmService.stop(context)
        if (id < 0) return null

        val minutes = request.getIntExtra(AlarmClock.EXTRA_ALARM_SNOOZE_DURATION, -1)
            .takeIf { it > 0 } ?: store.settingsNow().alarms.snoozeMinutes
        val due = System.currentTimeMillis() + minutes * 60_000L
        val updated = store.updateAlarms { list ->
            // enabled = true re-arms a one-shot, which firing disabled; see ClockActionReceiver.
            list.map { if (it.id == id) it.copy(snoozedUntilMillis = due, enabled = true) else it }
        }
        updated.firstOrNull { it.id == id }?.let { AlarmScheduler.schedule(context, it) }
        return null
    }

    private companion object {
        /**
         * `AlarmClock.ALARM_SEARCH_MODE_ONGOING`, written out. It is newer than the other search
         * modes and a literal keeps the build independent of which API level has the constant.
         */
        const val SEARCH_MODE_ONGOING = "android.ongoing"
    }
}
