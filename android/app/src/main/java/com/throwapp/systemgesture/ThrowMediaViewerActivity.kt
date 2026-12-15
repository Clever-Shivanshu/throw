package com.throwapp.systemgesture

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class ThrowMediaViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_MIME = "extra_mime"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_SENDER = "extra_sender"

        @Volatile
        var activeViewerUri: String = ""
            private set
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var targetUriStr: String = ""
    private var targetMime: String = "*/*"
    private var targetName: String = "Received Media"

    private var imageView: ImageView? = null
    private var videoView: VideoView? = null
    private var videoControlsBar: LinearLayout? = null
    private var videoPlayBtn: Button? = null
    private var videoSeekBar: SeekBar? = null
    private var videoTimeText: TextView? = null
    private var mediaPlayerRef: MediaPlayer? = null
    private var isVideoPlaying: Boolean = false
    private var isSeeking: Boolean = false

    private var pdfContainer: LinearLayout? = null
    private var pdfImageView: ImageView? = null
    private var pdfPageText: TextView? = null
    private var pdfPrevBtn: Button? = null
    private var pdfNextBtn: Button? = null
    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var currentPdfPage: Int = 0
    private var totalPdfPages: Int = 0
    private var currentPdfBitmap: Bitmap? = null

    private val videoTickRunnable = object : Runnable {
        override fun run() {
            val vv = videoView
            if (vv != null && isVideoPlaying && !isSeeking) {
                try {
                    val pos = vv.currentPosition
                    val dur = max(1, vv.duration)
                    videoSeekBar?.max = dur
                    videoSeekBar?.progress = pos
                    videoTimeText?.text =
                        "${MediaPreviewHelper.formatDurationShort(pos.toLong())} / ${MediaPreviewHelper.formatDurationShort(dur.toLong())}"
                } catch (_: Exception) {}
            }
            if (isVideoPlaying) {
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    private var isDarkMode: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        isDarkMode = GestureSharePrefs.isDarkThemePreferred(this)
        val bgHex = if (isDarkMode) "#080506" else "#F7F3F4"
        val glowHex = if (isDarkMode) "#D2122A" else "#F2263E"

        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor(glowHex)
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor(bgHex)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = !isDarkMode
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        targetUriStr = intent?.getStringExtra(EXTRA_URI) ?: ""
        targetMime = intent?.getStringExtra(EXTRA_MIME) ?: "*/*"
        targetName = intent?.getStringExtra(EXTRA_NAME) ?: "Received Media"
        val senderName = intent?.getStringExtra(EXTRA_SENDER) ?: ""
        activeViewerUri = targetUriStr

        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(bgHex))
            alpha = 0f
        }
        val glowView = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(210),
                Gravity.TOP
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor(glowHex), Color.parseColor(bgHex))
            )
        }
        rootFrame.addView(glowView)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(root)

        // Top Bar over crimson atmospheric glow
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(40), dp(16), dp(12))
            translationY = -dp(18).toFloat()
            alpha = 0f
        }

        val closeBtn = pillButton("Close", filled = false, onDarkHeader = true) {
            finish()
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, dp(12), 0)
        }
        val titleView = TextView(this).apply {
            text = targetName
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val subView = TextView(this).apply {
            text = if (senderName.isNotBlank()) "Received from $senderName" else "Saved to Downloads/THROW"
            setTextColor(Color.parseColor("#E6FFFFFF"))
            textSize = 11f
            maxLines = 1
        }
        titleCol.addView(titleView)
        titleCol.addView(subView)

        val externalBtn = pillButton("Open App", filled = true, onDarkHeader = true) {
            openExternally()
        }
        topBar.addView(closeBtn)
        topBar.addView(titleCol)
        topBar.addView(externalBtn)
        root.addView(topBar)

        // Stage Container
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setPadding(dp(14), dp(6), dp(14), dp(14))
            scaleX = 0.94f
            scaleY = 0.94f
            alpha = 0f
        }
        root.addView(stage)

        val isPdf = targetMime.equals("application/pdf", ignoreCase = true) ||
            targetName.endsWith(".pdf", ignoreCase = true)
        val isVideo = targetMime.startsWith("video/", ignoreCase = true)

        when {
            isPdf -> setupPdfViewer(stage)
            isVideo -> setupVideoViewer(stage)
            else -> setupImageViewer(stage)
        }

        setContentView(rootFrame)
        rootFrame.animate().alpha(1f).setDuration(220L).start()
        topBar.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        stage.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setStartDelay(50L)
            .setDuration(320L)
            .setInterpolator(OvershootInterpolator(1.04f))
            .start()
    }

    override fun onResume() {
        super.onResume()
        activeViewerUri = targetUriStr
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeViewerUri == targetUriStr) {
            activeViewerUri = ""
        }
        mainHandler.removeCallbacksAndMessages(null)
        try { videoView?.stopPlayback() } catch (_: Exception) {}
        try { pdfRenderer?.close() } catch (_: Exception) {}
        try { pdfPfd?.close() } catch (_: Exception) {}
        currentPdfBitmap?.let { if (!it.isRecycled) it.recycle() }
        ioExecutor.shutdownNow()
    }

    private fun setupImageViewer(stage: FrameLayout) {
        val iv = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        stage.addView(iv)
        imageView = iv

        val uri = Uri.parse(targetUriStr)
        ioExecutor.execute {
            val bmp = decodeFullOrientedImage(uri)
            mainHandler.post {
                if (bmp != null) {
                    iv.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun setupVideoViewer(stage: FrameLayout) {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val videoBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val vv = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        videoBox.addView(vv)
        wrapper.addView(videoBox)
        videoView = vv

        val surfaceColor = Color.parseColor(if (isDarkMode) "#151012" else "#FFFFFF")
        val borderColor = Color.parseColor(if (isDarkMode) "#281E21" else "#E9DFE1")
        val mutedColor = Color.parseColor(if (isDarkMode) "#B5A1A6" else "#665458")

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(16))
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), borderColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }

        val seek = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(Color.parseColor("#F2263E"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#F2263E"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        videoSeekBar = seek
        controls.addView(seek)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), 0)
        }
        val playBtn = pillButton("Play", filled = true) {
            toggleVideoPlay()
        }
        videoPlayBtn = playBtn
        val timeTv = TextView(this).apply {
            text = "Paused · Tap Play"
            setTextColor(mutedColor)
            textSize = 12f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        videoTimeText = timeTv

        row.addView(playBtn)
        row.addView(timeTv)
        controls.addView(row)
        wrapper.addView(controls)
        videoControlsBar = controls
        stage.addView(wrapper)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    try { vv.seekTo(progress) } catch (_: Exception) {}
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { isSeeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) { isSeeking = false }
        })

        vv.setVideoURI(Uri.parse(targetUriStr))
        vv.setOnPreparedListener { mp ->
            mediaPlayerRef = mp
            val dur = max(1, mp.duration)
            seek.max = dur
            // Show frame 1 paused without auto-playing audio (spec requirement)
            try {
                vv.seekTo(100)
                vv.pause()
            } catch (_: Exception) {}
            isVideoPlaying = false
            playBtn.text = "Play"
            timeTv.text = "0:00 / ${MediaPreviewHelper.formatDurationShort(dur.toLong())}"
        }
        vv.setOnCompletionListener {
            isVideoPlaying = false
            playBtn.text = "Replay"
            mainHandler.removeCallbacks(videoTickRunnable)
        }
    }

    private fun toggleVideoPlay() {
        val vv = videoView ?: return
        if (isVideoPlaying) {
            vv.pause()
            isVideoPlaying = false
            videoPlayBtn?.text = "Play"
            mainHandler.removeCallbacks(videoTickRunnable)
        } else {
            vv.start()
            isVideoPlaying = true
            videoPlayBtn?.text = "Pause"
            mainHandler.post(videoTickRunnable)
        }
    }

    private fun setupPdfViewer(stage: FrameLayout) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val surfaceColor = Color.parseColor(if (isDarkMode) "#151012" else "#FFFFFF")
        val borderColor = Color.parseColor(if (isDarkMode) "#281E21" else "#E9DFE1")
        val inkColor = Color.parseColor(if (isDarkMode) "#FFFFFF" else "#140B0D")

        val pageCard = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), borderColor)
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val iv = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        pageCard.addView(iv)
        pdfImageView = iv
        box.addView(pageCard)

        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(14))
        }
        val prevBtn = pillButton("Prev", filled = false) {
            if (currentPdfPage > 0) renderPdfPage(currentPdfPage - 1)
        }
        val pageLabel = TextView(this).apply {
            text = "Loading PDF..."
            setTextColor(inkColor)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nextBtn = pillButton("Next", filled = true) {
            if (currentPdfPage + 1 < totalPdfPages) renderPdfPage(currentPdfPage + 1)
        }
        pdfPrevBtn = prevBtn
        pdfPageText = pageLabel
        pdfNextBtn = nextBtn
        navBar.addView(prevBtn)
        navBar.addView(pageLabel)
        navBar.addView(nextBtn)
        box.addView(navBar)

        pdfContainer = box
        stage.addView(box)

        ioExecutor.execute {
            try {
                val pfd = contentResolver.openFileDescriptor(Uri.parse(targetUriStr), "r")
                if (pfd != null) {
                    val renderer = PdfRenderer(pfd)
                    pdfPfd = pfd
                    pdfRenderer = renderer
                    totalPdfPages = renderer.pageCount
                    renderPdfPageInternal(0)
                } else {
                    mainHandler.post { pageLabel.text = "Unable to open PDF" }
                }
            } catch (e: Exception) {
                mainHandler.post { pageLabel.text = "PDF render error: ${e.message}" }
            }
        }
    }

    private fun renderPdfPage(pageIndex: Int) {
        ioExecutor.execute {
            renderPdfPageInternal(pageIndex)
        }
    }

    private fun renderPdfPageInternal(pageIndex: Int) {
        val renderer = pdfRenderer ?: return
        if (pageIndex < 0 || pageIndex >= renderer.pageCount) return
        try {
            renderer.openPage(pageIndex).use { page ->
                val targetW = max(720, resources.displayMetrics.widthPixels - dp(48))
                val scale = targetW.toFloat() / max(1, page.width).toFloat()
                val outW = (page.width * scale).roundToInt().coerceAtLeast(100)
                val outH = (page.height * scale).roundToInt().coerceAtLeast(100)
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                mainHandler.post {
                    val prevBmp = currentPdfBitmap
                    currentPdfBitmap = bmp
                    currentPdfPage = pageIndex
                    pdfImageView?.apply {
                        alpha = 0.25f
                        setImageBitmap(bmp)
                        animate().alpha(1f).setDuration(180L).start()
                    }
                    if (prevBmp != null && !prevBmp.isRecycled) prevBmp.recycle()
                    pdfPageText?.text = "Page ${pageIndex + 1} of $totalPdfPages"
                    pdfPrevBtn?.alpha = if (pageIndex > 0) 1f else 0.4f
                    pdfNextBtn?.alpha = if (pageIndex + 1 < totalPdfPages) 1f else 0.4f
                }
            }
        } catch (_: Exception) {}
    }

    private fun decodeFullOrientedImage(uri: Uri): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val maxDim = max(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels).coerceAtMost(2048)
            var sample = 1
            while ((bounds.outWidth / sample) > maxDim || (bounds.outHeight / sample) > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null
            val rot = MediaPreviewHelper.readExifRotationDegrees(this, uri)
            if (rot == 0) return raw
            val m = Matrix().apply { postRotate(rot.toFloat()) }
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (rotated !== raw) raw.recycle()
            rotated
        } catch (_: Exception) {
            null
        }
    }

    private fun openExternally() {
        try {
            val uri = Uri.parse(targetUriStr)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, targetMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun pillButton(
        label: String,
        filled: Boolean,
        onDarkHeader: Boolean = false,
        onClick: () -> Unit
    ): Button {
        val textColor = when {
            filled -> Color.WHITE
            onDarkHeader -> Color.WHITE
            isDarkMode -> Color.WHITE
            else -> Color.parseColor("#140B0D")
        }
        val bgColor = when {
            filled -> Color.parseColor("#F2263E")
            onDarkHeader -> Color.parseColor("#30FFFFFF")
            isDarkMode -> Color.parseColor("#241B1E")
            else -> Color.parseColor("#FFFFFF")
        }
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(999).toFloat()
                if (!filled && !onDarkHeader && !isDarkMode) {
                    setStroke(dp(1), Color.parseColor("#E9DFE1"))
                }
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
