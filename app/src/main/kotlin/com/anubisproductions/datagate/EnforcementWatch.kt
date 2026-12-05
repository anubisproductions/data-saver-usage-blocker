package com.anubisproductions.datagate

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Notices when blocking has stopped, and says so.
 *
 * F18: the engine was down for 23 hours on the maintainer's own phone after a Play update.
 * The rules still read "Restricted", the dashboard still showed numbers, and the only
 * always-visible evidence that enforcement ever existed - the ongoing notification - is
 * posted *by* the service, so it died with it. The failure was discovered because a child
 * saw ads in a blocked game.
 *
 * F14 had already added `MY_PACKAGE_REPLACED` to restore the engine, and that receiver
 * demonstrably fires. It still was not enough, and the reason it was not enough is the
 * point of this file: **a restore path that can fail silently is not a guarantee.** Every
 * branch of `BootReceiver` that gives up reports to logcat, which nobody reads on their own
 * phone. So the app now checks the thing it promises, on a schedule, and tells the user
 * when the promise is not being kept.
 *
 * Deliberately built on `AlarmManager` and nothing else. `WorkManager` would be the
 * conventional answer and it would be the wrong one here: this app ships with exactly one
 * dependency and no `INTERNET` permission, and that is the product. An inexact repeating
 * alarm needs no permission, no library and no new manifest entry beyond the receiver.
 */
object EnforcementWatch {

    private const val PREFS = "datagate_enforcement"

    /**
     * Whether the user wants blocking on, as distinct from whether it is on.
     *
     * Without this the watchdog cannot tell "the engine died" from "the user switched it
     * off", and would nag everyone who deliberately turned blocking off while keeping their
     * rules. Set when the tunnel comes up, cleared when the user stops it.
     *
     * **Defaults to true.** An install that predates this file has no stored value, and the
     * safe reading of that silence is that someone who has rules wants them enforced -
     * which is also the behaviour `BootReceiver` already had.
     */
    private const val KEY_DESIRED = "desired"
    private const val KEY_ALWAYS_ON_SNOOZED_UNTIL = "always_on_snoozed_until"

    const val ACTION_CHECK = "com.anubisproductions.datagate.action.CHECK_ENFORCEMENT"

    /** Separate from the engine channel on purpose - see [warn]. */
    private const val ALERT_CHANNEL = "datagate_enforcement"

    /** 1 belongs to the foreground-service notification. */
    private const val WARNING_ID = 2

    private const val REQUEST_CODE = 100

    /** A week. Long enough that declining in Settings is respected, short enough to re-ask. */
    private const val ALWAYS_ON_SNOOZE_MS = 7L * 24 * 60 * 60 * 1000

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun desired(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_DESIRED, true)

    // ------------------------------------------------------------------ transitions

