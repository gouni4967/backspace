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
        val initialUrl = downloadUrl.toHttpUrlOrNull()
        if (initialUrl == null || !isAllowedInitialUrl(initialUrl) || versionCode <= 0) {
            showToast(activity, "유효하지 않은 업데이트 정보입니다.")
            return
        }
        if (!activity.packageManager.canRequestPackageInstalls()) {
            showToast(activity, "출처를 알 수 없는 앱 설치 권한을 허용한 뒤 다시 눌러 주세요.")
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            runCatching { activity.startActivity(intent) }.onFailure {
                runCatching { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }
            return
        }
        val appContext = activity.applicationContext
        val installed = getInstalledPackageInfo(appContext)
        if (installed != null && versionCode.toLong() <= installed.versionCodeCompat()) {
            showToast(activity, "이미 최신 버전입니다.")
            return
        }
        if (!inProgress.compareAndSet(false, true)) {
            showToast(activity, "이미 업데이트를 진행 중입니다.")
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
                        downloadApk(initialUrl, apkFile) { downloaded, total ->
                            updateProgress(activity, ui, downloaded, total)
                        }
                        updateStage(activity, ui, "업데이트 검증 중...")
                        validateApk(appContext, apkFile, versionCode)
                        updateStage(activity, ui, "설치 준비 중...")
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
                    val msg = (t as? SecurityException)?.message ?: "업데이트에 실패했습니다. 잠시 후 다시 시도해 주세요."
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
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            showToast(appContext, "설치 확인을 위해 앱으로 돌아와 다시 시도해 주세요.")
            return
        }
        if (!manager.areNotificationsEnabled()) {
            showToast(appContext, "알림이 꺼져 있습니다. 앱으로 돌아와 다시 시도해 주세요.")
            return
        }
        manager.createNotificationChannel(
            NotificationChannel(NOTIFICATION_CHANNEL_ID, "앱 업데이트", NotificationManager.IMPORTANCE_HIGH),
        )
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            sessionId,
            Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("앱 업데이트 설치")
            .setContentText("눌러서 업데이트 설치를 계속하세요.")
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
                    throw CancellationException("다운로드 취소").apply { initCause(e) }
                }
                throw e
            }
            if (response.code in REDIRECT_CODES) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                    throw IOException("리다이렉트 처리에 실패했습니다.")
                }
                val nextUrl = currentUrl.resolve(location) ?: throw IOException("잘못된 리다이렉트 URL입니다.")
                if (!isAllowedRedirectUrl(nextUrl)) throw SecurityException("허용되지 않은 다운로드 경로입니다.")
                currentUrl = nextUrl
                redirects++
                continue
            }
            response.use { finalResponse ->
                if (!finalResponse.isSuccessful) throw IOException("HTTP ${finalResponse.code}")
                val body = finalResponse.body ?: throw IOException("빈 응답입니다.")
                val total = body.contentLength()
                if (total > MAX_APK_BYTES) throw IOException("APK 크기가 허용 한도를 초과했습니다.")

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
                            if (readTotal > MAX_APK_BYTES) throw IOException("APK 크기가 허용 한도를 초과했습니다.")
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
                    throw IOException("다운로드가 불완전합니다.")
                }
                onProgress(readTotal, total)
            }
            return
        }
    }

    private fun validateApk(context: Context, apkFile: File, expectedVersionCode: Int) {
        val installed = getInstalledPackageInfo(context) ?: throw IOException("설치된 앱 정보를 확인할 수 없습니다.")
        val archive = getArchivePackageInfo(context, apkFile.absolutePath) ?: throw IOException("APK를 분석할 수 없습니다.")
        if (archive.packageName != context.packageName) throw SecurityException("앱 패키지 ID가 일치하지 않습니다.")
        val candidateVersion = archive.versionCodeCompat()
        if (candidateVersion != expectedVersionCode.toLong() || candidateVersion <= installed.versionCodeCompat()) {
            throw SecurityException("APK 버전이 요청된 업데이트 버전과 일치하지 않습니다.")
        }
        val installedDigests = installed.signingCertDigests()
        if (installedDigests.isEmpty() || archive.signingCertDigests() != installedDigests) {
            throw SecurityException("APK 서명 인증서가 일치하지 않습니다.")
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
        val msg = TextView(activity).apply { text = "업데이트 다운로드 중..." }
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
            .setTitle("앱 업데이트")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("취소") { _, _ -> onCancel() }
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
                ui.message.text = "업데이트 다운로드 중... ($pct%)"
            } else {
                ui.bar.isIndeterminate = true
                ui.message.text = String.format(Locale.US, "업데이트 다운로드 중... (%.1f MB)", downloaded / (1024.0 * 1024.0))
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
                ApkInstaller.showToast(context, "업데이트가 완료되었습니다.")
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                ApkInstaller.cancelInstallNotification(context, sessionId)
                abandonSession(context, sessionId)
                ApkInstaller.showToast(context, "업데이트 설치가 취소되었습니다.")
            }
            else -> {
                ApkInstaller.cancelInstallNotification(context, sessionId)
                abandonSession(context, sessionId)
                Log.e(ApkInstaller.TAG, "Install failed (status=$status): $statusMessage")
                val msg = when (status) {
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "저장 공간이 부족하여 업데이트를 설치할 수 없습니다."
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "이 기기와 호환되지 않는 업데이트입니다."
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "기존 앱과 충돌하여 업데이트를 설치할 수 없습니다."
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "기기 정책에 의해 업데이트 설치가 차단되었습니다."
                    else -> "업데이트 설치에 실패했습니다."
                }
                ApkInstaller.showToast(context, msg)
            }
        }
    }

    private fun abandonSession(context: Context, sessionId: Int) {
        if (sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }
}
