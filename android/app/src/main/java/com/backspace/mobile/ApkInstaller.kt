package com.backspace.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.data.AppSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object ApkInstaller {
    internal const val TAG = "ApkInstaller"
    internal const val ACTION_INSTALL_STATUS = "com.backspace.mobile.action.APK_INSTALL_STATUS"
    internal const val EXTRA_SESSION_ID = "com.backspace.mobile.extra.SESSION_ID"

    private const val CACHE_DIR_NAME = "apk-updates"
    private const val NOTIFICATION_CHANNEL_ID = "apk_update_install"
    private const val NOTIFICATION_TAG = "apk_update_install"
    private const val MAX_APK_BYTES = 200L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5
    private const val BUFFER_SIZE = 16 * 1024
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private val SAFE_APK_NAME = Regex("^[A-Za-z0-9._-]+\\.apk$")
    private val ALLOWED_REDIRECT_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES)
            .build()
    }

    private val inProgress = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)
    private val activeActivityRef = AtomicReference<WeakReference<AppCompatActivity>?>(null)

    fun install(activity: AppCompatActivity, downloadUrl: String, versionCode: Int) {
        val locCtx = AppSettingsStore.localizedContext(activity)
        val initialUrl = downloadUrl.toHttpUrlOrNull()
        if (initialUrl == null || !isAllowedInitialUrl(initialUrl) || versionCode <= 0) {
            showToast(activity, locCtx.getString(R.string.apk_invalid_info))
            return
        }
        if (!activity.packageManager.canRequestPackageInstalls()) {
            showToast(activity, locCtx.getString(R.string.apk_install_permission_needed))
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            runCatching { activity.startActivity(intent) }.onFailure {
                runCatching { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }
            return
        }
        val appContext = activity.applicationContext
        val installed = getInstalledPackageInfo(appContext)
        if (installed != null && versionCode.toLong() <= installed.versionCodeCompat()) {
            showToast(activity, locCtx.getString(R.string.apk_already_latest))
            return
        }
        if (!inProgress.compareAndSet(false, true)) {
            showToast(activity, locCtx.getString(R.string.apk_already_in_progress))
            return
        }

        activeActivityRef.set(WeakReference(activity))
        var job: Job? = null
        val ui = createProgressDialog(activity) {
            job?.cancel()
            activeCall.getAndSet(null)?.cancel()
        }
        if (!activity.isFinishing && !activity.isDestroyed) ui.dialog.show()

        job = activity.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
                    cacheDir.listFiles()?.forEach { runCatching { it.delete() } }
                    val apkFile = File(cacheDir, "update-$versionCode-${System.currentTimeMillis()}.apk")
                    try {
                        downloadApk(locCtx, initialUrl, apkFile) { downloaded, total ->
                            updateProgress(activity, ui, downloaded, total)
                        }
                        updateStage(activity, ui, locCtx.getString(R.string.apk_stage_verifying))
                        validateApk(appContext, locCtx, apkFile, versionCode)
                        updateStage(activity, ui, locCtx.getString(R.string.apk_stage_preparing))
                        commitInstallSession(appContext, apkFile)
                    } finally {
                        runCatching { apkFile.delete() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (isActive) {
                    Log.e(TAG, "Self-update failed", t)
                    val msg = (t as? SecurityException)?.message ?: locCtx.getString(R.string.apk_update_failed)
                    showToast(appContext, msg)
                }
            } finally {
                activeCall.set(null)
                if (!activity.isFinishing && !activity.isDestroyed) runCatching { ui.dialog.dismiss() }
                inProgress.set(false)
            }
        }
    }

    internal fun getForegroundActivity(): AppCompatActivity? =
        activeActivityRef.get()?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed && it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }

    internal fun showInstallNotification(context: Context, sessionId: Int, confirmIntent: Intent) {
        val appContext = context.applicationContext
        val locCtx = AppSettingsStore.localizedContext(appContext)
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            showToast(appContext, locCtx.getString(R.string.apk_notif_return_to_app))
            return
        }
        if (!manager.areNotificationsEnabled()) {
            showToast(appContext, locCtx.getString(R.string.apk_notif_disabled))
            return
        }
        manager.createNotificationChannel(
            NotificationChannel(NOTIFICATION_CHANNEL_ID, locCtx.getString(R.string.apk_notif_channel_name), NotificationManager.IMPORTANCE_HIGH),
        )
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            sessionId,
            Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(locCtx.getString(R.string.apk_notif_title))
            .setContentText(locCtx.getString(R.string.apk_notif_text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        manager.notify(NOTIFICATION_TAG, sessionId, notification)
    }

    internal fun cancelInstallNotification(context: Context, sessionId: Int) {
        if (sessionId >= 0) {
            context.applicationContext.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_TAG, sessionId)
        }
    }

    internal fun showToast(context: Context, message: String) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    private fun isAllowedInitialUrl(url: HttpUrl): Boolean {
        if (url.scheme != "https" || url.port != 443) return false
        if (!url.host.equals("github.com", ignoreCase = true)) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (url.query != null || url.fragment != null) return false
        val seg = url.encodedPathSegments
        return seg.size == 6 &&
            seg[0] == "gouni4967" &&
            seg[1] == "backspace" &&
            seg[2] == "releases" &&
            seg[3] == "download" &&
            seg[4] == "android-latest" &&
            SAFE_APK_NAME.matches(seg[5]) &&
            !seg[5].contains("..")
    }

    private fun isAllowedRedirectUrl(url: HttpUrl): Boolean {
        if (url.scheme != "https" || url.port != 443) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        return url.host.lowercase(Locale.US) in ALLOWED_REDIRECT_HOSTS || isAllowedInitialUrl(url)
    }

    private suspend fun downloadApk(
        locCtx: Context,
        initialUrl: HttpUrl,
        targetFile: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val call = httpClient.newCall(Request.Builder().url(currentUrl).get().build())
            activeCall.set(call)
            val response = try {
                call.execute()
            } catch (e: IOException) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException(locCtx.getString(R.string.apk_download_cancelled)).apply { initCause(e) }
                }
                throw e
            }
            if (response.code in REDIRECT_CODES) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                    throw IOException(locCtx.getString(R.string.apk_redirect_failed))
                }
                val nextUrl = currentUrl.resolve(location) ?: throw IOException(locCtx.getString(R.string.apk_redirect_invalid))
                if (!isAllowedRedirectUrl(nextUrl)) throw SecurityException(locCtx.getString(R.string.apk_redirect_blocked))
                currentUrl = nextUrl
                redirects++
                continue
            }
            response.use { finalResponse ->
                if (!finalResponse.isSuccessful) throw IOException("HTTP ${finalResponse.code}")
                val body = finalResponse.body ?: throw IOException(locCtx.getString(R.string.apk_empty_response))
                val total = body.contentLength()
                if (total > MAX_APK_BYTES) throw IOException(locCtx.getString(R.string.apk_too_large))

                var readTotal = 0L
                var lastPct = -1
                var lastBytes = 0L
                val buf = ByteArray(BUFFER_SIZE)
                body.byteStream().use { input ->
                    targetFile.outputStream().use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            readTotal += n
                            if (readTotal > MAX_APK_BYTES) throw IOException(locCtx.getString(R.string.apk_too_large))
                            output.write(buf, 0, n)
                            if (total > 0L) {
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(readTotal, total)
                                }
                            } else if (readTotal - lastBytes >= 256L * 1024L) {
                                lastBytes = readTotal
                                onProgress(readTotal, -1L)
                            }
                        }
                        output.flush()
                    }
                }
                if (readTotal <= 0L || (total > 0L && readTotal != total)) {
                    throw IOException(locCtx.getString(R.string.apk_incomplete))
                }
                onProgress(readTotal, total)
            }
            return
        }
    }

    private fun validateApk(context: Context, locCtx: Context, apkFile: File, expectedVersionCode: Int) {
        val installed = getInstalledPackageInfo(context) ?: throw IOException(locCtx.getString(R.string.apk_installed_info_missing))
        val archive = getArchivePackageInfo(context, apkFile.absolutePath) ?: throw IOException(locCtx.getString(R.string.apk_parse_failed))
        if (archive.packageName != context.packageName) throw SecurityException(locCtx.getString(R.string.apk_package_mismatch))
        val candidateVersion = archive.versionCodeCompat()
        if (candidateVersion != expectedVersionCode.toLong() || candidateVersion <= installed.versionCodeCompat()) {
            throw SecurityException(locCtx.getString(R.string.apk_version_mismatch))
        }
        val installedDigests = installed.signingCertDigests()
        if (installedDigests.isEmpty() || archive.signingCertDigests() != installedDigests) {
            throw SecurityException(locCtx.getString(R.string.apk_cert_mismatch))
        }
    }

    private suspend fun commitInstallSession(context: Context, apkFile: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0L, apkFile.length()).use { out ->
                    apkFile.inputStream().use { input ->
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    session.fsync(out)
                }
                val callback = Intent(context, ApkInstallReceiver::class.java).apply {
                    action = ACTION_INSTALL_STATUS
                    putExtra(EXTRA_SESSION_ID, sessionId)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(context, sessionId, callback, flags)
                session.commit(pi.intentSender)
                committed = true
            }
        } finally {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
        }
    }

    private fun signingFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        @Suppress("DEPRECATION")
        PackageManager.GET_SIGNATURES
    }

    private fun getInstalledPackageInfo(context: Context): PackageInfo? = runCatching {
        val flags = signingFlags()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, flags)
        }
    }.getOrNull()

    private fun getArchivePackageInfo(context: Context, apkPath: String): PackageInfo? {
        val flags = signingFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkPath, flags)
        }
    }

    private fun PackageInfo.versionCodeCompat(): Long = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        longVersionCode
    } else {
        @Suppress("DEPRECATION")
        versionCode.toLong()
    }

    private fun PackageInfo.signingCertDigests(): Set<String> {
        val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = signingInfo ?: return emptySet()
            if (info.hasMultipleSigners()) info.apkContentsSigners
            else info.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: info.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            signatures
        } ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return signers.map { sig -> md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    private data class ProgressUi(val dialog: AlertDialog, val message: TextView, val bar: ProgressBar)

    private fun createProgressDialog(activity: AppCompatActivity, onCancel: () -> Unit): ProgressUi {
        val d = activity.resources.displayMetrics.density
        val msg = TextView(activity).apply { text = activity.getString(R.string.apk_downloading) }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (12 * d).toInt() }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (16 * d).toInt(), (24 * d).toInt(), (16 * d).toInt())
            addView(msg)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.apk_notif_channel_name))
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(activity.getString(R.string.common_cancel)) { _, _ -> onCancel() }
            .create()
        return ProgressUi(dialog, msg, bar)
    }

    private fun updateProgress(activity: AppCompatActivity, ui: ProgressUi, downloaded: Long, total: Long) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !ui.dialog.isShowing) return@runOnUiThread
            if (total > 0L) {
                val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                ui.bar.isIndeterminate = false
                ui.bar.progress = pct
                ui.message.text = activity.getString(R.string.apk_downloading_percent, pct)
            } else {
                ui.bar.isIndeterminate = true
                val mb = String.format(Locale.US, "%.1f", downloaded / (1024.0 * 1024.0))
                ui.message.text = activity.getString(R.string.apk_downloading_mb, mb)
            }
        }
    }

    private fun updateStage(activity: AppCompatActivity, ui: ProgressUi, text: String) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !ui.dialog.isShowing) return@runOnUiThread
            ui.bar.isIndeterminate = true
            ui.message.text = text
        }
    }
}

class ApkInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ApkInstaller.ACTION_INSTALL_STATUS) return
        AppStrings.init(context)
        val locCtx = AppSettingsStore.localizedContext(context)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(
            PackageInstaller.EXTRA_SESSION_ID,
            intent.getIntExtra(ApkInstaller.EXTRA_SESSION_ID, -1),
        )
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                } ?: return
                val activity = ApkInstaller.getForegroundActivity()
                if (activity != null) {
                    runCatching { activity.startActivity(confirmIntent) }
                        .onFailure { ApkInstaller.showInstallNotification(context, sessionId, confirmIntent) }
                } else {
                    ApkInstaller.showInstallNotification(context, sessionId, confirmIntent)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                ApkInstaller.cancelInstallNotification(context, sessionId)
                ApkInstaller.showToast(context, locCtx.getString(R.string.apk_install_complete))
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                ApkInstaller.cancelInstallNotification(context, sessionId)
                abandonSession(context, sessionId)
                ApkInstaller.showToast(context, locCtx.getString(R.string.apk_install_aborted))
            }
            else -> {
                ApkInstaller.cancelInstallNotification(context, sessionId)
                abandonSession(context, sessionId)
                Log.e(ApkInstaller.TAG, "Install failed (status=$status): $statusMessage")
                val msg = locCtx.getString(when (status) {
                    PackageInstaller.STATUS_FAILURE_STORAGE -> R.string.apk_install_storage
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> R.string.apk_install_incompatible
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> R.string.apk_install_conflict
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> R.string.apk_install_blocked
                    else -> R.string.apk_install_failed
                })
                ApkInstaller.showToast(context, msg)
            }
        }
    }

    private fun abandonSession(context: Context, sessionId: Int) {
        if (sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }
}
