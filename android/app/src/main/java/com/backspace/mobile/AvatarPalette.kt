package com.backspace.mobile

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

internal object AvatarPalette {
    data class Entry(
        val key: String,
        val from: Int,
        val to: Int,
        val glow: Int,
    )

    val ENTRIES: List<Entry> = listOf(
        Entry("mint", Color.parseColor("#059669"), Color.parseColor("#10B981"), Color.parseColor("#10B981")),
        Entry("sky", Color.parseColor("#3B82F6"), Color.parseColor("#6366F1"), Color.parseColor("#6366F1")),
        Entry("lavender", Color.parseColor("#A78BFA"), Color.parseColor("#C084FC"), Color.parseColor("#C084FC")),
        Entry("coral", Color.parseColor("#F97316"), Color.parseColor("#EF4444"), Color.parseColor("#F97316")),
        Entry("rose", Color.parseColor("#F43F5E"), Color.parseColor("#EC4899"), Color.parseColor("#EC4899")),
        Entry("teal", Color.parseColor("#14B8A6"), Color.parseColor("#06B6D4"), Color.parseColor("#06B6D4")),
        Entry("amber", Color.parseColor("#F59E0B"), Color.parseColor("#EAB308"), Color.parseColor("#F59E0B")),
    )

    private val BY_KEY: Map<String, Entry> = ENTRIES.associateBy { it.key }

    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed in BY_KEY) trimmed else null
    }

    fun resolve(id: String? = null, name: String? = null, avatarColor: String? = null): Entry {
        normalize(avatarColor)?.let { key -> BY_KEY[key]?.let { return it } }
        val seed = id?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() } ?: "unknown"
        val index = (djb2(seed) % ENTRIES.size.toUInt()).toInt()
        return ENTRIES[index]
    }

    fun avatarDrawable(
        entry: Entry,
        cornerRadiusPx: Float,
        strokePx: Int = 0,
        strokeColor: Int = Color.TRANSPARENT,
        oval: Boolean = false,
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(entry.from, entry.to),
    ).apply {
        shape = if (oval) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
        if (!oval) cornerRadius = cornerRadiusPx
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }

    fun bannerFallbackDrawable(entry: Entry, topCornerRadiusPx: Float = 0f): GradientDrawable {
        val base = Color.parseColor("#1A1A23")
        val fromMuted = blendOver(entry.from, base, 0.58f)
        val toMuted = blendOver(entry.to, base, 0.58f)
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(fromMuted, toMuted),
        ).apply {
            if (topCornerRadiusPx > 0f) {
                cornerRadii = floatArrayOf(
                    topCornerRadiusPx, topCornerRadiusPx,
                    topCornerRadiusPx, topCornerRadiusPx,
                    0f, 0f, 0f, 0f,
                )
            }
        }
    }

    internal fun djb2(str: String): UInt {
        var hash = 5381u
        for (i in str.indices) {
            hash = ((hash shl 5) + hash + str[i].code.toUInt())
        }
        return hash
    }

    private fun blendOver(fg: Int, bg: Int, alpha: Float): Int {
        val a = alpha.coerceIn(0f, 1f)
        val inv = 1f - a
        val r = (Color.red(fg) * a + Color.red(bg) * inv).toInt().coerceIn(0, 255)
        val g = (Color.green(fg) * a + Color.green(bg) * inv).toInt().coerceIn(0, 255)
        val b = (Color.blue(fg) * a + Color.blue(bg) * inv).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
