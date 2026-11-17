package com.anubisproductions.datagate

import android.content.Context

/**
 * The studio's other apps, for the cross-promotion card in Settings.
 *
 * Someone who already keeps one of our apps on their phone is the warmest audience we
 * have, and until now none of them pointed at each other.
 *
 * Adding the next app is one line in ALL and one PNG.
 */
data class OtherApp(val pkg: String, val name: String, val icon: Int)

object OtherApps {

    /**
     * Hashi's copy of this list is written to be pasted between projects unchanged, which
     * works in GDScript because a missing icon path is a runtime null. It does not work
     * here: `R.drawable.ic_app_datagate` would not compile without shipping Data Saver's
     * own tile icon into Data Saver, purely to be filtered back out. So this copy holds
     * the other apps only, and forHost() stays as the guard for when a third app makes
     * the list worth sharing again.
     */
    private val ALL = listOf(
        OtherApp("com.anubisproductions.hashi", "Hashi", R.drawable.ic_app_hashi),
    )

    /**
     * Filters on the host package only, never on what is already installed. Knowing
     * whether Hashi is present would mean naming it in <queries>, and a tile that opens
     * an "Open" button rather than an "Install" one is a fine place to land anyway.
     */
    fun forHost(context: Context): List<OtherApp> = ALL.filter { it.pkg != context.packageName }

    /**
     * Play reads the whole `referrer` value as a single parameter, so the ampersands
     * inside it must stay percent-encoded - an unescaped one truncates the attribution
     * silently and the install arrives with no source at all.
     *
     * `utm_source` names the app doing the promoting. Hashi's row says `hashi-app`, and
     * that one word is what lets Play Console say which app sent which install. Cross
     * promotion nobody can measure is cross promotion nobody can judge.
     */
    fun storeUrl(pkg: String): String =
        "https://play.google.com/store/apps/details?id=" + pkg +
            "&referrer=utm_source%3Ddatagate-app" +
            "%26utm_medium%3Dcross-promo" +
            "%26utm_campaign%3Dother-apps"
}
