package com.backspace.mobile

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Test

class ApkInstallFailureTest {
    private val aborted = ApkInstallFailure(PackageInstaller.STATUS_FAILURE_ABORTED)

    @Test
    fun verificationErrorsAreDistinctEvenWhenAndroidOnlyReportsAborted() {
        assertEquals(R.string.apk_verification_timeout, aborted.copy(legacyStatus = -21).reason())
        assertEquals(R.string.apk_verification_failed, aborted.copy(legacyStatus = -22).reason())
        assertEquals(
            R.string.apk_verification_timeout,
            aborted.copy(statusMessage = "INSTALL_FAILED_VERIFICATION_TIMEOUT: timeout").reason(),
        )
        assertEquals(
            R.string.apk_verification_failed,
            aborted.copy(statusMessage = "INSTALL_FAILED_VERIFICATION_FAILURE").reason(),
        )
    }

    @Test
    fun explicitRefusalAndAbandonedSessionAreDifferent() {
        assertEquals(
            R.string.apk_install_permission_declined,
            aborted.copy(statusMessage = "INSTALL_FAILED_ABORTED: User rejected permissions").reason(),
        )
        assertEquals(
            R.string.apk_install_session_abandoned,
            aborted.copy(statusMessage = "INSTALL_FAILED_ABORTED: Session was abandoned").reason(),
        )
    }

    @Test
    fun missingDetailsDoNotImplyUserCancellationOrPolicyBlocking() {
        for (message in listOf(null, "  ", "INSTALL_FAILED_ABORTED", "INSTALL_FAILED_ABORTED: ")) {
            assertEquals(
                R.string.apk_install_aborted_unknown,
                aborted.copy(legacyStatus = -115, statusMessage = message).reason(),
            )
        }
        assertEquals(
            R.string.apk_install_aborted,
            aborted.copy(statusMessage = "INSTALL_FAILED_ABORTED: OEM-specific reason").reason(),
        )
    }

    @Test
    fun explicitDeveloperVerificationCodeTakesPriorityOverGenericVerifierError() {
        val failed = aborted.copy(legacyStatus = -22)
        assertEquals(R.string.apk_developer_verification_network, failed.copy(developerVerification = 1).reason())
        assertEquals(R.string.apk_developer_verification_blocked, failed.copy(developerVerification = 2).reason())
        assertEquals(R.string.apk_developer_verification_failed, failed.copy(developerVerification = 0).reason())
    }

    @Test
    fun otherInstallFailuresKeepTheirOwnExplanations() {
        val reasons = mapOf(
            PackageInstaller.STATUS_FAILURE_BLOCKED to R.string.apk_install_blocked,
            PackageInstaller.STATUS_FAILURE_STORAGE to R.string.apk_install_storage,
            PackageInstaller.STATUS_FAILURE_CONFLICT to R.string.apk_install_conflict,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE to R.string.apk_install_incompatible,
            PackageInstaller.STATUS_FAILURE_TIMEOUT to R.string.apk_install_timeout,
            PackageInstaller.STATUS_FAILURE_INVALID to R.string.apk_install_invalid,
            PackageInstaller.STATUS_FAILURE to R.string.apk_install_failed,
        )
        for ((status, expected) in reasons) assertEquals(expected, ApkInstallFailure(status).reason())
    }
}
