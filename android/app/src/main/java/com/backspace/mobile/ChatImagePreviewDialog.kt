package com.backspace.mobile

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class ChatImagePreviewDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val title: String,
    private val sizeBytes: Long,
    private val initialThumbnail: Bitmap?,
    private val loadFullImage: suspend () -> Bitmap?,
    private val onDownload: () -> Unit,
    private val onDismissed: () -> Unit,
) {
    private val density = context.resources.displayMetrics.density
    private val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private var loadJob: Job? = null
    private var hasDisplayedImage = false

    private val imageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        adjustViewBounds = false
        contentDescription = title
        isClickable = false
    }

    private val loadingPill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = box(0xCC1E1E2A.toInt(), 999f, 0xFF3E3A58.toInt())
        setPadding(dp(12), dp(8), dp(14), dp(8))
        addView(
            ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(0xFFC4B5FD.toInt())
            },
            LinearLayout.LayoutParams(dp(18), dp(18)),
        )
        addView(
            label(context.getString(R.string.chat_image_loading), 12.5f, 0xFFEFEFEF.toInt()).apply {
                setPadding(dp(8), 0, 0, 0)
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        visibility = View.GONE
    }

    private val errorCard = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = box(0xFF1F1F2B.toInt(), 16f, 0xFF3A3552.toInt())
        setPadding(dp(18), dp(16), dp(18), dp(16))
        isClickable = true
        visibility = View.GONE

        addView(
            label(context.getString(R.string.chat_image_load_failed), 14f, 0xFFEFEFEF.toInt(), true).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(
                actionButton(context.getString(R.string.common_retry), 0xFF2B2B3A.toInt(), 0xFF453C6B.toInt()) {
                    startLoad()
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            addView(
                actionButton(context.getString(R.string.chat_image_download), 0xFF7C6CF6.toInt(), 0xFF9385FA.toInt()) {
                    onDownload()
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) },
            )
        }
        addView(actions, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
    }

    val isShowing: Boolean get() = dialog.isShowing

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)

        val sizeLabel = ChatAttachmentDraftPolicy.formatFileSize(sizeBytes)
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                label(title, 15f, 0xFFEFEFEF.toInt(), true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            if (sizeLabel.isNotEmpty()) {
                addView(
                    label(sizeLabel, 11.5f, 0xFFA0A0AA.toInt()).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) },
                )
            }
        }

        val downloadBtn = actionButton(
            text = context.getString(R.string.chat_image_download),
            fill = 0xFF282838.toInt(),
            stroke = 0xFF453C6B.toInt(),
        ) {
            onDownload()
        }.apply {
            contentDescription = context.getString(R.string.chat_image_download_desc, title)
        }

        val closeBtn = actionButton(
            text = "×",
            fill = 0xFF282838.toInt(),
            stroke = 0xFF453C6B.toInt(),
        ) {
            dismiss()
        }.apply {
            textSize = 18f
            minWidth = dp(40)
            minimumWidth = dp(40)
            contentDescription = context.getString(R.string.common_close)
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xD912121B.toInt())
            setPadding(dp(14), dp(12), dp(12), dp(12))
            isClickable = true
            addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            addView(downloadBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(closeBtn, LinearLayout.LayoutParams(-2, -2))
        }

        val stage = FrameLayout(context).apply {
            setPadding(dp(12), dp(12), dp(12), dp(16))
            isClickable = true
            setOnClickListener { dismiss() }
            addView(imageView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(loadingPill, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(errorCard, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEE0B0B11.toInt())
            addView(topBar, LinearLayout.LayoutParams(-1, -2))
            addView(View(context).apply { setBackgroundColor(0xFF2A2738.toInt()) }, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))
            addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        dialog.setOnDismissListener {
            loadJob?.cancel()
            loadJob = null
            onDismissed()
        }

        if (initialThumbnail != null) {
            imageView.setImageBitmap(initialThumbnail)
            hasDisplayedImage = true
        }
    }

    fun show() {
        if (dialog.isShowing) return
        dialog.show()
        startLoad()
    }

    fun dismiss() {
        loadJob?.cancel()
        loadJob = null
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    private fun startLoad() {
        loadJob?.cancel()
        errorCard.visibility = View.GONE
        loadingPill.visibility = View.VISIBLE
        loadJob = scope.launch {
            val loaded = try {
                loadFullImage()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!dialog.isShowing) return@launch
            loadingPill.visibility = View.GONE
            if (loaded != null) {
                imageView.setImageBitmap(loaded)
                hasDisplayedImage = true
                errorCard.visibility = View.GONE
            } else if (!hasDisplayedImage) {
                errorCard.visibility = View.VISIBLE
            }
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun box(fill: Int, radiusDp: Float, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * density
        if (stroke != 0) setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false): TextView = TextView(context).apply {
        this.text = text
        textSize = sp
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun actionButton(text: String, fill: Int, stroke: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xFFEFEFEF.toInt())
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(38)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            box(fill, 10f, stroke),
            box(Color.WHITE, 10f),
        )
        isClickable = true
        isFocusable = true
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: android.view.accessibility.AccessibilityNodeInfo,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        setOnClickListener { onClick() }
    }
}
