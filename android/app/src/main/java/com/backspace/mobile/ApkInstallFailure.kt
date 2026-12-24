package com.backspace.mobile

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.annotation.StringRes

internal data class ApkInstallFailure(
    val status: Int,
    val legacyStatus: Int? = null,
    val statusMessage: String? = null,
    val otherPackage: String? = null,
    val developerVerification: Int? = null,
) {
    // Android maps both verifier errors and an abandoned session to STATUS_FAILURE_ABORTED.
    @StringRes
    fun reason(): Int {
        if (developerVerification != null) {
            return when (developerVerification) {
                1 -> R.string.apk_developer_verification_network
                2 -> R.string.apk_developer_verification_blocked
                else -> R.string.apk_developer_verification_failed
            }
        }
        val message = statusMessage.orEmpty().trim()
        val code = message.substringBefore(':').trim()
        return when {
            legacyStatus == -21 || code == "INSTALL_FAILED_VERIFICATION_TIMEOUT" ->
                R.string.apk_verification_timeout
            legacyStatus == -22 || code == "INSTALL_FAILED_VERIFICATION_FAILURE" ->
                R.string.apk_verification_failed
            status == PackageInstaller.STATUS_FAILURE_ABORTED -> {
                val detail = message.removePrefix("INSTALL_FAILED_ABORTED").removePrefix(":").trim()
                when {
                    detail.isEmpty() -> R.string.apk_install_aborted_unknown
                    detail.equals("User rejected permissions", ignoreCase = true) ->
                        R.string.apk_install_permission_declined
                    detail.startsWith("Session was abandoned", ignoreCase = true) ->
                        R.string.apk_install_session_abandoned
                    else -> R.string.apk_install_aborted
                }
            }
            status == PackageInstaller.STATUS_FAILURE_STORAGE -> R.string.apk_install_storage
            status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> R.string.apk_install_incompatible
            status == PackageInstaller.STATUS_FAILURE_CONFLICT -> R.string.apk_install_conflict
            status == PackageInstaller.STATUS_FAILURE_BLOCKED -> R.string.apk_install_blocked
            status == PackageInstaller.STATUS_FAILURE_INVALID -> R.string.apk_install_invalid
            status == PackageInstaller.STATUS_FAILURE_TIMEOUT -> R.string.apk_install_timeout
            else -> R.string.apk_install_failed
        }
    }

    fun describe(context: Context): String = buildString {
        append(context.getString(reason()))
        statusMessage?.takeIf { it.isNotBlank() }?.let {
            append("\n\n").append(context.getString(R.string.apk_install_system_detail, it))
        }
        append("\n\n").append(context.getString(R.string.apk_install_status, status))
        legacyStatus?.let { append("\n").append(context.getString(R.string.apk_install_legacy, it)) }
        developerVerification?.let { append("\n").append(context.getString(R.string.apk_developer_status, it)) }
        otherPackage?.takeIf { it.isNotBlank() }?.let {
            append("\n").append(context.getString(R.string.apk_install_related_package, it))
        }
    }

    companion object {
        // Optional system extras. LEGACY_STATUS is hidden and developer verification is newer than compileSdk 35.
        private const val LEGACY_STATUS = "android.content.pm.extra.LEGACY_STATUS"
        private const val DEVELOPER_VERIFICATION = "android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON"

        fun from(intent: Intent, status: Int) = ApkInstallFailure(
            status = status,
            legacyStatus = intent.optionalCode(LEGACY_STATUS),
            statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.trim()?.take(2048),
            otherPackage = intent.getStringExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME)?.trim()?.take(255),
            developerVerification = intent.optionalCode(DEVELOPER_VERIFICATION),
        )

        private fun Intent.optionalCode(key: String): Int? =
            getIntExtra(key, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }
    }
}
