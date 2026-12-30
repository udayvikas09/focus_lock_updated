package com.focuslock.app

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * A repeating daily lock window. Days is a bit mask: bit 0 = Sunday ... bit 6 = Saturday.
 * If end is earlier than start, the window runs past midnight.
 */
data class Schedule(val startMin: Int, val endMin: Int, val days: Int) {
    companion object {
        fun decode(s: String): Schedule? {
            val p = s.split("|")
            if (p.size != 3) return null
            return try {
                Schedule(p[0].toInt(), p[1].toInt(), p[2].toInt())
            } catch (e: NumberFormatException) {
                null
            }
        }
    }
}

/**
 * Native side of the lock. The web UI decides what to lock and for how long, then pushes it
 * here with sync(). The blocker services read these values, so blocking keeps working even
 * if the UI is closed.
 */
object FocusPrefs {
    private const val FILE = "focus_lock_native"
    private const val KEY_END = "end_time_ms"
    private const val KEY_TOTAL = "session_total_ms"
    private const val KEY_END_ELAPSED = "end_elapsed_ms"
    private const val KEY_BOOT = "end_boot_count"
    private const val KEY_LEFT = "left_ms"
    private const val KEY_BLOCKED = "blocked_packages"
    private const val KEY_SCHEDULES = "schedules"
    private const val KEY_INTENT = "intent"
    private const val KEY_PREMIUM = "premium"
    private const val KEY_PREMIUM_CHECKED = "premium_checked_ms"
    private const val GRACE_MS = 3L * 24 * 60 * 60 * 1000 // works offline for 3 days

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ---------------- Lock state ----------------

    fun blocked(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_BLOCKED, emptySet()) ?: emptySet()

    fun activeIntent(ctx: Context): String = prefs(ctx).getString(KEY_INTENT, "") ?: ""

