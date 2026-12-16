package com.northmendo.Appzuku;

/**
 * Centralized preference keys to ensure consistency across the app.
 */
public final class PreferenceKeys {
    private PreferenceKeys() {
        // Prevent instantiation
    }

    public static final String PREFERENCES_NAME = "AppPreferences";

    // App Lists
    public static final String KEY_HIDDEN_APPS = "hidden_apps";
    public static final String KEY_WHITELISTED_APPS = "whitelisted_apps";
    public static final String KEY_BLACKLISTED_APPS = "blacklisted_apps";
    public static final String KEY_AUTOSTART_DISABLED_APPS = "autostart_disabled_apps";
    public static final String KEY_HEAVY_APPS = "heavy_apps";

    // Aggressive Mode
    public static final String KEY_AGGRESSIVE_MODE_ENABLED = "aggressiveModeEnabled";

    // Kill Mode
    public static final String KEY_KILL_MODE = "kill_mode"; // 0 = Whitelist (default), 1 = Blacklist

    // Service & Automation
    public static final String KEY_AUTO_KILL_ENABLED = "autoKillEnabled";
    public static final String KEY_PERIODIC_KILL_ENABLED = "periodicKillEnabled";
    public static final String KEY_KILL_INTERVAL = "killInterval";
    public static final String KEY_KILL_ON_SCREEN_OFF = "killOnScreenOff";
    public static final String KEY_LAST_FOREGROUND_APP = "last_foreground_app";
    public static final String KEY_PREVIOUS_FOREGROUND_APP = "previous_foreground_app";
    public static final String KEY_AUDIO_PROTECTED_APPS = "audio_protected_apps";

    // RAM Threshold
    public static final String KEY_RAM_THRESHOLD = "ramThreshold";
    public static final String KEY_RAM_THRESHOLD_ENABLED = "ramThresholdEnabled";

    // Display Settings
    public static final String KEY_SHOW_SYSTEM_APPS = "showSystemApps";
    public static final String KEY_SHOW_PERSISTENT_APPS = "showPersistentApps";
    public static final String KEY_THEME = "appTheme";
    public static final String KEY_SORT_MODE = "sort_mode";
    public static final String KEY_REPLACEMENT_NOTICE_SHOWN_VERSION = "replacement_notice_shown_version";
}
