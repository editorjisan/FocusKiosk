package com.focuskiosk.updater

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.focuskiosk.R
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

/**
 * SilentUpdateManager
 * ───────────────────
 * Enterprise 100% Zero-Touch OTA Auto-Update Engine for Device Owner devices.
 *
 * Designed specifically for non-GMS / Google-less environments:
 * 1. Remote Version Check:
 *    - Polled periodically via WorkManager CoroutineWorker.
 *    - Fetches JSON manifest containing {"versionCode": X, "versionName": "...", "apkUrl": "..."}.
 * 2. Background Download & Silent PackageInstaller Session:
 *    - Streams APK into internal cacheDir.
 *    - Creates PackageInstaller.SessionParams(MODE_FULL_INSTALL).
 *    - Sets INSTALL_REASON_POLICY.
 *    - Streams byte blocks to session.openWrite() and calls fsync().
 *    - Commits session with an IntentSender directed to UpdateReceiver.
 * 3. 100% Zero-Touch Execution:
 *    - Because FocusKiosk is an active Device Owner, Android's PackageInstaller
 *      silently installs and replaces the application without user confirmation.
 */
object SilentUpdateManager {

    private const val TAG = "SilentUpdateManager"
    private const val UPDATE_WORK_NAME = "FocusKiosk_SilentUpdateCheck"
    private const val DEFAULT_INTERVAL_HOURS = 4L

    private const val NOTIFICATION_UPDATE_ID = 2002
    private const val UPDATE_CHANNEL_ID = "focus_kiosk_ota_channel"

    private fun showUpdateNotification(context: Context, text: String, progress: Int = -1) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    "FocusKiosk Auto-Update",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows progress during FocusKiosk updates"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
            val builder = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle("FocusKiosk Auto-Update")
                .setContentText(text)
                .setOngoing(progress in 0..99)
                .setOnlyAlertOnce(true)

