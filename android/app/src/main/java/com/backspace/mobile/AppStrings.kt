package com.backspace.mobile

import android.content.Context
import androidx.annotation.StringRes
import com.backspace.mobile.data.AppSettingsStore

internal object AppStrings {
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun localizedContext(context: Context): Context = AppSettingsStore.localizedContext(context)

    fun get(@StringRes resId: Int, vararg args: Any): String {
        val ctx = appContext ?: return ""
        val localized = AppSettingsStore.localizedContext(ctx)
        return if (args.isEmpty()) localized.getString(resId) else localized.getString(resId, *args)
    }
}
