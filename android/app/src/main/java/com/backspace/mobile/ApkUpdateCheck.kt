package com.backspace.mobile

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONObject

data class ApkUpdateInfo(
    val versionCode: Int,
    val assetName: String,
    val downloadUrl: String,
)

object ApkUpdateCheck {
    private const val TAG = "ApkUpdateCheck"
    private const val REPO_OWNER = "gouni4967"
    private const val REPO_NAME = "backspace"
    private const val RELEASE_TAG = "android-latest"
    private const val RELEASE_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/tags/$RELEASE_TAG"
    private const val DOWNLOAD_URL_PREFIX =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$RELEASE_TAG/"
    private const val CONNECT_TIMEOUT_SECONDS = 5L
    private const val READ_TIMEOUT_SECONDS = 5L
    private const val WRITE_TIMEOUT_SECONDS = 5L
    private const val CALL_TIMEOUT_SECONDS = 8L
    private const val MAX_RESPONSE_BYTES = 1024L * 1024L

    private val ASSET_NAME_REGEX = Regex("^backspace-android-([1-9][0-9]*)\\.apk$")

    private val isChecking = AtomicBoolean(false)

    @Volatile
    private var dismissedVersionCode: Int? = null

    private var activeDialog: WeakReference<AlertDialog>? = null

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun checkForUpdate(
        activity: AppCompatActivity,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        activity.lifecycleScope.launch {
            if (!isChecking.compareAndSet(false, true)) return@launch
            try {
                val update = withContext(Dispatchers.IO) {
                    fetchLatestUpdate(currentVersionCode)
                } ?: return@launch

                if (dismissedVersionCode == update.versionCode) return@launch
                if (activity.isFinishing || activity.isDestroyed) return@launch

                showUpdateDialog(activity, update, currentVersionCode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "APK update check failed", e)
            } finally {
                isChecking.set(false)
            }
        }
    }

    internal fun fetchLatestUpdate(
        currentVersionCode: Int,
        client: OkHttpClient = httpClient,
    ): ApkUpdateInfo? {
        val request = Request.Builder()
            .url(RELEASE_API_URL)
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "backspace-android")
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code != 200) return null
            val body = response.body ?: return null
            val payload = readBodyBounded(body) ?: return null
            return parseReleaseUpdate(payload, currentVersionCode)
        }
    }

    internal fun parseReleaseUpdate(
        releaseJson: String,
        currentVersionCode: Int,
    ): ApkUpdateInfo? {
        if (currentVersionCode < 0) return null

        val release = JSONObject(releaseJson)
        if (release.opt("draft") != false) return null
        if (release.opt("prerelease") != false) return null
        if (release.opt("tag_name") != RELEASE_TAG) return null

        val assets = release.optJSONArray("assets") ?: return null
        var best: ApkUpdateInfo? = null

        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val state = asset.opt("state") as? String
            if (state != null && state != "uploaded") continue

            val assetName = asset.opt("name") as? String ?: continue
            val match = ASSET_NAME_REGEX.matchEntire(assetName) ?: continue
            val versionCode = match.groupValues[1].toIntOrNull() ?: continue
            if (versionCode <= currentVersionCode) continue

            val downloadUrl = asset.opt("browser_download_url") as? String ?: continue
            if (!isValidDownloadUrl(downloadUrl, assetName)) continue

            if (best == null || versionCode > best.versionCode) {
                best = ApkUpdateInfo(
                    versionCode = versionCode,
                    assetName = assetName,
                    downloadUrl = downloadUrl,
                )
            }
        }

        return best
    }

    internal fun isValidDownloadUrl(downloadUrl: String, assetName: String): Boolean {
        if (!ASSET_NAME_REGEX.matches(assetName)) return false
        return downloadUrl == "$DOWNLOAD_URL_PREFIX$assetName"
    }

    private fun readBodyBounded(body: ResponseBody): String? {
        val contentLength = body.contentLength()
        if (contentLength > MAX_RESPONSE_BYTES) return null

        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var totalRead = 0L

        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                totalRead += read
                if (totalRead > MAX_RESPONSE_BYTES) return null
                bytes.write(buffer, 0, read)
            }
        }

        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun showUpdateDialog(
        activity: AppCompatActivity,
        update: ApkUpdateInfo,
        currentVersionCode: Int,
    ) {
        if (activeDialog?.get()?.isShowing == true) return

        val dialog = AlertDialog.Builder(activity)
            .setTitle("새 버전 업데이트")
            .setMessage(
                "새 버전(빌드 ${update.versionCode}, 현재 $currentVersionCode)이 출시되었습니다.\n" +
                    "브라우저에서 APK를 다운로드해 업데이트하시겠습니까?",
            )
            .setPositiveButton("다운로드") { _, _ ->
                openDownloadInBrowser(activity, update)
            }
            .setNegativeButton("나중에") { _, _ ->
                dismissedVersionCode = update.versionCode
            }
            .setCancelable(true)
            .create()

        dialog.setOnCancelListener {
            dismissedVersionCode = update.versionCode
        }
        dialog.setOnDismissListener {
            if (activeDialog?.get() === dialog) {
                activeDialog = null
            }
        }

        dialog.show()
        activeDialog = WeakReference(dialog)
    }

    private fun openDownloadInBrowser(
        activity: AppCompatActivity,
        update: ApkUpdateInfo,
    ) {
        if (!isValidDownloadUrl(update.downloadUrl, update.assetName)) return

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(update.downloadUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No browser available to open APK download URL", e)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open APK download URL", e)
        }
    }
}

fun AppCompatActivity.checkForApkUpdate(
    currentVersionCode: Int = BuildConfig.VERSION_CODE,
) {
    ApkUpdateCheck.checkForUpdate(this, currentVersionCode)
}