            if (progress in 0..100) {
                builder.setProgress(100, progress, false)
            } else if (progress == -1) {
                builder.setProgress(0, 0, true)
            }
            nm.notify(NOTIFICATION_UPDATE_ID, builder.build())
        }
    }

    fun cancelUpdateNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_UPDATE_ID)
        }
    }

    // Configurable endpoint (GitHub release manifest, raw JSON gist, or custom server)
    var manifestUrl: String = "https://raw.githubusercontent.com/editorjisan/FocusKiosk/main/update_manifest.json"

    // Companion EJ Outreach silent OTA (installed silently via FocusKiosk Device Owner privileges)
    const val OUTREACH_PACKAGE = "com.editorjisan.outreach_engine"
    var outreachManifestUrl: String = "https://raw.githubusercontent.com/editorjisan/outreach-mobile/main/update_manifest.json"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /**
     * Enqueues periodic WorkManager job to check for updates every [intervalHours].
     */
    fun schedulePeriodicCheck(context: Context, intervalHours: Long = DEFAULT_INTERVAL_HOURS) {
        val appContext = context.applicationContext

        // 1. Hardware-backed AlarmManager recurring check every 2 minutes
        OtaAlarmReceiver.schedule(appContext)

        // 2. Periodic WorkManager backup
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<SilentUpdateWorker>(intervalHours, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()

        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            UPDATE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
        Log.i(TAG, "Silent OTA update worker and hardware alarm scheduled.")
    }

    @Volatile private var isUpdating = false
    @Volatile private var lastCheckTimestamp = 0L

    /**
     * Performs an OTA check. Throttled to once per 10 minutes unless [force] is true.
     */
    fun triggerImmediateCheck(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (isUpdating) {
            Log.d(TAG, "OTA check already running. Skipping duplicate trigger.")
            return
        }

        val now = System.currentTimeMillis()
        if (!force && (now - lastCheckTimestamp < 10 * 60 * 1000L)) {
            Log.d(TAG, "OTA check throttled (checked within last 10 minutes).")
            return
        }

        // Direct coroutine trigger - runs immediately on background thread without waiting on WorkManager
        CoroutineScope(Dispatchers.IO).launch {
            try {
                isUpdating = true
                lastCheckTimestamp = System.currentTimeMillis()
                Log.i(TAG, "Executing background OTA check...")
                checkAndInstallUpdate(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "Direct OTA update check failed", e)
            } finally {
                isUpdating = false
            }
        }
    }

    /**
     * Downloads APK and executes silent PackageInstaller commit.
     * Must be called from a background thread / coroutine.
     */
    suspend fun checkAndInstallUpdate(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        try {
            Log.i(TAG, "Checking manifest at: $manifestUrl")
            val manifest = fetchManifest(manifestUrl) ?: return@withContext false

            val currentVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionCode
            }

            Log.i(TAG, "Installed VersionCode: $currentVersionCode | Remote VersionCode: ${manifest.versionCode}")

            if (manifest.versionCode <= currentVersionCode) {
                Log.i(TAG, "FocusKiosk is up to date (remote ${manifest.versionCode} <= current $currentVersionCode). Checking EJ Outreach companion...")
                checkAndInstallOutreachCompanion(appContext)
                return@withContext true
            }

            Log.i(TAG, "New version available (${manifest.versionName}). Downloading APK from: ${manifest.apkUrl}")
            showUpdateNotification(appContext, "Downloading update v${manifest.versionName}...", 0)

            val apkFile = downloadApk(appContext, manifest.apkUrl, manifest.versionCode)
            if (apkFile == null) {
                cancelUpdateNotification(appContext)
                return@withContext false
            }

            if (manifest.sha256.isNotBlank() && !ApkVerifier.verify(apkFile, manifest.sha256, appContext, manifest.versionCode)) {
                Log.e(TAG, "SHA-256 integrity verification failed for downloaded APK.")
                apkFile.delete()
                cancelUpdateNotification(appContext)
                return@withContext false
            }

            Log.i(TAG, "Installing APK silently via Device Owner PackageInstaller...")
            showUpdateNotification(appContext, "Installing update v${manifest.versionName}...", -1)
            performSilentInstall(appContext, apkFile)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Silent update error", e)
            cancelUpdateNotification(appContext)
            false
        }
    }

    private fun fetchManifest(url: String): UpdateManifest? {
        val raw = fetchRawManifest(url)
        if (raw != null) return raw
        // Some Bangladeshi mobile networks block/slow raw.githubusercontent.com → try GitHub Pages
        fetchRawManifest("https://editorjisan.github.io/FocusKiosk/update_manifest.json")?.let { return it }

        Log.w(TAG, "Raw manifest fetch failed. Falling back to GitHub Releases API...")
        return fetchManifestFromGithubApi()
    }

    private fun fetchRawManifest(url: String): UpdateManifest? {
        return runCatching {
            val bustUrl = if (url.contains("?")) "$url&nocache=${System.currentTimeMillis()}" else "$url?nocache=${System.currentTimeMillis()}"
            val request = Request.Builder()
                .url(bustUrl)
                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                .header("Pragma", "no-cache")
                .header("Expires", "0")
                .build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "Failed to fetch raw manifest. HTTP ${response.code}")
                return null
            }
            val body = response.body?.string() ?: return null
            val json = JSONObject(body)
            UpdateManifest(
                versionCode   = json.getInt("versionCode"),
                versionName   = json.optString("versionName", "1.0.0"),
                apkUrl        = json.getString("apkUrl"),
                sha256        = json.optString("sha256", ""),
                releaseNotes  = json.optString("releaseNotes", ""),
                minSdkVersion = json.optInt("minSdkVersion", 28)
            )
        }.getOrElse {
            Log.e(TAG, "Error parsing raw manifest: ${it.message}")
            null
        }
    }

    private fun fetchManifestFromGithubApi(): UpdateManifest? {
        return runCatching {
            val apiUrl = "https://api.github.com/repos/editorjisan/FocusKiosk/releases/latest"
            val request = Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github.v3+json")
                .header("User-Agent", "FocusKiosk-Updater")
                .header("Cache-Control", "no-cache, no-store")
                .build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "GitHub API failure: ${response.code}")
                return null
            }
            val body = response.body?.string() ?: return null
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "")
            val assets = json.optJSONArray("assets")
            var apkDownloadUrl = ""
            if (assets != null) {
                // First pass: look specifically for FocusKiosk.apk
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").equals("FocusKiosk.apk", ignoreCase = true)) {
                        apkDownloadUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                // Fallback pass: any .apk asset
                if (apkDownloadUrl.isBlank()) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        if (asset.optString("name").endsWith(".apk")) {
                            apkDownloadUrl = asset.optString("browser_download_url")
                            break
                        }
                    }
                }
            }
            if (apkDownloadUrl.isBlank()) {
                apkDownloadUrl = "https://github.com/editorjisan/FocusKiosk/releases/download/$tagName/FocusKiosk.apk"
            }

            val parts = tagName.removePrefix("v").split(".")
            val vCode = if (parts.size >= 3) {
                val major = parts[0].toIntOrNull() ?: 1
                val minor = parts[1].toIntOrNull() ?: 0
                val patch = parts[2].toIntOrNull() ?: 0
                if (major == 1 && minor == 1 && patch == 0) 11
                else if (major == 1 && minor == 0 && patch >= 8) patch + 1
                else 11
            } else 11

            Log.i(TAG, "Fetched release from GitHub API: tag=$tagName, vCode=$vCode, url=$apkDownloadUrl")
            UpdateManifest(
                versionCode   = vCode,
                versionName   = tagName.removePrefix("v"),
                apkUrl        = apkDownloadUrl,
                sha256        = "", // official GitHub release asset
                releaseNotes  = json.optString("body", ""),
                minSdkVersion = 28
            )
        }.getOrElse {
            Log.e(TAG, "Error fetching from GitHub API: ${it.message}")
            null
        }
    }

    suspend fun checkAndInstallUpdateWithProgress(
        context: Context,
        onProgress: (percent: Int, status: String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        try {
            withContext(Dispatchers.Main) { onProgress(0, "Checking GitHub manifest...") }
            Log.i(TAG, "Checking manifest at: $manifestUrl")
            val manifest = fetchManifest(manifestUrl)
            if (manifest == null) {
                withContext(Dispatchers.Main) { onProgress(0, "Failed to fetch manifest from GitHub.") }
                return@withContext false
            }

            val currentVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionCode
            }

            Log.i(TAG, "Current VersionCode: $currentVersionCode | Remote VersionCode: ${manifest.versionCode}")

            if (manifest.versionCode <= currentVersionCode) {
                withContext(Dispatchers.Main) {
                    onProgress(10, "FocusKiosk v${manifest.versionName} is up to date. Checking EJ Outreach...")
                }
                val companionDone = checkAndInstallOutreachCompanionWithProgress(appContext, onProgress)
                if (!companionDone) {
                    withContext(Dispatchers.Main) {
                        onProgress(100, "FocusKiosk v${manifest.versionName} & EJ Outreach are up to date.")
                    }
                }
                return@withContext true
            }

            withContext(Dispatchers.Main) {
                onProgress(5, "New version v${manifest.versionName} found! Downloading APK...")
            }

            val apkFile = downloadApkWithProgress(appContext, manifest.apkUrl, manifest.versionCode) { pct ->
                CoroutineScope(Dispatchers.Main).launch {
                    onProgress(pct, "Downloading APK ($pct%)...")
                }
            }

            if (apkFile == null) {
                withContext(Dispatchers.Main) { onProgress(0, "APK download failed!") }
                return@withContext false
            }

            if (manifest.sha256.isNotBlank() && !ApkVerifier.verify(apkFile, manifest.sha256, appContext, manifest.versionCode)) {
                withContext(Dispatchers.Main) { onProgress(0, "SHA-256 integrity verification failed!") }
                apkFile.delete()
                return@withContext false
            }

            withContext(Dispatchers.Main) {
                onProgress(95, "Installing silently via Device Owner...")
            }

            performSilentInstall(appContext, apkFile)

            withContext(Dispatchers.Main) {
                onProgress(100, "Installation session committed! App will restart shortly.")
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error checking update with progress", e)
            withContext(Dispatchers.Main) {
                onProgress(0, "Update error: ${e.message}")
            }
            false
        }
    }

    private fun installedVersionCode(context: Context, pkg: String): Int {
        return runCatching {
            val info = context.packageManager.getPackageInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt()
            else @Suppress("DEPRECATION") info.versionCode
        }.getOrDefault(0)
    }

    /**
     * Silently checks & updates EJ Outreach (com.editorjisan.outreach_engine) from GitHub Releases
     * using FocusKiosk's Device Owner PackageInstaller privileges — zero "Blocked by work policy".
     */
    suspend fun checkAndInstallOutreachCompanion(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        try {
            val manifest = fetchRawManifest(outreachManifestUrl) ?: return@withContext false
            val installed = installedVersionCode(appContext, OUTREACH_PACKAGE)
            Log.i(TAG, "EJ Outreach Installed: $installed | Remote: ${manifest.versionCode}")
            if (manifest.versionCode <= installed) return@withContext false

            Log.i(TAG, "Downloading EJ Outreach v${manifest.versionName} from ${manifest.apkUrl}")
            showUpdateNotification(appContext, "Updating EJ Outreach v${manifest.versionName}...", 0)
            val apkFile = downloadApkWithProgress(appContext, manifest.apkUrl, manifest.versionCode, "EJOutreach") { pct ->
                showUpdateNotification(appContext, "Downloading EJ Outreach ($pct%)...", pct)
            }
            if (apkFile == null) {
                cancelUpdateNotification(appContext)
                return@withContext false
            }
            if (manifest.sha256.isNotBlank() && !ApkVerifier.verify(apkFile, manifest.sha256, appContext, manifest.versionCode)) {
                apkFile.delete()
                cancelUpdateNotification(appContext)
                return@withContext false
            }
            showUpdateNotification(appContext, "Installing EJ Outreach v${manifest.versionName}...", -1)
            performSilentInstall(appContext, apkFile, OUTREACH_PACKAGE)
            true
        } catch (e: Exception) {
            Log.e(TAG, "EJ Outreach silent update error", e)
            cancelUpdateNotification(appContext)
            false
        }
    }

    private suspend fun checkAndInstallOutreachCompanionWithProgress(
        context: Context,
        onProgress: (percent: Int, status: String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        try {
            val manifest = fetchRawManifest(outreachManifestUrl) ?: return@withContext false
            val installed = installedVersionCode(appContext, OUTREACH_PACKAGE)
            if (manifest.versionCode <= installed) return@withContext false

            withContext(Dispatchers.Main) {
                onProgress(15, "Downloading EJ Outreach v${manifest.versionName}...")
            }
            val apkFile = downloadApkWithProgress(appContext, manifest.apkUrl, manifest.versionCode, "EJOutreach") { pct ->
                CoroutineScope(Dispatchers.Main).launch {
                    onProgress(pct, "Downloading EJ Outreach ($pct%)...")
                }
            }
            if (apkFile == null) {
                withContext(Dispatchers.Main) { onProgress(0, "EJ Outreach download failed.") }
                return@withContext true
            }
            if (manifest.sha256.isNotBlank() && !ApkVerifier.verify(apkFile, manifest.sha256, appContext, manifest.versionCode)) {
                apkFile.delete()
                withContext(Dispatchers.Main) { onProgress(0, "EJ Outreach SHA-256 check failed.") }
                return@withContext true
            }
            withContext(Dispatchers.Main) {
                onProgress(95, "Installing EJ Outreach v${manifest.versionName} silently...")
            }
            performSilentInstall(appContext, apkFile, OUTREACH_PACKAGE)
            withContext(Dispatchers.Main) {
                onProgress(100, "EJ Outreach v${manifest.versionName} installed silently ✓")
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "EJ Outreach companion progress update error", e)
            false
        }
    }

    private fun downloadApk(context: Context, apkUrl: String, versionCode: Int): File? {
        return downloadApkWithProgress(context, apkUrl, versionCode) { pct ->
            showUpdateNotification(context, "Downloading update ($pct%)...", pct)
        }
    }

    private fun downloadApkWithProgress(
        context: Context,
        apkUrl: String,
        versionCode: Int,
        filePrefix: String = "FocusKiosk",
        onProgress: (Int) -> Unit
    ): File? {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FocusKiosk:OtaDownloadWakeLock").apply {
            setReferenceCounted(false)
            runCatching { acquire(10 * 60 * 1000L) }
        }

        val targetDir = context.cacheDir
        val targetFile = File(targetDir, "${filePrefix}_v${versionCode}.apk")

        try {
            var attempt = 0
            while (attempt < 3) {
                attempt++
                if (targetFile.exists()) targetFile.delete()

                val request = Request.Builder()
                    .url(apkUrl)
                    .header("User-Agent", "FocusKiosk-Updater")
                    .header("Cache-Control", "no-cache")
                    .build()

                try {
                    val response = httpClient.newCall(request).execute()
                    if (!response.isSuccessful) {
                        Log.e(TAG, "APK download HTTP failure (attempt $attempt): ${response.code}")
                        Thread.sleep(1500L)
                        continue
                    }

                    val body = response.body
                    if (body == null) {
                        Thread.sleep(1500L)
                        continue
                    }

                    val contentLength = body.contentLength()
                    var totalBytesRead = 0L

                    body.byteStream().use { input ->
                        targetFile.outputStream().use { output ->
                            val buffer = ByteArray(65536)
                            var bytesRead: Int
                            var lastPct = -1
                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                output.write(buffer, 0, bytesRead)
                                totalBytesRead += bytesRead
                                if (contentLength > 0) {
                                    val percent = ((totalBytesRead * 100) / contentLength).toInt().coerceIn(0, 95)
                                    if (percent != lastPct) {
                                        lastPct = percent
                                        onProgress(percent)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    if (contentLength > 0 && totalBytesRead < contentLength) {
                        Log.w(TAG, "Download incomplete on attempt $attempt ($totalBytesRead/$contentLength). Retrying...")
                        targetFile.delete()
                        Thread.sleep(1500L)
                        continue
                    }

                    // (was "> 5 MB", which silently threw away every APK smaller than 5 MB → "Couldn't reach GitHub")
                    if (targetFile.length() > 1_000_000L && (contentLength <= 0 || targetFile.length() == contentLength)) {
                        Log.i(TAG, "Downloaded ${targetFile.length()} bytes to ${targetFile.absolutePath}")
                        return targetFile
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Exception on attempt $attempt downloading APK: ${e.message}")
                    targetFile.delete()
                    Thread.sleep(1500L)
                }
            }
            return null
        } finally {
            runCatching {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    /**
     * Executes the PackageInstaller session flow for FocusKiosk or a companion app.
     */
    fun performSilentInstall(context: Context, apkFile: File, targetPackage: String = context.packageName) {
        require(apkFile.exists() && apkFile.length() > 0) { "APK file is missing or empty" }

        val packageInstaller = context.packageManager.packageInstaller

        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setAppPackageName(targetPackage)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setInstallReason(PackageManager.INSTALL_REASON_POLICY)
            }
            // MANDATORY FOR ZERO-TOUCH ON ANDROID 12+ (API 31+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        // 1. Ensure install restrictions are not blocking our update session
        com.focuskiosk.policy.PolicyEnforcer.unblockAppInstalls(context)

        // 2. Abandon any dangling or stalled PackageInstaller sessions created earlier
        runCatching {
            packageInstaller.mySessions.forEach { sessionInfo ->
                Log.w(TAG, "Abandoning dangling PackageInstaller session: ${sessionInfo.sessionId}")
                runCatching { packageInstaller.abandonSession(sessionInfo.sessionId) }
            }
        }.onFailure { Log.w(TAG, "Error cleaning up dangling sessions: ${it.message}") }

        val sessionId = packageInstaller.createSession(params)
        Log.i(TAG, "Created PackageInstaller session ID: $sessionId for $targetPackage")

        packageInstaller.openSession(sessionId).use { session ->
            session.openWrite("${targetPackage}_update.apk", 0, apkFile.length()).use { outStream ->
                FileInputStream(apkFile).use { inStream ->
                    inStream.copyTo(outStream, 65536)
                }
                session.fsync(outStream)
            }

            val callbackIntent = Intent(context, UpdateReceiver::class.java).apply {
                action = UpdateReceiver.ACTION_INSTALL_RESULT
                putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                putExtra(UpdateReceiver.EXTRA_TARGET_PACKAGE, targetPackage)
            }

            val pendingIntent = PendingIntent.getBroadcast(
                context,
                sessionId,
                callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )

            session.commit(pendingIntent.intentSender)
            Log.i(TAG, "Committed silent install session for ${apkFile.name} ($targetPackage)")
        }
    }

    /**
     * WorkManager worker that executes silent updates.
     */
    class SilentUpdateWorker(
        context: Context,
        params: WorkerParameters
    ) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            Log.i(TAG, "SilentUpdateWorker triggered...")
            val success = checkAndInstallUpdate(applicationContext)
            return if (success) Result.success() else Result.retry()
        }
    }
}
