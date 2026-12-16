package com.northmendo.Appzuku

object S6KillList {

    /**
     * System packages that must NEVER be killed.
     * Killing these causes system instability or call failures.
     * This list is unavoidably hardcoded — these are OS-level processes.
     */
    val NEVER_KILL = setOf(
        "android",
        "com.android.phone",
        "com.android.systemui",
        "android.process.acore",
        "android.process.media",
        "com.android.launcher",
        "com.android.launcher3",
        "com.samsung.android.sm",
        "com.samsung.android.knox.containeragent",
        "com.sec.android.daemonapp",
        "com.samsung.android.inputmethod",
        "com.samsung.android.app.omcagent",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.vending",
        "com.android.bluetooth",
        "com.android.nfc",
        "com.android.wifi"
    )

    /**
     * Known music apps — protected when audio is playing.
     * Unfortunately Android 7 (API 24) has no API to tell us WHICH app
     * holds audio focus, so we protect all known music apps when any
     * audio is active. This list only needs updating if you install a
     * new music app that isn't auto-detected.
     */
    val MUSIC_APPS = setOf(
        "com.spotify.music",
        "com.google.android.music",
        "com.google.android.apps.youtube.music",
        "com.amazon.music",
        "com.apple.android.music",
        "com.tidal.music",
        "com.deezer.android",
        "com.soundcloud.android",
        "com.pandora.android",
        "com.iheart.android",
        "com.sec.android.app.music",
        "com.samsung.android.music",
        "com.musicplayer.musicapps",
        "com.dd3boh.outertune",
        "com.maxmpz.audioplayer",
        "code.name.monkey.retromusic",
        "com.music.player.lite",
        "com.jtmusicplayer.musicplayer",
        "com.metrolist.music",
        "com.metrolist.music.debug"
    )

    fun isProtected(packageName: String): Boolean = packageName in NEVER_KILL
    fun isMusicApp(packageName: String): Boolean = packageName in MUSIC_APPS
}