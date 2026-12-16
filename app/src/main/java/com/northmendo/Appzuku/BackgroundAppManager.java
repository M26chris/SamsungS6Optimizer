package com.northmendo.Appzuku;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.util.Log;
import android.widget.Toast;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import androidx.core.app.NotificationCompat;
import android.os.Build;
import java.io.IOException;

import java.io.BufferedReader;
import java.io.StringReader;
import com.northmendo.Appzuku.AppWatcher;
import com.northmendo.Appzuku.AudioDetector;
import com.northmendo.Appzuku.S6KillList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Collections;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.Comparator;

import static com.northmendo.Appzuku.PreferenceKeys.*;
import static com.northmendo.Appzuku.AppConstants.*;

public class BackgroundAppManager {
    private static final String TAG = "BackgroundAppManager";
    private static final String BACKGROUND_RESTRICTION_OP = "RUN_ANY_IN_BACKGROUND";
    private static final Pattern PACKAGE_NAME_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+");
    private static final Pattern FOREGROUND_ACTIVITY_PATTERN = Pattern.compile(
            "(?:topResumedActivity|mResumedActivity|mFocusedActivity|ResumedActivity)[^\\r\\n]*?"
                    + "\\b([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/");
    private static final String FORCE_STOP_COMMAND_PREFIX = "am force-stop ";
    // BRE-compatible filter (no grep -E) so toolbox grep on Samsung Android 7 works.
    // Matches a letter-dot-letter sequence, i.e. real package-like names.
    private static final String PS_PACKAGE_COMMAND = "ps | grep '[a-z]\\.[a-z]'";
    private final Context context;
    private final Handler handler;
    private final ExecutorService executor;
    private final ShellManager shellManager;
    private final List<AppModel> currentAppsList = new ArrayList<>();
    private boolean showSystemApps = false;
    private boolean showPersistentApps = false;
    private SharedPreferences sharedpreferences;

