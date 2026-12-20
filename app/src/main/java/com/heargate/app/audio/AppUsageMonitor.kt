package com.heargate.app.audio

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import com.heargate.app.model.AllowedAppEntry
import com.heargate.app.model.HearGateRepository

/**
 * Privacy-first app filter: checks whether Usage Access is enabled, detects installed media/game
 * apps, and determines if one of the user's selected apps (e.g., Spotify, YouTube, BGMI)
 * is currently active so HearGate automatically sleeps when the app is closed.
 */
object AppUsageMonitor {

    // Known game packages for Clutch Mode
    val KNOWN_GAME_PACKAGES = setOf(
        "com.pubg.imobile",              // BGMI
        "com.activision.callofduty.shooter", // Call of Duty Mobile
        "com.garena.game.freefire",      // Free Fire
        "com.dts.freefiremax",           // Free Fire MAX
        "com.miHoYo.GenshinImpact",      // Genshin Impact
        "com.mobile.legends",            // Mobile Legends
        "com.kiloo.subwaysurf",          // Subway Surfers
        "com.supercell.clashofclans",    // Clash of Clans
        "com.supercell.clashroyale",     // Clash Royale
        "com.riotgames.league.wildrift"  // Wild Rift
    )

    /**
     * Returns the package name of the foreground app if it's a known game, or null if not.
     */
    fun getForegroundGamePackage(context: Context): String? {
        if (!hasUsageStatsPermission(context)) return null

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 10_000L, now)
        val event = UsageEvents.Event()

        var latestForegroundPkg: String? = null
        var latestForegroundTime = 0L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED && event.timeStamp >= latestForegroundTime) {
                latestForegroundTime = event.timeStamp
                latestForegroundPkg = pkg
            }
        }

        return latestForegroundPkg?.takeIf { it in KNOWN_GAME_PACKAGES }
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun refreshInstalledApps(context: Context) {
        val pm = context.packageManager
        val updated = HearGateRepository.state.value.allowedApps.map { entry ->
            val installed = runCatching {
                pm.getPackageInfo(entry.packageName, 0)
                true
            }.getOrDefault(false)
            entry.copy(isInstalled = installed)
        }
        // Sort installed apps to the top so the user sees their own apps first
        val sorted = updated.sortedByDescending { it.isInstalled }
        HearGateRepository.update {
            it.copy(
                hasUsageAccess = hasUsageStatsPermission(context),
                allowedApps = sorted
            )
        }
    }

    /**
     * Returns the display name of an active/recent selected app if found, or null if none is active.
     */
    fun getActiveAllowedApp(
        context: Context,
        allowedApps: List<AllowedAppEntry>,
        isMediaPlaying: Boolean
    ): String? {
        if (!hasUsageStatsPermission(context)) return null

        val enabledPackages = allowedApps.filter { it.isEnabled }.associateBy { it.packageName }
        if (enabledPackages.isEmpty()) return null

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        // Look back up to 15 minutes if audio is playing in background (e.g., Spotify with screen off),
        // or 15 seconds if checking foreground app.
        val lookbackMs = if (isMediaPlaying) 15 * 60_000L else 15_000L
        val events = usm.queryEvents(now - lookbackMs, now)
        val event = UsageEvents.Event()

        var latestForegroundPkg: String? = null
        var latestAllowedPkg: String? = null
        var latestForegroundTime = 0L
        var latestAllowedTime = 0L
        val closedPackages = mutableSetOf<String>()

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    closedPackages.remove(pkg)
                    if (event.timeStamp >= latestForegroundTime) {
                        latestForegroundTime = event.timeStamp
                        latestForegroundPkg = pkg
                    }
                    if (enabledPackages.containsKey(pkg) && event.timeStamp >= latestAllowedTime) {
                        latestAllowedTime = event.timeStamp
                        latestAllowedPkg = pkg
                    }
                }
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    if (!isMediaPlaying && pkg == latestAllowedPkg) {
                        closedPackages.add(pkg)
                    }
                }
            }
        }

        // If foreground is currently one of the selected apps, allow immediately
        val fgMatch = latestForegroundPkg?.let { enabledPackages[it] }
        if (fgMatch != null) return fgMatch.displayName

        // If audio is actively playing (e.g. Spotify in background) and an allowed app ran recently
        if (isMediaPlaying && latestAllowedPkg != null && !closedPackages.contains(latestAllowedPkg)) {
            return enabledPackages[latestAllowedPkg]?.displayName
        }

        return null
    }
}