    private fun bootCount(ctx: Context): Int =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun autoTimeOn(ctx: Context): Boolean =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.AUTO_TIME, 0) == 1

    /**
     * Time left in the manual session. Within one boot it is measured with elapsedRealtime(),
     * which changing the phone's clock does not affect. That counter restarts on reboot, so
     * after a restart we use the clock only if automatic time is on. Otherwise we resume from
     * the last saved value (time spent switched off then doesn't count).
     */
    fun manualRemainingMs(ctx: Context): Long {
        val p = prefs(ctx)
        val endWall = p.getLong(KEY_END, 0L)
        if (endWall <= 0L) return 0L
        val known = p.contains(KEY_BOOT)
        val saved = if (known) p.getLong(KEY_LEFT, 0L) else Long.MAX_VALUE
        if (saved <= 0L) return 0L

        val boot = bootCount(ctx)
        val elapsed = SystemClock.elapsedRealtime()
        if (known && p.getInt(KEY_BOOT, 0) == boot) {
            val left = (p.getLong(KEY_END_ELAPSED, 0L) - elapsed).coerceAtLeast(0L)
            // Save a checkpoint about every 10 seconds, and when the session finishes
            if (saved - left >= 10_000L || left == 0L) p.edit().putLong(KEY_LEFT, left).apply()
            return left
        }

        // First read since a restart (or since updating from the old version)
        val byClock = (endWall - System.currentTimeMillis()).coerceAtLeast(0L)
        val left = when {
            !known -> byClock
            autoTimeOn(ctx) -> minOf(byClock, saved)
            else -> saved
        }
        p.edit()
            .putLong(KEY_END_ELAPSED, elapsed + left)
            .putInt(KEY_BOOT, boot)
            .putLong(KEY_LEFT, left)
            .apply()
        return left
    }

    /** End of the manual session in terms of the phone's current clock, or 0. */
    private fun manualEnd(ctx: Context): Long {
        val left = manualRemainingMs(ctx)
        return if (left > 0L) System.currentTimeMillis() + left else 0L
    }

    /** The moment the current lock ends (manual session or schedule), or 0 if not locked. */
    fun endTime(ctx: Context): Long {
        val now = System.currentTimeMillis()
        val end = maxOf(manualEnd(ctx), scheduleEnd(ctx, now))
        return if (end > now) end else 0L
    }

    fun isActive(ctx: Context): Boolean = endTime(ctx) > 0L

    fun remainingMs(ctx: Context): Long =
        (endTime(ctx) - System.currentTimeMillis()).coerceAtLeast(0L)

    /** 0..1 fraction of the current manual session that is left (schedules show as full). */
    fun progressLeft(ctx: Context): Float {
        val total = prefs(ctx).getLong(KEY_TOTAL, 0L)
        if (total <= 0L) return 1f
        val left = manualRemainingMs(ctx).toFloat() / total
        return left.coerceIn(0f, 1f)
    }

    /**
     * Called by the web UI. A running lock can be extended but never shortened from here, and
     * apps can be added to it but not removed, so the UI can't be used to weaken a session.
     */
    fun syncSession(ctx: Context, endMs: Long, totalMs: Long, packages: Set<String>, intent: String) {
        val now = System.currentTimeMillis()
        val activeNow = isActive(ctx)
        val duration = endMs - now
        // The UI re-sends the same end time often; only a different, clearly later one counts
        val newSession = duration > 0L &&
            endMs != prefs(ctx).getLong(KEY_END, 0L) &&
            duration > manualRemainingMs(ctx) + 5_000L
        val combined = if (activeNow) blocked(ctx) + packages else packages
        val ed = prefs(ctx).edit()
        if (newSession) {
            ed.putLong(KEY_END, endMs)
                .putLong(KEY_END_ELAPSED, SystemClock.elapsedRealtime() + duration)
                .putInt(KEY_BOOT, bootCount(ctx))
                .putLong(KEY_LEFT, duration)
                .putLong(KEY_TOTAL, totalMs)
                .putString(KEY_INTENT, intent)
        }
        if (!activeNow || newSession) {
            ed.putStringSet(KEY_BLOCKED, combined)
        }
        ed.apply()
    }

    /** Schedules use the same text format as the web UI: "start|end|days;start|end|days". */
    fun setSchedules(ctx: Context, raw: String) {
        if (isActive(ctx)) return // can't be edited during a lock
        prefs(ctx).edit().putString(KEY_SCHEDULES, raw).apply()
    }

    // ---------------- Plan (set only by Google Play Billing) ----------------

    fun setPremium(ctx: Context, premium: Boolean) {
        prefs(ctx).edit()
            .putBoolean(KEY_PREMIUM, premium)
            .putLong(KEY_PREMIUM_CHECKED, System.currentTimeMillis())
            .apply()
    }

    fun isPremium(ctx: Context): Boolean {
        // Paywall removed: every feature is unlocked for everyone.
        return true
    }

    // ---------------- Schedules (Premium) ----------------

    private fun schedules(ctx: Context): List<Schedule> {
        val raw = prefs(ctx).getString(KEY_SCHEDULES, "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split(";").mapNotNull { Schedule.decode(it) }
    }

    private fun scheduleEnd(ctx: Context, nowMs: Long): Long {
        if (!isPremium(ctx)) return 0L
        val list = schedules(ctx)
        if (list.isEmpty()) return 0L
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        var best = 0L
        for (s in list) {
            val end = windowEnd(s, now)
            if (end > best) best = end
        }
        return best
    }

    private fun windowEnd(s: Schedule, now: Calendar): Long {
        if (s.startMin == s.endMin) return 0L
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val dow = now.get(Calendar.DAY_OF_WEEK) - 1 // 0 = Sunday
        val today = ((s.days shr dow) and 1) == 1
        val yesterday = ((s.days shr ((dow + 6) % 7)) and 1) == 1
        if (s.startMin < s.endMin) {
            if (today && nowMin >= s.startMin && nowMin < s.endMin) return endAt(now, 0, s.endMin)
        } else {
            if (today && nowMin >= s.startMin) return endAt(now, 1, s.endMin)
            if (yesterday && nowMin < s.endMin) return endAt(now, 0, s.endMin)
        }
        return 0L
    }

    private fun endAt(now: Calendar, dayOffset: Int, minuteOfDay: Int): Long {
        val c = now.clone() as Calendar
        c.add(Calendar.DAY_OF_YEAR, dayOffset)
        c.set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
        c.set(Calendar.MINUTE, minuteOfDay % 60)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    // ---------------- Distractions blocked ----------------

    private fun dayKey(): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Calendar.getInstance().time)

    fun blocksToday(ctx: Context): Int = prefs(ctx).getInt("blk_${dayKey()}", 0)

    fun addBlock(ctx: Context) {
        val key = "blk_${dayKey()}"
        val p = prefs(ctx)
        p.edit().putInt(key, p.getInt(key, 0) + 1).apply()
    }
}