    public BackgroundAppManager(Context context, Handler handler, ExecutorService executor, ShellManager shellManager) {
        this.context = context;
        this.handler = handler;
        this.executor = executor;
        this.shellManager = shellManager;
        this.sharedpreferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    // Samsung Android 7 ps: USER PID PPID VSZ RSS WCHAN PC S NAME
    // Column count varies (header, short kernel lines, extra fields).
    // Name is the last package-like token, not a fixed index.
    private String parsePackageName(String[] parts) {
        if (parts == null || parts.length == 0) return "";
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i].trim();
            if (candidate.isEmpty()) continue;
            int colon = candidate.indexOf(':');
            if (colon > 0) {
                candidate = candidate.substring(0, colon);
            }
            if (PACKAGE_NAME_PATTERN.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return "";
    }

    // RSS is the 4th numeric field (PID, PPID, VSZ, RSS) on Samsung ps.
    // Fall back to scanning if the 5th column is not numeric.
    private long parseRamKb(String[] parts) {
        if (parts == null || parts.length == 0) return 0;
        if (parts.length > 4) {
            try {
                return Long.parseLong(parts[4].trim());
            } catch (NumberFormatException ignored) {
            }
        }
        int numericCount = 0;
        for (String part : parts) {
            try {
                long value = Long.parseLong(part.trim());
                numericCount++;
                if (numericCount == 4) return value;
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    /**
     * Single protection set used by every kill path.
     * extraProtected is merged in (AppWatcher current/prev, caller extras).
     */
    private Set<String> buildFullProtectionSet(Set<String> extraProtected) {
        Set<String> protectedSet = new HashSet<>();
        if (extraProtected != null) {
            protectedSet.addAll(extraProtected);
        }
        protectedSet.addAll(AppWatcher.Companion.getProtectedByUsage());
        String directForeground = getForegroundApp();
        if (!directForeground.isEmpty()) {
            protectedSet.add(directForeground);
        }
        protectedSet.addAll(S6KillList.INSTANCE.getNEVER_KILL());
        protectedSet.add(context.getPackageName());
        protectedSet.addAll(getWhitelistedApps());
        if (AudioDetector.INSTANCE.isAudioPlaying(context)) {
            protectedSet.addAll(S6KillList.INSTANCE.getMUSIC_APPS());
            Log.d(TAG, "Audio active — protecting music apps");
        }
        Log.d(TAG, "Protection set (" + protectedSet.size() + "): " + protectedSet);
        return protectedSet;
    }

    private Set<String> collectRunningPackages(String psOutput) {
        Set<String> runningPackages = new HashSet<>();
        if (psOutput == null) return runningPackages;
        PackageManager pm = context.getPackageManager();
        try (BufferedReader reader = new BufferedReader(new StringReader(psOutput))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                String packageName = parsePackageName(parts);
                if (packageName.isEmpty()) continue;
                try {
                    pm.getApplicationInfo(packageName, 0);
                    runningPackages.add(packageName);
                } catch (PackageManager.NameNotFoundException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        Log.d(TAG, "ps parse found " + runningPackages.size() + " packages");
        return runningPackages;
    }

    /**
     * Gets the current foreground app directly from ActivityManager.
     * Works even for games that don't fire accessibility events.
     */
    private String getForegroundApp() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                context.getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.RunningAppProcessInfo> processes =
                am.getRunningAppProcesses();
            if (processes != null) {
                for (android.app.ActivityManager.RunningAppProcessInfo p : processes) {
                    if (p.importance ==
                        android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                        return p.processName;
                    }
                }
            }
        } catch (Exception e) {
            android.util.Log.w("BackgroundAppManager", "Could not get foreground app: " + e.getMessage());
        }
        return "";
    }

    public boolean supportsBackgroundRestriction() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
    }

    public boolean canApplyBackgroundRestrictionNow() {
        return supportsBackgroundRestriction() && shellManager.hasAnyShellPermission();
    }

    public void loadBackgroundRestrictionApps(Consumer<List<AppModel>> callback) {
        executor.execute(() -> {
            PackageManager pm = context.getPackageManager();
            List<ApplicationInfo> packages = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            Set<String> desiredPackages = getBackgroundRestrictedApps();
            BackgroundRestrictionState state = getBackgroundRestrictionState();
            List<AppModel> result = new ArrayList<>();
            for (ApplicationInfo appInfo : packages) {
                String packageName = appInfo.packageName;
                if (packageName.equals(context.getPackageName())) continue;
                AppModel model = new AppModel(
                        pm.getApplicationLabel(appInfo).toString(),
                        packageName, "-", 0,
                        pm.getApplicationIcon(appInfo),
                        (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0,
                        (appInfo.flags & ApplicationInfo.FLAG_PERSISTENT) != 0,
                        ProtectedApps.isProtected(context, packageName));
                applyBackgroundRestrictionState(model, desiredPackages, state);
                result.add(model);
            }
            Collections.sort(result, (a, b) -> a.getAppName().compareToIgnoreCase(b.getAppName()));
            handler.post(() -> callback.accept(result));
        });
    }

    public void performAutoKill(Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            if (onComplete != null) onComplete.run();
            return;
        }
        executor.execute(() -> {
            Set<String> hiddenApps = getHiddenApps();
            Set<String> blacklistedApps = getBlacklistedApps();
            int killMode = getKillMode();
            Set<String> protectionSet = buildFullProtectionSet(null);

            String dumpOutput = shellManager.runShellCommandAndGetFullOutput("dumpsys activity activities");
            if (dumpOutput == null) {
                if (onComplete != null) handler.post(onComplete);
                return;
            }

            // PR safety rules: skip if the foreground app can't be identified, or music is playing
            Set<String> privilegedApps = getForegroundProtectedApps(dumpOutput);
            if (privilegedApps == null) {
                Log.w(TAG, "Skipping automated cleanup because the foreground app could not be identified");
                postAutoKillComplete(onComplete);
                return;
            }

            if (isMusicPlaying(privilegedApps)) {
                Log.i(TAG, "Skipping automated cleanup while music playback is active");
                postAutoKillComplete(onComplete);
                return;
            }

            privilegedApps.addAll(getAudioProtectedApps());
            privilegedApps.addAll(protectionSet);   // S6 protection set (AppWatcher, never-kill list, whitelist)

            // S6: Android 7 toolbox ps (no -A / -o support)
            String psOutput = shellManager.runShellCommandAndGetFullOutput(PS_PACKAGE_COMMAND);
            if (psOutput == null) {
                if (onComplete != null) handler.post(onComplete);
                return;
            }

            PackageManager pm = context.getPackageManager();
            Set<String> runningPackages = collectRunningPackages(psOutput);

            List<String> toKill = runningPackages.stream()
                    .filter(pkg -> {
                        try {
                            ApplicationInfo appInfo = pm.getApplicationInfo(pkg, 0);
                            // Privileged apps are never included in automated kills.
                            if (hiddenApps.contains(pkg)
                                    || privilegedApps.contains(pkg)
                                    || ProtectedApps.isProtected(context, pkg)
                                    || isGameApp(appInfo)
                                    || isGameCompanionApp(appInfo)
                                    || dumpOutput.contains(pkg)) {
                                return false;
                            }

                            if (killMode == 1) return blacklistedApps.contains(pkg);
                            return (appInfo.flags & ApplicationInfo.FLAG_PERSISTENT) == 0;
                        } catch (PackageManager.NameNotFoundException e) {
                            return false;
                        }
                    })
                    .collect(Collectors.toList());

            if (!toKill.isEmpty()) {
                Log.d(TAG, "Killing " + toKill.size() + " apps: " + toKill);
                Map<String, Long> recoveredKbByPackage = new HashMap<>();
                for (AppModel app : currentAppsList) {
                    recoveredKbByPackage.put(app.getPackageName(), app.getAppRamBytes());
                }
                recordSuccessfulKills(toKill, recoveredKbByPackage);
                String killCommand = toKill.stream()
                        .map(pkg -> "am force-stop " + pkg)
                        .collect(Collectors.joining("; "));
                shellManager.runShellCommandAndGetFullOutput(killCommand + "; am kill-all");
                sendKillNotification(toKill.size());
                updateWidget();
                try { Thread.sleep(RELAUNCH_CHECK_DELAY_MS); } catch (InterruptedException ignored) {}
                checkRelaunches(toKill, com.northmendo.Appzuku.db.AppDatabase.getInstance(context));
            }
            if (onComplete != null) handler.post(onComplete);
        });
    }

    /**
     * Smart kill with dynamic protection set from AppWatcher.
     * Uses shell ps output (works on Android 7 Samsung via Shizuku)
     * instead of ActivityManager which is restricted on this device.
     */
    public void performAutoKillWithProtection(Set<String> fullyProtected, Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            if (onComplete != null) onComplete.run();
            return;
        }

        if (executor.isShutdown() || executor.isTerminated()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }

        executor.execute(() -> {
            Set<String> protectionSet = buildFullProtectionSet(fullyProtected);

            // Get all running processes via Shizuku shell — works on Android 7
            String psOutput = shellManager.runShellCommandAndGetFullOutput(PS_PACKAGE_COMMAND);
            if (psOutput == null) {
                if (onComplete != null) handler.post(onComplete);
                return;
            }

            // Get foreground activity dump to avoid killing visible apps
            String dumpOutput = shellManager.runShellCommandAndGetFullOutput("dumpsys activity activities");
            if (dumpOutput == null) dumpOutput = "";

            PackageManager pm = context.getPackageManager();
            Set<String> runningPackages = collectRunningPackages(psOutput);

            // Filter — remove anything that must be protected
            final String finalDumpOutput = dumpOutput;
            List<String> toKill = runningPackages.stream()
                    .filter(pkg -> {
                        if (protectionSet.contains(pkg)) return false;
                        if (finalDumpOutput.contains(pkg)) return false;
                        if (ProtectedApps.isProtected(context, pkg)) return false;
                        try {
                            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
                            if ((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return false;
                            if ((info.flags & ApplicationInfo.FLAG_PERSISTENT) != 0) return false;
                        } catch (PackageManager.NameNotFoundException ignored) {
                            return false;
                        }
                        return true;
                    })
                    .collect(Collectors.toList());

            if (toKill.isEmpty()) {
                Log.d(TAG, "No apps to kill after protection filter");
                if (onComplete != null) handler.post(onComplete);
                return;
            }

            Log.d(TAG, "Killing " + toKill.size() + " apps: " + toKill);
            handler.post(() -> killPackages(toKill, onComplete));
        });
    }

    /**
     * Aggressive kill designed for maximizing RAM before launching a game or heavy app.
     * Ignores user whitelist and persistent flags. Kills EVERYTHING except the bare essentials.
     */
    public void performAggressiveKill(Set<String> fullyProtected, Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            if (onComplete != null) onComplete.run();
            return;
        }

        if (executor.isShutdown() || executor.isTerminated()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }

        executor.execute(() -> {
            // Build the absolute bare-minimum protection set
            Set<String> protectionSet = new HashSet<>();
            if (fullyProtected != null) protectionSet.addAll(fullyProtected);
            protectionSet.addAll(AppWatcher.Companion.getProtectedByUsage());
            protectionSet.addAll(S6KillList.INSTANCE.getNEVER_KILL());
            protectionSet.add(context.getPackageName());

            // Protect music ONLY if it's currently playing audio
            if (AudioDetector.INSTANCE.isAudioPlaying(context)) {
                protectionSet.addAll(S6KillList.INSTANCE.getMUSIC_APPS());
                Log.d(TAG, "Aggressive Mode: Audio active — protecting music apps");
            }
            
            Log.d(TAG, "Aggressive Kill Protection Set: " + protectionSet);

            String psOutput = shellManager.runShellCommandAndGetFullOutput(PS_PACKAGE_COMMAND);
            if (psOutput == null) {
                if (onComplete != null) handler.post(onComplete);
                return;
            }

            String dumpOutput = shellManager.runShellCommandAndGetFullOutput("dumpsys activity activities");
            if (dumpOutput == null) dumpOutput = "";

            PackageManager pm = context.getPackageManager();
            Set<String> runningPackages = collectRunningPackages(psOutput);

            final String finalDumpOutput = dumpOutput;
            List<String> toKill = runningPackages.stream()
                    .filter(pkg -> {
                        if (protectionSet.contains(pkg)) return false;
                        if (finalDumpOutput.contains(pkg)) return false;
                        
                        // NOTE: WE SKIP whitelist and persistent checks intentionally here
                        // to kill as much as possible.

                        // We only spare explicit OS/System apps.
                        try {
                            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
                            if ((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return false;
                        } catch (PackageManager.NameNotFoundException ignored) {
                            return false;
                        }
                        
                        return true;
                    })
                    .collect(Collectors.toList());

            if (toKill.isEmpty()) {
                Log.d(TAG, "No apps to kill in aggressive mode");
                if (onComplete != null) handler.post(onComplete);
                return;
            }

            Log.d(TAG, "Aggressively killing " + toKill.size() + " apps: " + toKill);
            handler.post(() -> killPackages(toKill, onComplete));
        });
    }


    private boolean isMusicPlaying(Set<String> foregroundApps) {
        AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null || !audioManager.isMusicActive()) {
            return false;
        }

        if (!foregroundApps.isEmpty()) {
            Set<String> protectedAudioApps = getAudioProtectedApps();
            protectedAudioApps.addAll(foregroundApps);
            protectedAudioApps.remove(context.getPackageName());
            sharedpreferences.edit().putStringSet(KEY_AUDIO_PROTECTED_APPS, protectedAudioApps).apply();
        }
        return true;
    }

    private void postAutoKillComplete(Runnable onComplete) {
        if (onComplete != null) {
            handler.post(onComplete);
        }
    }

    private Set<String> getForegroundProtectedApps(String activityDump) {
        String foregroundPackage = getForegroundPackage(activityDump);
        if (foregroundPackage == null) {
            return null;
        }

        String lastForegroundPackage = sharedpreferences.getString(KEY_LAST_FOREGROUND_APP, null);
        String previousForegroundPackage = sharedpreferences.getString(KEY_PREVIOUS_FOREGROUND_APP, null);
        if (isUserApp(foregroundPackage) && !foregroundPackage.equals(lastForegroundPackage)) {
            previousForegroundPackage = lastForegroundPackage;
            SharedPreferences.Editor editor = sharedpreferences.edit()
                    .putString(KEY_LAST_FOREGROUND_APP, foregroundPackage);
            if (previousForegroundPackage != null) {
                editor.putString(KEY_PREVIOUS_FOREGROUND_APP, previousForegroundPackage);
            }
            editor.apply();
            lastForegroundPackage = foregroundPackage;
        }

        Set<String> protectedPackages = new HashSet<>();
        protectedPackages.add(foregroundPackage);
        if (lastForegroundPackage != null) {
            protectedPackages.add(lastForegroundPackage);
        }
        if (previousForegroundPackage != null) {
            protectedPackages.add(previousForegroundPackage);
        }
        return protectedPackages;
    }

    private String getForegroundPackage(String activityDump) {
        Matcher matcher = FOREGROUND_ACTIVITY_PATTERN.matcher(activityDump);
        return matcher.find() ? matcher.group(1) : null;
    }

    private Set<String> getAudioProtectedApps() {
        return new HashSet<>(sharedpreferences.getStringSet(KEY_AUDIO_PROTECTED_APPS, new HashSet<>()));
    }

    private void removeAudioProtection(Set<String> packageNames) {
        Set<String> protectedApps = getAudioProtectedApps();
        protectedApps.removeAll(packageNames);
        sharedpreferences.edit().putStringSet(KEY_AUDIO_PROTECTED_APPS, protectedApps).apply();
    }

    public static void clearAudioProtection(Context context, Set<String> packageNames) {
        SharedPreferences preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
        Set<String> protectedApps = new HashSet<>(
                preferences.getStringSet(KEY_AUDIO_PROTECTED_APPS, new HashSet<>()));
        protectedApps.removeAll(packageNames);
        preferences.edit().putStringSet(KEY_AUDIO_PROTECTED_APPS, protectedApps).apply();
    }

    private boolean isUserApp(String packageName) {
        try {
            ApplicationInfo appInfo = context.getPackageManager().getApplicationInfo(packageName, 0);
            return (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0
                    && !packageName.equals(context.getPackageName());
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean isGameApp(ApplicationInfo appInfo) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && appInfo.category == ApplicationInfo.CATEGORY_GAME;
    }

    private boolean isGameCompanionApp(ApplicationInfo appInfo) {
        String packageName = appInfo.packageName.toLowerCase(Locale.ROOT);
        if (packageName.equals("com.samsung.android.game.gos")
                || packageName.equals("com.samsung.android.game.gamehome")
                || packageName.equals("com.samsung.android.game.gametools")
                || packageName.equals("com.oplus.games")) {
            return true;
        }

        String label = context.getPackageManager().getApplicationLabel(appInfo)
                .toString().toLowerCase(Locale.ROOT);
        return label.contains("game")
                && (label.contains("booster") || label.contains("tool")
                        || label.contains("launcher") || label.contains("game space"));
    }

    private void checkRelaunches(List<String> recentlyKilled, com.northmendo.Appzuku.db.AppDatabase db) {
        String psOutput = shellManager.runShellCommandAndGetFullOutput(PS_PACKAGE_COMMAND);
        if (psOutput == null) return;
        long now = System.currentTimeMillis();
        try (BufferedReader reader = new BufferedReader(new StringReader(psOutput))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                String pkg = parsePackageName(parts);
                if (!pkg.isEmpty() && recentlyKilled.contains(pkg)) {
                    db.appStatsDao().incrementRelaunch(pkg, now);
                }
            }
        } catch (IOException ignored) {}
    }

    private void sendKillNotification(int count) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID_ACTIONS, "PhantomKill Actions",
                    NotificationManager.IMPORTANCE_LOW);
            context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID_ACTIONS)
                .setSmallIcon(R.drawable.ic_shappky)
                .setContentTitle("PhantomKill — Auto-Kill Executed")
                .setContentText("Stopped " + count + " background apps")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true);
        context.getSystemService(NotificationManager.class).notify(2, builder.build());
    }

    private String formatMemorySize(long kb) {
        if (kb < 1024) return kb + " KB";
        else if (kb < 1024 * 1024) return String.format(java.util.Locale.US, "%.2f MB", kb / 1024f);
        else return String.format(java.util.Locale.US, "%.2f GB", kb / (1024f * 1024f));
    }

    public void loadBackgroundApps(Consumer<List<AppModel>> callback) {
        executor.execute(() -> {
            List<AppModel> result = new ArrayList<>();
            PackageManager packageManager = context.getPackageManager();
            Set<String> runningPackagesFromPs = new HashSet<>();
            Set<String> hiddenApps = getHiddenApps();
            Set<String> whitelistedApps = getWhitelistedApps();
            Set<String> desiredBackgroundRestrictedApps = getBackgroundRestrictedApps();
            BackgroundRestrictionState backgroundRestrictionState = getBackgroundRestrictionState();

            if (shellManager.hasAnyShellPermission()) {
                try {
                    String fullOutput = shellManager.runShellCommandAndGetFullOutput(PS_PACKAGE_COMMAND);
                    if (fullOutput != null) {
                        try (BufferedReader reader = new BufferedReader(new StringReader(fullOutput))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                String[] parts = line.trim().split("\\s+");
                                String packageName = parsePackageName(parts);
                                long ramKb = parseRamKb(parts);
                                if (!packageName.isEmpty() && packageName.contains(".")
                                        && !packageName.startsWith("ERROR:")) {
                                    try {
                                        packageManager.getApplicationInfo(packageName, 0);
                                        runningPackagesFromPs.add(packageName + ":" + ramKb);
                                    } catch (PackageManager.NameNotFoundException ignored) {}
                                }
                            }
                        }
                        Log.d(TAG, "ps parse found " + runningPackagesFromPs.size() + " packages");
                    } else {
                        handler.post(() -> Toast.makeText(context, "Failed to get running apps output", Toast.LENGTH_SHORT).show());
                    }
                } catch (Exception e) {
                    handler.post(() -> Toast.makeText(context, "Error getting running apps: " + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }

            for (String packageEntry : runningPackagesFromPs) {
                String[] parts = packageEntry.split(":");
                String packageName = parts[0];
                long ramUsage = 0;
                try {
                    ramUsage = parts.length > 1 ? Long.parseLong(parts[1]) : 0;
                } catch (NumberFormatException e) {
                    Log.w(TAG, "Failed to parse RAM value for " + packageName, e);
                }
                try {
                    if (hiddenApps.contains(packageName)) continue;
                    boolean isProtected = ProtectedApps.isProtected(context, packageName);
                    ApplicationInfo appInfo = packageManager.getApplicationInfo(packageName, 0);
                    boolean isPersistentApp = (appInfo.flags & ApplicationInfo.FLAG_PERSISTENT) != 0;
                    boolean isSystemApp = (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    if (!showSystemApps && isSystemApp || !showPersistentApps && isPersistentApp) continue;
                    AppModel appModel = new AppModel(
                            packageManager.getApplicationLabel(appInfo).toString(),
                            packageName, formatMemorySize(ramUsage), ramUsage,
                            packageManager.getApplicationIcon(appInfo),
                            isSystemApp, isPersistentApp, isProtected);
                    appModel.setWhitelisted(whitelistedApps.contains(packageName));
                    applyBackgroundRestrictionState(appModel, desiredBackgroundRestrictedApps, backgroundRestrictionState);
                    result.add(appModel);
                } catch (PackageManager.NameNotFoundException ignored) {}
            }
            sortAppList(result, SORT_MODE_DEFAULT);
            handler.post(() -> {
                currentAppsList.clear();
                currentAppsList.addAll(result);
                if (callback != null) callback.accept(new ArrayList<>(result));
            });
        });
    }

    public void updateRunningState(List<AppModel> apps, Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        executor.execute(() -> {
            String psOutput = shellManager.runShellCommandAndGetFullOutput(PS_PACKAGE_COMMAND);
            Map<String, Long> runningMap = new HashMap<>();
            if (psOutput != null) {
                try (BufferedReader reader = new BufferedReader(new StringReader(psOutput))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] parts = line.trim().split("\\s+");
                        String packageName = parsePackageName(parts);
                        long ramKb = parseRamKb(parts);
                        if (!packageName.isEmpty()) runningMap.put(packageName, ramKb);
                    }
                } catch (Exception ignored) {}
            }
            for (AppModel app : apps) {
                if (runningMap.containsKey(app.getPackageName())) {
                    long ram = runningMap.get(app.getPackageName());
                    app.setAppRamBytes(ram);
                    app.setAppRam(formatMemorySize(ram));
                } else {
                    app.setAppRamBytes(0);
                    app.setAppRam("-");
                }
            }
            if (onComplete != null) handler.post(onComplete);
        });
    }

    public void sortAppList(List<AppModel> apps, int sortMode) {
        if (apps == null || apps.isEmpty()) return;
        switch (sortMode) {
            case SORT_MODE_RAM_DESC:
                Collections.sort(apps, (a1, a2) -> Long.compare(a2.getAppRamBytes(), a1.getAppRamBytes())); break;
            case SORT_MODE_RAM_ASC:
                Collections.sort(apps, (a1, a2) -> Long.compare(a1.getAppRamBytes(), a2.getAppRamBytes())); break;
            case SORT_MODE_NAME_ASC:
                Collections.sort(apps, (a1, a2) -> a1.getAppName().compareToIgnoreCase(a2.getAppName())); break;
            case SORT_MODE_NAME_DESC:
                Collections.sort(apps, (a1, a2) -> a2.getAppName().compareToIgnoreCase(a1.getAppName())); break;
            case SORT_MODE_DEFAULT:
            default:
                Collections.sort(apps, Comparator.comparing(AppModel::isSystemApp)
                        .thenComparing(AppModel::isPersistentApp)
                        .thenComparing(a -> a.getAppName().toLowerCase()));
                break;
        }
    }

    public void loadAllApps(Consumer<List<AppModel>> callback) {
        executor.execute(() -> {
            PackageManager pm = context.getPackageManager();
            List<ApplicationInfo> packages = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            List<AppModel> allApps = new ArrayList<>();
            for (ApplicationInfo appInfo : packages) {
                if (appInfo.packageName.equals(context.getPackageName())) continue;
                boolean isSystem = (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean isPersistent = (appInfo.flags & ApplicationInfo.FLAG_PERSISTENT) != 0;
                allApps.add(new AppModel(pm.getApplicationLabel(appInfo).toString(),
                        appInfo.packageName, "-", 0, pm.getApplicationIcon(appInfo),
                        isSystem, isPersistent, false));
            }
            Collections.sort(allApps, (a1, a2) -> a1.getAppName().compareToIgnoreCase(a2.getAppName()));
            handler.post(() -> callback.accept(allApps));
        });
    }

    public Set<String> getHiddenApps() {
        return new HashSet<>(sharedpreferences.getStringSet(KEY_HIDDEN_APPS, new HashSet<>()));
    }
    public void saveHiddenApps(Set<String> hiddenApps) {
        sharedpreferences.edit().putStringSet(KEY_HIDDEN_APPS, new HashSet<>(hiddenApps)).apply();
    }
    public Set<String> getWhitelistedApps() {
        return new HashSet<>(sharedpreferences.getStringSet(KEY_WHITELISTED_APPS, new HashSet<>()));
    }
    public void saveWhitelistedApps(Set<String> whitelistedApps) {
        sharedpreferences.edit().putStringSet(KEY_WHITELISTED_APPS, new HashSet<>(whitelistedApps)).apply();
    }
    public Set<String> getHeavyApps() {
        return new HashSet<>(sharedpreferences.getStringSet(KEY_HEAVY_APPS, new HashSet<>()));
    }
    public void saveHeavyApps(Set<String> heavyApps) {
        sharedpreferences.edit().putStringSet(KEY_HEAVY_APPS, new HashSet<>(heavyApps)).apply();
    }
    public Set<String> getBackgroundRestrictedApps() {
        return new HashSet<>(sharedpreferences.getStringSet(KEY_AUTOSTART_DISABLED_APPS, new HashSet<>()));
    }
    public void saveBackgroundRestrictedApps(Set<String> packageNames) {
        sharedpreferences.edit().putStringSet(KEY_AUTOSTART_DISABLED_APPS, new HashSet<>(packageNames)).apply();
    }
    public Set<String> getBlacklistedApps() {
        return new HashSet<>(sharedpreferences.getStringSet(KEY_BLACKLISTED_APPS, new HashSet<>()));
    }
    public void saveBlacklistedApps(Set<String> apps) {
        sharedpreferences.edit().putStringSet(KEY_BLACKLISTED_APPS, new HashSet<>(apps)).apply();
    }
    public int getKillMode() { return sharedpreferences.getInt(KEY_KILL_MODE, 0); }
    public void setKillMode(int mode) { sharedpreferences.edit().putInt(KEY_KILL_MODE, mode).apply(); }

    public void setBackgroundRestricted(String packageName, boolean restricted, Runnable onComplete) {
        Set<String> targetPackages = getBackgroundRestrictedApps();
        if (restricted) targetPackages.add(packageName);
        else targetPackages.remove(packageName);
        applyBackgroundRestriction(targetPackages, onComplete);
    }

    public void applyBackgroundRestriction(Set<String> targetPackages, Runnable onComplete) {
        Set<String> desiredPackages = sanitizeBackgroundRestrictionTargets(targetPackages);
        saveBackgroundRestrictedApps(desiredPackages);
        if (!supportsBackgroundRestriction()) {
            BackgroundRestrictionLog.log(context, null, "apply", "skipped", "Android 11+ required");
            Toast.makeText(context, "Background restriction requires Android 11+", Toast.LENGTH_SHORT).show();
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        if (!shellManager.hasAnyShellPermission()) {
            BackgroundRestrictionLog.log(context, null, "apply", "failed", "No Root or Shizuku permission available");
            shellManager.checkShellPermissions();
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        executor.execute(() -> {
            Set<String> currentPackages = getActualBackgroundRestrictedApps();
            Set<String> packagesToAllow = new HashSet<>(currentPackages);
            packagesToAllow.removeAll(desiredPackages);
            Set<String> packagesToRestrict = new HashSet<>(desiredPackages);
            packagesToRestrict.removeAll(currentPackages);
            boolean success = true;
            for (String packageName : packagesToAllow) {
                ShellManager.ShellResult r = shellManager.runShellCommandForResult(buildBackgroundRestrictionCommand(packageName, "allow"));
                if (!r.succeeded()) success = false;
                logRestrictionResult(packageName, "allow", r, null);
            }
            for (String packageName : packagesToRestrict) {
                ShellManager.ShellResult restrictResult = shellManager.runShellCommandForResult(buildBackgroundRestrictionCommand(packageName, "ignore"));
                if (!restrictResult.succeeded()) {
                    success = false;
                    logRestrictionResult(packageName, "restrict", restrictResult, null);
                    continue;
                }
                ShellManager.ShellResult forceStopResult = shellManager.runShellCommandForResult(FORCE_STOP_COMMAND_PREFIX + packageName);
                if (!forceStopResult.succeeded()) success = false;
                logRestrictionResult(packageName, "restrict", restrictResult, forceStopResult);
            }
            BackgroundRestrictionState actualState = getBackgroundRestrictionState();
            for (String packageName : packagesToAllow) logRestrictionVerification(packageName, "allow", actualState, false);
            for (String packageName : packagesToRestrict) logRestrictionVerification(packageName, "restrict", actualState, true);
            final boolean finalSuccess = success;
            handler.post(() -> {
                Toast.makeText(context,
                        finalSuccess ? "Background restriction settings applied" : "Some background restriction changes failed",
                        Toast.LENGTH_SHORT).show();
                if (onComplete != null) onComplete.run();
            });
        });
    }

    private String buildBackgroundRestrictionCommand(String packageName, String mode) {
        return "cmd appops set --user current " + packageName + " " + BACKGROUND_RESTRICTION_OP + " " + mode;
    }
    public void reapplySavedBackgroundRestrictions(Runnable onComplete) {
        applyBackgroundRestriction(getBackgroundRestrictedApps(), onComplete);
    }
    private Set<String> getActualBackgroundRestrictedApps() {
        return getBackgroundRestrictionState().restrictedPackages;
    }
    private BackgroundRestrictionState getBackgroundRestrictionState() {
        Set<String> fallbackPackages = getBackgroundRestrictedApps();
        if (!supportsBackgroundRestriction() || !shellManager.hasAnyShellPermission()) {
            return new BackgroundRestrictionState(fallbackPackages, false);
        }
        Set<String> restrictedPackages = new HashSet<>();
        boolean querySucceeded = false;
        String ignoreOutput = shellManager.runShellCommandAndGetFullOutput(
                "cmd appops query-op --user current " + BACKGROUND_RESTRICTION_OP + " ignore");
        if (ignoreOutput != null) { querySucceeded = true; mergeBackgroundRestrictedPackages(restrictedPackages, ignoreOutput); }
        String denyOutput = shellManager.runShellCommandAndGetFullOutput(
                "cmd appops query-op --user current " + BACKGROUND_RESTRICTION_OP + " deny");
        if (denyOutput != null) { querySucceeded = true; mergeBackgroundRestrictedPackages(restrictedPackages, denyOutput); }
        return new BackgroundRestrictionState(querySucceeded ? restrictedPackages : fallbackPackages, querySucceeded);
    }
    private void mergeBackgroundRestrictedPackages(Set<String> packages, String output) {
        if (output == null || output.trim().isEmpty()) return;
        Matcher matcher = PACKAGE_NAME_PATTERN.matcher(output);
        while (matcher.find()) packages.add(matcher.group());
    }
    private void applyBackgroundRestrictionState(AppModel model, Set<String> desiredPackages, BackgroundRestrictionState actualState) {
        boolean desired = desiredPackages.contains(model.getPackageName());
        model.setBackgroundRestrictionDesired(desired);
        model.setBackgroundRestrictionActualKnown(actualState.querySucceeded);
        if (actualState.querySucceeded) model.setBackgroundRestrictionActual(actualState.restrictedPackages.contains(model.getPackageName()));
        else model.setBackgroundRestrictionActual(desired);
    }
    private Set<String> sanitizeBackgroundRestrictionTargets(Set<String> targetPackages) {
        Set<String> desiredPackages = new HashSet<>();
        if (targetPackages == null) return desiredPackages;
        for (String packageName : targetPackages) {
            if (packageName != null && !packageName.isEmpty() && !packageName.equals(context.getPackageName()))
                desiredPackages.add(packageName);
        }
        return desiredPackages;
    }
    private void logRestrictionResult(String packageName, String action, ShellManager.ShellResult appOpsResult, ShellManager.ShellResult forceStopResult) {
        StringBuilder detail = new StringBuilder().append("appops=").append(formatShellOutcome(appOpsResult));
        if (forceStopResult != null) detail.append(" force-stop=").append(formatShellOutcome(forceStopResult));
        String outcome = appOpsResult != null && appOpsResult.succeeded() && (forceStopResult == null || forceStopResult.succeeded()) ? "ok" : "failed";
        BackgroundRestrictionLog.log(context, packageName, action, outcome, detail.toString());
    }
    private void logRestrictionVerification(String packageName, String action, BackgroundRestrictionState state, boolean desiredRestricted) {
        if (!state.querySucceeded) {
            BackgroundRestrictionLog.log(context, packageName, action, "verify-unavailable", "AppOps query failed");
            return;
        }
        boolean isRestricted = state.restrictedPackages.contains(packageName);
        BackgroundRestrictionLog.log(context, packageName, action,
                desiredRestricted == isRestricted ? "verified" : "verify-failed",
                "expected=" + (desiredRestricted ? "restricted" : "allowed") + " actual=" + (isRestricted ? "restricted" : "allowed"));
    }
    private String formatShellOutcome(ShellManager.ShellResult result) {
        if (result == null) return "n/a";
        StringBuilder detail = new StringBuilder(result.succeeded() ? "ok" : "failed");
        if (!result.output().isEmpty()) detail.append("[").append(result.output()).append("]");
        else if (!result.succeeded() && result.exitCode() >= 0) detail.append("[exit=").append(result.exitCode()).append("]");
        return detail.toString();
    }
    public String getBackgroundRestrictionLogText() { return BackgroundRestrictionLog.readDisplayText(context); }
    public void clearBackgroundRestrictionLog() { BackgroundRestrictionLog.clear(context); }

    private static final class BackgroundRestrictionState {
        private final Set<String> restrictedPackages;
        private final boolean querySucceeded;
        private BackgroundRestrictionState(Set<String> restrictedPackages, boolean querySucceeded) {
            this.restrictedPackages = restrictedPackages;
            this.querySucceeded = querySucceeded;
        }
    }

    public boolean toggleWhitelist(String packageName) {
        Set<String> whitelisted = getWhitelistedApps();
        boolean isNowWhitelisted;
        if (whitelisted.contains(packageName)) { whitelisted.remove(packageName); isNowWhitelisted = false; }
        else { whitelisted.add(packageName); isNowWhitelisted = true; }
        saveWhitelistedApps(whitelisted);
        return isNowWhitelisted;
    }

    public void killPackages(List<String> packageNames, Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            shellManager.checkShellPermissions();
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        if (packageNames == null || packageNames.isEmpty()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        long totalKb = 0;
        Map<String, Long> recoveredKbByPackage = new HashMap<>();
        for (String pkg : packageNames) {
            long appRamKb = 0;
            for (AppModel app : currentAppsList) {
                if (app.getPackageName().equals(pkg)) { appRamKb = app.getAppRamBytes(); break; }
            }
            if (appRamKb > 0) { recoveredKbByPackage.put(pkg, appRamKb); totalKb += appRamKb; }
        }
        String command = packageNames.stream().map(pkg -> "am force-stop " + pkg).collect(Collectors.joining("; "));
        final long finalTotalKb = totalKb;
        final List<String> packagesToLog = new ArrayList<>(packageNames);
        final Map<String, Long> recoveredToLog = new HashMap<>(recoveredKbByPackage);
        shellManager.runShellCommand(command, () -> {
            removeAudioProtection(new HashSet<>(packagesToLog));
            executor.execute(() -> recordSuccessfulKills(packagesToLog, recoveredToLog));
            Toast.makeText(context, "Free up " + formatMemorySize(finalTotalKb), Toast.LENGTH_LONG).show();
            if (onComplete != null) onComplete.run();
        }, () -> {
            Toast.makeText(context, "Failed to kill selected apps", Toast.LENGTH_SHORT).show();
            if (onComplete != null) onComplete.run();
        });
    }

    public void killApp(String packageName, Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            shellManager.checkShellPermissions();
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        if (packageName == null || packageName.isEmpty()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        long appRamBytes = 0;
        for (AppModel app : currentAppsList) {
            if (app.getPackageName().equals(packageName)) { appRamBytes = app.getAppRamBytes(); break; }
        }
        final String packageToKill = packageName;
        final Map<String, Long> recoveredKbByPackage = new HashMap<>();
        if (appRamBytes > 0) recoveredKbByPackage.put(packageToKill, appRamBytes);
        final long finalAppRamBytes = appRamBytes;
        shellManager.runShellCommand("am force-stop " + packageToKill, () -> {
            removeAudioProtection(Collections.singleton(packageToKill));
            executor.execute(() -> recordSuccessfulKills(Collections.singletonList(packageToKill), recoveredKbByPackage));
            if (finalAppRamBytes > 0)
                Toast.makeText(context, "Free up " + formatMemorySize(finalAppRamBytes), Toast.LENGTH_LONG).show();
            if (onComplete != null) onComplete.run();
        }, () -> {
            Toast.makeText(context, "Failed to stop " + packageName, Toast.LENGTH_SHORT).show();
            if (onComplete != null) onComplete.run();
        });
    }

    public void uninstallPackage(String packageName, Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            shellManager.checkShellPermissions();
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        if (packageName == null || packageName.isEmpty()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        shellManager.runShellCommand("pm uninstall " + packageName, () -> {
            Toast.makeText(context, "Uninstall command sent for " + packageName, Toast.LENGTH_SHORT).show();
            if (onComplete != null) onComplete.run();
        }, () -> {
            Toast.makeText(context, "Failed to uninstall " + packageName, Toast.LENGTH_SHORT).show();
            if (onComplete != null) onComplete.run();
        });
    }

    public void setShowSystemApps(boolean show) { this.showSystemApps = show; }
    public void setShowPersistentApps(boolean show) { this.showPersistentApps = show; }

    public void clearCaches(Runnable onComplete) {
        if (!shellManager.hasAnyShellPermission()) {
            if (onComplete != null) handler.post(onComplete);
            return;
        }
        executor.execute(() -> shellManager.runShellCommand("pm trim-caches 4096G", () -> {
            Toast.makeText(context, "Caches cleared", Toast.LENGTH_SHORT).show();
            if (onComplete != null) onComplete.run();
        }, () -> {
            Toast.makeText(context, "Failed to clear caches", Toast.LENGTH_SHORT).show();
            if (onComplete != null) onComplete.run();
        }));
    }

    private void recordSuccessfulKills(List<String> packageNames, Map<String, Long> recoveredKbByPackage) {
        if (packageNames == null || packageNames.isEmpty()) return;
        com.northmendo.Appzuku.db.AppStatsDao appStatsDao =
                com.northmendo.Appzuku.db.AppDatabase.getInstance(context).appStatsDao();
        PackageManager packageManager = context.getPackageManager();
        long now = System.currentTimeMillis();
        for (String packageName : new HashSet<>(packageNames)) {
            if (packageName == null || packageName.isEmpty()) continue;
            com.northmendo.Appzuku.db.AppStats stats = appStatsDao.getStats(packageName);
            String appName = resolveInstalledAppName(packageManager, packageName);
            if (stats == null) {
                stats = new com.northmendo.Appzuku.db.AppStats(packageName);
                stats.appName = appName;
                appStatsDao.insert(stats);
            } else if ((stats.appName == null || stats.appName.trim().isEmpty())
                    && appName != null && !appName.trim().isEmpty()) {
                appStatsDao.updateAppName(packageName, appName);
            }
            appStatsDao.incrementKill(packageName, now);
            long recoveredKb = recoveredKbByPackage != null ? recoveredKbByPackage.getOrDefault(packageName, 0L) : 0L;
            if (recoveredKb > 0) appStatsDao.addRecoveredKb(packageName, recoveredKb);
        }
    }

    private String resolveInstalledAppName(PackageManager packageManager, String packageName) {
        try {
            ApplicationInfo appInfo = packageManager.getApplicationInfo(packageName, 0);
            CharSequence label = packageManager.getApplicationLabel(appInfo);
            if (label != null) return label.toString();
        } catch (PackageManager.NameNotFoundException ignored) {}
        return null;
    }

    private void updateWidget() {
        try {
            AppWidgetManager appWidgetManager = AppWidgetManager.getInstance(context);
            ComponentName widgetComponent = new ComponentName(context, AppzukuWidget.class);
            int[] appWidgetIds = appWidgetManager.getAppWidgetIds(widgetComponent);
            for (int appWidgetId : appWidgetIds) {
                AppzukuWidget.updateAppWidget(context, appWidgetManager, appWidgetId);
            }
        } catch (Exception ignored) {}
    }
}
