package com.anubisproductions.datagate

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * The last figures we drew, kept so the next launch has something to show immediately.
 *
 * v0.11 moved every `NetworkStatsManager` query off the main thread, which stopped the
 * ANRs but did not make the query fast. It is a Binder call into the system stats service
 * and its latency tracks the device, not the query: on the hardware our users actually
 * have - every ANR-affected device in vitals was a budget phone, four of seven a Tecno -
 * the dashboard sits at "0 B" with an empty list for a second or more before the first
 * real number lands. That reads as broken, and it reads as broken on exactly the phones
 * we cannot afford to lose.
 *
 * So the figures are written after each successful load and replayed on the next one.
 * Nothing here is authoritative: it is a placeholder with a short life, overwritten by the
 * live query the moment that returns.
 *
 * **Scoped to one billing cycle.** [load] returns nothing unless the stored cycleStart
 * matches the one being asked for. A cycle rollover resets every figure on this screen to
 * zero, and replaying last month's totals into this month's header would be worse than
 * showing nothing - it would be a wrong number the user has no reason to doubt.
 *
 * Icons and labels are deliberately not stored. They are Drawables and localised strings
 * owned by PackageManager, which keeps them better than we could; [rehydrate] asks for
 * them again. That is the cheap half of a load - the half that is not a Binder query into
 * a service walking months of history.
 */
object UsageCache {

    private const val TAG = "DataGate"
    private const val PREFS = "datagate_usage_cache"
    private const val KEY_SNAPSHOT = "snapshot"

    /** Bumped when the row shape changes. An unrecognised version is discarded, not migrated. */
    private const val VERSION = 1

    /**
     * Rows kept, highest usage first. Anything past this is folded into the unattributed
     * totals rather than dropped, so the cached header still adds up to what the live one
     * will say. A report has tens of apps, not hundreds, so this is a ceiling against a
     * pathological device rather than a limit anyone meets.
     */
    private const val MAX_ROWS = 150

    data class Row(
        val pkg: String,
        val mobileFg: Long,
        val mobileBg: Long,
        val wifiFg: Long,
        val wifiBg: Long,
        /** Estimated bytes this app's restriction has saved, 0 if it is not restricted. */
        val saved: Long,
    )

