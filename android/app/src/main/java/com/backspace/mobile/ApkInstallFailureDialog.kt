package com.backspace.mobile

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf

class ApkInstallFailureDialog : AppCompatDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.apk_notif_channel_name)
            .setMessage(requireArguments().getString(MESSAGE))
            .setPositiveButton(R.string.common_close, null)
            .create()

    override fun onStart() {
        super.onStart()
        dialog?.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    companion object {
        private const val TAG = "apk_install_failure"
        private const val MESSAGE = "message"

        private fun pending(context: Context) = context.getSharedPreferences(TAG, Context.MODE_PRIVATE)

        // The Android installer may still cover MainActivity, or Android may have restarted the app.
        internal fun report(context: Context, message: String) {
            val activity = ApkInstaller.getForegroundActivity()
            if (activity != null && showMessage(activity, message)) return
            pending(context).edit().putString(MESSAGE, message).apply()
            ApkInstaller.showToast(context, context.getString(R.string.apk_install_return_for_details))
        }

        internal fun showPending(activity: AppCompatActivity) {
            val message = pending(activity).getString(MESSAGE, null) ?: return
            if (showMessage(activity, message)) clearPending(activity)
        }

        internal fun clearPending(context: Context) {
            pending(context).edit().remove(MESSAGE).apply()
        }

        internal fun hasFailure(activity: AppCompatActivity): Boolean =
            pending(activity).contains(MESSAGE) || activity.supportFragmentManager.findFragmentByTag(TAG) != null

        private fun showMessage(activity: AppCompatActivity, message: String): Boolean {
            val manager = activity.supportFragmentManager
            if (activity.isFinishing || activity.isDestroyed || manager.isStateSaved || manager.isDestroyed) return false
            if (manager.findFragmentByTag(TAG) != null) return false
            ApkInstallFailureDialog().apply {
                arguments = bundleOf(MESSAGE to message)
            }.showNow(manager, TAG)
            return true
        }
    }
}
