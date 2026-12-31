package com.quicklauncher.app.core

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import com.quicklauncher.app.data.AppEntry
import com.quicklauncher.app.data.AppShortcutItem
import com.quicklauncher.app.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Saved app keys ("package/Activity", plus "#n" for a work copy) whose launcher entry is gone while
 * the same app now has exactly one entry that has only just appeared: old key → new key.
 */
internal fun findMovedKeys(saved: Set<String>, installed: List<String>, fresh: Set<String>): Map<String, String> {
    val present = installed.toSet()
    fun owner(key: String) = key.substringBefore('/') + "#" + key.substringAfter('#', "")
    val byOwner = installed.groupBy { owner(it) }
    return saved.filter { it.contains('/') && it !in present }.mapNotNull { old ->
        val only = byOwner[owner(old)]?.singleOrNull() ?: return@mapNotNull null
        if (only in fresh && only !in saved) old to only else null
    }.toMap()
}

class AppRepository(
    private val context: Context,
    private val settings: SettingsStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val userManager = context.getSystemService(UserManager::class.java)
    private val cacheFile = File(context.filesDir, "apps_cache.json")

    private val _rawApps = MutableStateFlow<List<AppEntry>>(loadCache())

    /** All installed launchable apps with custom renames applied, sorted alphabetically. */
    val allApps: StateFlow<List<AppEntry>> = combine(_rawApps, settings.renamedApps) { apps, renamed ->
        apps.map { entry ->
            val custom = renamed[entry.componentKey]
            if (custom != null) entry.copy(displayLabel = custom) else entry.copy(displayLabel = entry.originalLabel)
        }.sortedBy { it.displayLabel.lowercase(Locale.getDefault()) }
    }.stateIn(scope, SharingStarted.Eagerly, _rawApps.value)

    /** Visible apps in the drawer (hidden apps excluded). */
    val visibleApps: StateFlow<List<AppEntry>> = combine(allApps, settings.hiddenApps) { apps, hidden ->
        apps.filterNot { hidden.contains(it.componentKey) }
    }.stateIn(scope, SharingStarted.Eagerly, _rawApps.value)

    /** Ordered favorite apps capped by maxFavorites. */
    val favoriteApps: StateFlow<List<AppEntry>> = combine(
        visibleApps,
        settings.favorites,
        settings.maxFavorites
    ) { apps, favKeys, maxFavs ->
        val byKey = apps.associateBy { it.componentKey }
        favKeys.mapNotNull { byKey[it] }.take(maxFavs)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val launcherCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            val serial = if (user == Process.myUserHandle()) null
            else runCatching { userManager.getSerialNumberForUser(user) }.getOrNull()
            settings.removeAppReferences(packageName, serial)
            refresh()
        }

        override fun onPackageAdded(packageName: String, user: UserHandle) = appUpdated(packageName)
        override fun onPackageChanged(packageName: String, user: UserHandle) = appUpdated(packageName)
        override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = refresh()
        override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = refresh()
    }

    /** Told about every installed, updated or changed app, so its icon can be loaded again. */
    var onAppUpdated: ((String) -> Unit)? = null

    private fun appUpdated(packageName: String) {
        onAppUpdated?.invoke(packageName)
        refresh()
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val pkg = intent?.data?.schemeSpecificPart
            if (intent?.action == Intent.ACTION_PACKAGE_REMOVED &&
                intent.getBooleanExtra(Intent.EXTRA_REPLACING, false) == false &&
                pkg != null
            ) {
                settings.removeAppReferences(pkg)
            } else if (pkg != null) {
                onAppUpdated?.invoke(pkg)
            }
            refresh()
        }
    }

    init {
        runCatching { launcherApps.registerCallback(launcherCallback) }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            androidx.core.content.ContextCompat.registerReceiver(
                context,
                packageReceiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(packageReceiver, filter)
        }
        refresh()
    }

    private val refreshLock = kotlinx.coroutines.sync.Mutex()
    /** When each launcher entry turned up; only fresh ones can take over a missing entry. */
    private val firstSeenMs = HashMap<String, Long>()

    fun refresh() {
        scope.launch {
            refreshLock.lock()
            try {
                val scanned = scanAllProfiles()
                val known = _rawApps.value.mapTo(HashSet()) { it.componentKey }
                if (scanned.isNotEmpty() && known.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    scanned.forEach { if (it.componentKey !in known) firstSeenMs[it.componentKey] = now }
                    findMovedKeys(
                        saved = settings.savedAppKeys(),
                        installed = scanned.map { it.componentKey },
                        fresh = firstSeenMs.filterValues { now - it < 10L * 60 * 1000 }.keys
                    ).forEach { (old, new) -> settings.replaceAppKey(old, new) }
                }
                _rawApps.value = scanned
                saveCache(scanned)
                if (!settings.favoritesInitialized && scanned.isNotEmpty()) {
                    seedDefaultFavorites(scanned)
                }
            } finally {
                refreshLock.unlock()
            }
        }
    }

    private fun scanAllProfiles(): List<AppEntry> {
        val myPackage = context.packageName
        val myUser = Process.myUserHandle()
        val profiles = runCatching { userManager.userProfiles }.getOrNull().orEmpty().ifEmpty { listOf(myUser) }
        val result = ArrayList<AppEntry>(120)

        for (profile in profiles) {
            val serial = userManager.getSerialNumberForUser(profile)
            val isWork = profile != myUser
            val activities = runCatching { launcherApps.getActivityList(null, profile) }.getOrDefault(emptyList())
            for (info in activities) {
                val cn = info.componentName
                if (cn.packageName == myPackage) continue
                val label = info.label?.toString()?.trim()?.ifEmpty { null } ?: cn.packageName
                val baseKey = "${cn.packageName}/${cn.className}"
                val key = if (isWork) "$baseKey#$serial" else baseKey
                result.add(
                    AppEntry(
                        componentKey = key,
                        packageName = cn.packageName,
                        activityName = cn.className,
                        originalLabel = label,
                        displayLabel = label,
                        userSerialNumber = serial,
                        isWorkProfile = isWork,
                        firstInstallTimeMs = runCatching { info.firstInstallTime }.getOrDefault(0L)
                    )
                )
            }
        }
        return result.distinctBy { it.componentKey }
            .sortedBy { it.originalLabel.lowercase(Locale.getDefault()) }
    }

    private fun seedDefaultFavorites(apps: List<AppEntry>) {
        val preferredTokens = listOf(
            listOf("dialer", "phone", "telecom"),
            listOf("messaging", "mms", "messages", "whatsapp"),
            listOf("chrome", "browser", "firefox", "brave", "opera"),
            listOf("camera"),
            listOf("gallery", "photos"),
            listOf("clock", "deskclock", "alarm"),
            listOf("settings")
        )
        val picked = ArrayList<String>()
        val mainApps = apps.filterNot { it.isWorkProfile }
        for (tokens in preferredTokens) {
            val match = mainApps.firstOrNull { app ->
                !picked.contains(app.componentKey) &&
                    tokens.any { t ->
                        app.packageName.lowercase(Locale.ROOT).contains(t) ||
                            app.originalLabel.lowercase(Locale.ROOT) == t
                    }
            }
            if (match != null) picked.add(match.componentKey)
        }
        if (picked.isEmpty()) {
            picked.addAll(mainApps.take(6).map { it.componentKey })
        }
        settings.setFavorites(picked)
        settings.favoritesInitialized = true
    }

    fun findByComponentKey(key: String?): AppEntry? {
        if (key.isNullOrBlank()) return null
        return allApps.value.firstOrNull { it.componentKey == key }
    }

    fun findByPackageName(packageName: String): AppEntry? =
        allApps.value.firstOrNull { it.packageName == packageName }

    /**
     * Set by MainActivity: the on-screen bounds the app opens from and the ActivityOptions for the
     * chosen opening animation (both null for the system default).
     */
    var launchOptionsProvider: (() -> Pair<Rect?, Bundle?>)? = null

    fun launchApp(entry: AppEntry): Boolean {
        val user = userManager.getUserForSerialNumber(entry.userSerialNumber) ?: Process.myUserHandle()
        val cn = ComponentName(entry.packageName, entry.activityName)
        val (bounds, options) = launchOptionsProvider?.invoke() ?: (null to null)
        return runCatching {
            launcherApps.startMainActivity(cn, user, bounds, options)
            true
        }.getOrElse {
            runCatching {
                val intent = context.packageManager.getLaunchIntentForPackage(entry.packageName) ?: return false
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent, options)
                true
            }.getOrDefault(false)
        }
    }

    fun getShortcuts(entry: AppEntry): List<AppShortcutItem> {
        if (!runCatching { launcherApps.hasShortcutHostPermission() }.getOrDefault(false)) {
            return emptyList()
        }
        val user = userManager.getUserForSerialNumber(entry.userSerialNumber) ?: Process.myUserHandle()
        val query = LauncherApps.ShortcutQuery().apply {
            setPackage(entry.packageName)
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
            )
        }
        val list: List<ShortcutInfo> = runCatching {
            launcherApps.getShortcuts(query, user) ?: emptyList()
        }.getOrDefault(emptyList())

        return list.filter { it.isEnabled }.take(5).map { info ->
            AppShortcutItem(
                id = info.id,
                packageName = info.`package`,
                label = (info.shortLabel ?: info.longLabel ?: info.id).toString(),
                userSerialNumber = entry.userSerialNumber
            )
        }
    }

    fun launchShortcut(shortcut: AppShortcutItem): Boolean {
        if (!runCatching { launcherApps.hasShortcutHostPermission() }.getOrDefault(false)) return false
        val user = userManager.getUserForSerialNumber(shortcut.userSerialNumber) ?: Process.myUserHandle()
        val (bounds, options) = launchOptionsProvider?.invoke() ?: (null to null)
        return runCatching {
            launcherApps.startShortcut(shortcut.packageName, shortcut.id, bounds, options, user)
            true
        }.getOrDefault(false)
    }

    fun openAppInfo(entry: AppEntry) {
        val user = userManager.getUserForSerialNumber(entry.userSerialNumber) ?: Process.myUserHandle()
        val cn = ComponentName(entry.packageName, entry.activityName)
        runCatching {
            launcherApps.startAppDetailsActivity(cn, user, null, null)
        }.onFailure {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", entry.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun uninstallApp(entry: AppEntry) {
        val intent = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.fromParts("package", entry.packageName, null)
            // A work or cloned app: without its user Android offers to remove the personal copy
            userManager.getUserForSerialNumber(entry.userSerialNumber)?.let { putExtra(Intent.EXTRA_USER, it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    private fun loadCache(): List<AppEntry> {
        if (!cacheFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(cacheFile.readText())
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val orig = o.getString("orig")
                AppEntry(
                    componentKey = o.getString("key"),
                    packageName = o.getString("pkg"),
                    activityName = o.getString("cls"),
                    originalLabel = orig,
                    displayLabel = orig,
                    userSerialNumber = o.optLong("user", 0L),
                    isWorkProfile = o.optBoolean("work", false),
                    firstInstallTimeMs = o.optLong("installed", 0L)
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveCache(apps: List<AppEntry>) {
        runCatching {
            val arr = JSONArray()
            apps.forEach { app ->
                arr.put(
                    JSONObject()
                        .put("key", app.componentKey)
                        .put("pkg", app.packageName)
                        .put("cls", app.activityName)
                        .put("orig", app.originalLabel)
                        .put("user", app.userSerialNumber)
                        .put("work", app.isWorkProfile)
                        .put("installed", app.firstInstallTimeMs)
                )
            }
            cacheFile.writeText(arr.toString())
        }
    }
}