    data class Snapshot(
        val rows: List<Row>,
        val otherMobile: Long,
        val otherWifi: Long,
        val cycleStart: Long,
        val cycleEnd: Long,
    ) {
        /** The saved-bytes map in the shape MainActivity holds it. */
        fun savedPer(): Map<String, Long> =
            rows.filter { it.saved > 0L }.associate { it.pkg to it.saved }

        /**
         * The stored totals and nothing else - no labels, no icons, so no PackageManager.
         *
         * **Header only.** The rows in it carry a package name where a label belongs and no
         * icon at all; drawing the list from this would show exactly that. [rehydrate] is
         * the one that produces a listable report.
         *
         * This exists because measurement moved the blame. On the A26 a full replay took
         * ~700 ms and the live query ~850 ms, so the cache was buying 130 ms and not the
         * second it was supposed to - the cost of a load turned out to be PackageManager
         * resolving sixty-odd icons, not the NetworkStats query. The totals need none of
         * that work, so they can be on screen while it happens.
         */
        fun headerReport(): UsageReport = UsageReport(
            apps = rows.map {
                AppUsage(
                    packageName = it.pkg,
                    label = it.pkg,
                    icon = null,
                    mobileFg = it.mobileFg,
                    mobileBg = it.mobileBg,
                    wifiFg = it.wifiFg,
                    wifiBg = it.wifiBg,
                    isProtected = false,
                )
            },
            otherMobile = otherMobile,
            otherWifi = otherWifi,
            cycleStart = cycleStart,
            cycleEnd = cycleEnd,
        )
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Record a completed load. Worker thread only - this serialises and writes a file.
     *
     * apply() rather than commit(): nothing waits on this, and a lost write costs one
     * launch of placeholder.
     */
    fun save(ctx: Context, r: UsageReport, savedPer: Map<String, Long>) {
        try {
            val kept = r.apps.take(MAX_ROWS)
            var otherMobile = r.otherMobile
            var otherWifi = r.otherWifi
            for (a in r.apps.drop(MAX_ROWS)) {
                otherMobile += a.mobile
                otherWifi += a.wifi
            }

            val rows = JSONArray()
            for (a in kept) {
                rows.put(
                    JSONObject()
                        .put("pkg", a.packageName)
                        .put("mobileFg", a.mobileFg)
                        .put("mobileBg", a.mobileBg)
                        .put("wifiFg", a.wifiFg)
                        .put("wifiBg", a.wifiBg)
                        .put("saved", savedPer[a.packageName] ?: 0L)
                )
            }

            val doc = JSONObject()
                .put("version", VERSION)
                .put("cycleStart", r.cycleStart)
                .put("cycleEnd", r.cycleEnd)
                .put("otherMobile", otherMobile)
                .put("otherWifi", otherWifi)
                .put("rows", rows)

            prefs(ctx).edit().putString(KEY_SNAPSHOT, doc.toString()).apply()
        } catch (e: Exception) {
            // A cache that cannot be written is not a reason to fail a load the user is
            // waiting on. The next launch simply has nothing to replay.
            Log.w(TAG, "usage cache write failed: ${e.message}")
        }
    }

    /** The stored figures, or null if there are none for [cycleStart]. Worker thread only. */
    fun load(ctx: Context, cycleStart: Long): Snapshot? {
        val raw = prefs(ctx).getString(KEY_SNAPSHOT, null) ?: return null
        return try {
            val doc = JSONObject(raw)
            if (doc.optInt("version") != VERSION) return null
            if (doc.optLong("cycleStart") != cycleStart) return null

            val arr = doc.optJSONArray("rows") ?: JSONArray()
            val rows = ArrayList<Row>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pkg = o.optString("pkg")
                if (pkg.isEmpty()) continue
                rows += Row(
                    pkg = pkg,
                    mobileFg = o.optLong("mobileFg"),
                    mobileBg = o.optLong("mobileBg"),
                    wifiFg = o.optLong("wifiFg"),
                    wifiBg = o.optLong("wifiBg"),
                    saved = o.optLong("saved"),
                )
            }

            Snapshot(
                rows = rows,
                otherMobile = doc.optLong("otherMobile"),
                otherWifi = doc.optLong("otherWifi"),
                cycleStart = cycleStart,
                cycleEnd = doc.optLong("cycleEnd"),
            )
        } catch (e: Exception) {
            // Corrupt or half-written. Drop it rather than carrying it into every future launch.
            Log.w(TAG, "usage cache unreadable, discarding: ${e.message}")
            prefs(ctx).edit().remove(KEY_SNAPSHOT).apply()
            null
        }
    }

    /**
     * Turn stored numbers back into a report the dashboard can draw. Worker thread only:
     * PackageManager and [Protected] are both Binder calls, just much cheaper ones than
     * the query this exists to stand in for.
     *
     * An app uninstalled since the snapshot was written has its bytes folded into the
     * unattributed totals, the same place a live load puts traffic it cannot name. The
     * header stays correct; only the row disappears, which is the truth.
     */
    fun rehydrate(ctx: Context, snap: Snapshot): UsageReport {
        val pm = ctx.packageManager
        val guarded = Protected.setFor(ctx)

        val apps = ArrayList<AppUsage>(snap.rows.size)
        var otherMobile = snap.otherMobile
        var otherWifi = snap.otherWifi

        for (row in snap.rows) {
            val info = try {
                pm.getApplicationInfo(row.pkg, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                otherMobile += row.mobileFg + row.mobileBg
                otherWifi += row.wifiFg + row.wifiBg
                continue
            }
            apps += AppUsage(
                packageName = row.pkg,
                label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(row.pkg),
                icon = runCatching { pm.getApplicationIcon(info) }.getOrNull(),
                mobileFg = row.mobileFg,
                mobileBg = row.mobileBg,
                wifiFg = row.wifiFg,
                wifiBg = row.wifiBg,
                isProtected = row.pkg in guarded,
            )
        }

        return UsageReport(
            apps = apps.sortedByDescending { it.total },
            otherMobile = otherMobile,
            otherWifi = otherWifi,
            cycleStart = snap.cycleStart,
            cycleEnd = snap.cycleEnd,
        )
    }
}