    /** The tunnel is up. Nothing to warn about, and the watchdog should be armed. */
    fun onEngineUp(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_DESIRED, true).apply()
        clear(ctx)
        schedule(ctx)
    }

    /**
     * The user stopped blocking. Not a failure: clear the warning and stand down, or the
     * app would badger someone for a choice they just made.
     */
    fun onUserStopped(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_DESIRED, false).apply()
        clear(ctx)
        cancel(ctx)
    }

    /**
     * The one question this file exists to ask: are the rules actually being enforced?
     *
     * Safe to call from anywhere. Reads SharedPreferences and a volatile flag - no
     * NetworkStats, so none of F17 applies.
     */
    fun check(ctx: Context) {
        if (Rules.blockedAny(ctx).isEmpty() || !desired(ctx)) {
            // Nothing is promised, so nothing can be broken.
            clear(ctx)
            cancel(ctx)
            return
        }
        if (BlockVpnService.isRunning) {
            clear(ctx)
            return
        }

        /*
         * Rules are per transport, and the engine stops itself when none apply to the
         * network currently carrying traffic - "no mobile data, Wi-Fi is fine" means an
         * idle engine on Wi-Fi, which is correct behaviour and not a fault.
         *
         * Asking blockedAny() here instead would warn that user every hour, all day, about
         * a tunnel that is absent exactly as designed. A warning that cries wolf is worse
         * than no warning: it trains the one person who needs to act to swipe it away.
         *
         * Safe to read the real transport here because this line is only reached with the
         * engine down. While it is up the active network reports TRANSPORT_VPN, which is
         * why BlockVpnService has to ask with a NOT_VPN request instead.
         */
        if (Rules.blockedOn(ctx, currentKind(ctx)).isEmpty()) {
            clear(ctx)
            return
        }

        Log.w(AttemptLog.TAG, "ENFORCEMENT-DOWN rules exist and the engine is not running")
        warn(ctx)
    }

    /** Falls back to mobile when the transport is unknown, as BlockVpnService does. */
    private fun currentKind(ctx: Context): NetKind {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return NetKind.MOBILE
        val caps = runCatching {
            cm.getNetworkCapabilities(cm.activeNetwork)
        }.getOrNull() ?: return NetKind.MOBILE
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) NetKind.WIFI
        else NetKind.MOBILE
    }

    // ------------------------------------------------------------------ the alarm

    private fun intent(ctx: Context) =
        Intent(ctx, EnforcementWatchReceiver::class.java).setAction(ACTION_CHECK)

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        REQUEST_CODE,
        intent(ctx),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * Arm the periodic check. Idempotent - the same PendingIntent replaces any earlier one.
     *
     * `ELAPSED_REALTIME`, not `_WAKEUP`, and inexact: a data saver that wakes the handset
     * every hour to ask itself a question is a worse app than one that finds out a little
     * later. App Standby will stretch this further on a phone that rarely opens the app,
     * which is accepted - catching a silent stop within hours is the whole improvement over
     * catching it in a day, or never.
     *
     * Alarms do not survive a reboot; `BootReceiver` re-arms, and so does the dashboard.
     */
    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_HOUR,
                AlarmManager.INTERVAL_HOUR,
                pending(ctx),
            )
        }.onFailure { Log.w(AttemptLog.TAG, "could not arm enforcement watch: ${it.message}") }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(pending(ctx)) }
    }

    // ------------------------------------------------------------------ the warning

    /**
     * Its own channel, not the engine's and not a shared "alerts" one.
     *
     * The engine channel is `IMPORTANCE_LOW` and must stay there - Android forces an
     * ongoing foreground-service notification back up anyway (see BlockVpnService). This
     * one has to interrupt, once, because the user is currently unprotected and believes
     * otherwise.
     *
     * Keeping it separate from the quota alerts planned in ENGAGEMENT_PLAN matters: a user
     * who silences "you have used 75% of today's data" must not thereby silence "nothing is
     * being blocked". Those are not the same message and should not share a switch.
     */
    private fun warn(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL,
                    ctx.getString(R.string.notif_channel_enforcement),
                    NotificationManager.IMPORTANCE_HIGH,
                )
            )
        }

        val open = PendingIntent.getActivity(
            ctx,
            REQUEST_CODE,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, ALERT_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx).setPriority(Notification.PRIORITY_HIGH)
        }

        val body = ctx.getString(R.string.notif_enforcement_down_body)
        val notification = builder
            .setContentTitle(ctx.getString(R.string.notif_enforcement_down_title))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentIntent(open)
            .setAutoCancel(true)
            // The check repeats, so the same id is re-posted. Without this it would buzz
            // every hour for a state the user already knows about and may be ignoring on
            // purpose; the notification stays on screen either way.
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .build()

        // Denied POST_NOTIFICATIONS on 13+ throws nothing but delivers nothing either. The
        // dashboard's own banner is the fallback, and F10's banner asks for the permission.
        runCatching { nm.notify(WARNING_ID, notification) }
    }

    fun clear(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.cancel(WARNING_ID) }
    }

    // ------------------------------------------------------- the always-on prompt

    /**
     * Whether to offer Android's always-on VPN.
     *
     * Only on API 29+, because that is where [android.net.VpnService.isAlwaysOn] exists.
     * Below it the state cannot be read, and a prompt we can never retract is worse than no
     * prompt - it would sit permanently on the screen of users who already turned it on.
     */
    fun alwaysOnPromptDue(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            System.currentTimeMillis() >= prefs(ctx).getLong(KEY_ALWAYS_ON_SNOOZED_UNTIL, 0L)

    /**
     * Called when the user has been sent to the VPN settings screen.
     *
     * Whether they switched it on is not observable from here - but if they did,
     * `isAlwaysOn()` reports it at the next engine start and the prompt stops regardless.
     * The snooze exists for the other case: someone who looked and declined gets a week
     * before being asked again, instead of the same banner every launch.
     */
    fun snoozeAlwaysOnPrompt(ctx: Context) {
        prefs(ctx).edit()
            .putLong(KEY_ALWAYS_ON_SNOOZED_UNTIL, System.currentTimeMillis() + ALWAYS_ON_SNOOZE_MS)
            .apply()
    }
}

/** Wakes the process for [EnforcementWatch.check]. Explicit PendingIntent, so no filter. */
class EnforcementWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != EnforcementWatch.ACTION_CHECK) return
        EnforcementWatch.check(context)
    }
}
