package app.materialclock.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.getSystemService
import app.materialclock.core.Alarm
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Puts alarms into `AlarmManager` and takes them out again.
 *
 * ## Why `setAlarmClock` and not `setExactAndAllowWhileIdle`
 *
 * `setAlarmClock` is the only API that means "this is a user-visible alarm clock". It is exempt
 * from Doze and from app-standby buckets outright (no window, no batching, no deferral), and it
 * is the one that lights the alarm glyph in the status bar and feeds the system's "next alarm"
 * surfaces on the lock screen and in Assistant. `setExactAndAllowWhileIdle` gets you the timing
 * and none of the rest, and is rate-limited to roughly once every nine minutes per app, which a
 * snooze can breach.
 *
 * ## Permissions
 *
 * `USE_EXACT_ALARM` is declared and, because the app's core function genuinely is an alarm clock,
 * it is granted at install with no runtime prompt and no settings trip. `SCHEDULE_EXACT_ALARM` is
 * declared alongside it capped at API 32, where `USE_EXACT_ALARM` does not yet exist. The check in
 * [canScheduleExact] therefore only ever fails on 31–32 with the permission revoked.
 *
 * ## One PendingIntent per alarm
 *
 * The request code is the alarm's id, so rescheduling replaces rather than duplicates, and
 * cancelling needs nothing but the id. `FLAG_UPDATE_CURRENT` keeps the extras fresh when a
 * repeating alarm rolls to its next day.
 */
object AlarmScheduler {

    fun canScheduleExact(context: Context): Boolean {
        val am = context.getSystemService<AlarmManager>() ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
    }

    /**
     * @param notBefore epoch millis the next occurrence must come after. The receiver passes the
     * instant the alarm it just handled was *due*, not the instant it happened to run. AlarmManager
     * can deliver a second or more ahead of the wall clock, for instance right after the phone
     * corrected its clock from the network, and then "the next occurrence after now" is the same
     * minute that is ringing: the alarm re-arms itself for a few seconds later and rings twice,
     * which only shows if you dismiss it in between.
     */
    fun schedule(
        context: Context,
        alarm: Alarm,
        zone: ZoneId = ZoneId.systemDefault(),
        notBefore: Long = 0L,
    ) {
        val am = context.getSystemService<AlarmManager>() ?: return
        val now = ZonedDateTime.now(zone)
        val from = if (notBefore > now.toInstant().toEpochMilli()) {
            java.time.Instant.ofEpochMilli(notBefore).atZone(zone)
        } else {
            now
        }
        val next = alarm.nextFire(from)
        if (next == null) {
            cancel(context, alarm.id)
            return
        }
        val at = next.toInstant().toEpochMilli()
        val fire = firePendingIntent(context, alarm.id, at)
        if (canScheduleExact(context)) {
            // The second intent is what the *system* opens when the user taps the status-bar alarm
            // chip. That is the app, not the ringer; passing the ringer here would let a tap
            // start it.
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, showPendingIntent(context)), fire)
        } else {
            // Degraded but not silent: a window alarm still rings, just not to the second.
            am.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, fire)
        }
    }

    fun scheduleAll(context: Context, alarms: List<Alarm>) {
        alarms.forEach { schedule(context, it) }
    }

    fun cancel(context: Context, id: Long) {
        val am = context.getSystemService<AlarmManager>() ?: return
        am.cancel(firePendingIntent(context, id))
    }

    private fun firePendingIntent(context: Context, id: Long, at: Long = 0L): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            id.toInt(),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmReceiver.ACTION_FIRE)
                .putExtra(AlarmReceiver.EXTRA_ID, id)
                // Extras do not take part in PendingIntent matching, so cancel() still finds this.
                .putExtra(AlarmReceiver.EXTRA_AT, at),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun showPendingIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            context.packageManager.getLaunchIntentForPackage(context.packageName)!!,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
