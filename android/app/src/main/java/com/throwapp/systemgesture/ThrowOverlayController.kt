package com.throwapp.systemgesture

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.throwapp.R
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class ThrowOverlayController(
    private val context: Context,
    private val onSelectCandidate: (DiscoveredReceiverCandidate) -> Unit,
    private val onCancelOrClose: () -> Unit
) {
    companion object {
        private const val COLOR_ACCENT = "#F2263E"
        private const val COLOR_ACCENT_DEEP = "#C8142B"
        private const val COLOR_ACCENT_SOFT = "#FF6376"
        private const val COLOR_ERROR = "#FF6376"

        // Dark palette (obsidian + crimson wash)
        private const val DARK_GLOW = "#EB9E0E20"
        private const val DARK_BG_SCRIM = "#ED080506"
        private const val DARK_CARD_BG = "#151012"
        private const val DARK_CARD_STROKE = "#3DFFFFFF"
        private const val DARK_INK = "#FFFFFF"
        private const val DARK_MUTED = "#B5A1A6"
        private const val DARK_TRACK = "#2EFFFFFF"

        // Light palette (pearl + crimson wash)
        private const val LIGHT_GLOW = "#F2D91830"
        private const val LIGHT_BG_SCRIM = "#F5F7F3F4"
        private const val LIGHT_CARD_BG = "#FFFFFF"
        private const val LIGHT_CARD_STROKE = "#E9DFE1"
        private const val LIGHT_INK = "#140B0D"
        private const val LIGHT_MUTED = "#665458"
        private const val LIGHT_TRACK = "#22140B0D"
    }

    private var overlayIsDark: Boolean = true
    private var pillIsDark: Boolean = true

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbExecutor = Executors.newSingleThreadExecutor()

    // Top compact Hand-Icon-Only circle badge during standby / starting
    private var handPillView: FrameLayout? = null
    private var handBadgeBg: GradientDrawable? = null
    private var handIconView: ImageView? = null
    private var lastHandGesture: String = ""
    private var lastPillCameraStatus: String = ""

    // Full-screen blurred transfer overlay
    private var overlayRoot: FrameLayout? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null
    private var topRoleEyebrow: TextView? = null
    private var topPeerTitle: TextView? = null
    private var closeBtn: Button? = null

    // Transfer / Waiting Stage
    private var transferStageBox: LinearLayout? = null
    private var haloRingView: CircularTransferHaloView? = null
    private var floatingCard: FrameLayout? = null
    private var cardThumbView: ImageView? = null
    private var cardCenterGlyph: View? = null
    private var cardTopBadge: TextView? = null
    private var cardBottomPill: TextView? = null
    private var cardTitleFallback: TextView? = null
    private var statusPrimaryText: TextView? = null
    private var statusSubText: TextView? = null
    private var candidatesContainer: LinearLayout? = null
    private var fallbackOpenBtn: Button? = null

    // Sender Completion Stage ("THROWN SUCCESSFULLY")
    private var senderSuccessBox: LinearLayout? = null
    private var senderSuccessBadge: FrameLayout? = null
    private var senderSuccessThumb: ImageView? = null
    private var senderSuccessTitle: TextView? = null
    private var senderSuccessRecipient: TextView? = null

    private var loadedThumbKey: String? = null
    private var lastVisualMode: String = ""
    private var autoFadeRunnable: Runnable? = null
    private var balVerifyRunnable: Runnable? = null

    @Volatile
    private var captureSuppressed: Boolean = false

    fun canDrawOverlay(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    fun setCaptureSuppression(suppressed: Boolean) {
        captureSuppressed = suppressed
        mainHandler.post {
            if (suppressed) {
                hideInternal()
            } else {
                showOrUpdate(GestureShareBus.currentState)
            }
        }
    }

    fun showOrUpdate(state: GestureShareUiState) {
        if (!canDrawOverlay()) return
        mainHandler.post {
            if (!state.serviceRunning || captureSuppressed) {
                hideInternal()
                return@post
            }
            if (state.sessionPhase == "standby") {
                hideFullOverlayInternal()
                val showPill = state.handDetected || state.cameraStatus == "starting"
                if (showPill) {
                    ensureHandPillAttached()
                    updateHandPill(state)
                } else {
                    hideHandPillInternal()
                }
            } else {
                hideHandPillInternal()
                ensureFullOverlayAttached()
                bindFullOverlay(state)
            }
        }
    }

    fun hide() {
        mainHandler.post { hideInternal() }
    }

    fun destroy() {
        hide()
        thumbExecutor.shutdownNow()
    }

    private fun hideInternal() {
        hideFullOverlayInternal()
        hideHandPillInternal()
    }

    // ------------------------------------------------------------------------
    // Standby Hand-Icon-Only Badge (Near-Black + Electric Purple)
    // ------------------------------------------------------------------------

    private fun hideHandPillInternal() {
        val pill = handPillView
        handPillView = null
        handBadgeBg = null
        handIconView = null
        lastHandGesture = ""
        lastPillCameraStatus = ""
        if (pill != null) {
            try { windowManager.removeViewImmediate(pill) } catch (_: Exception) {}
        }
    }

    private fun ensureHandPillAttached() {
        val isDark = GestureSharePrefs.isDarkThemePreferred(context)
        if (handPillView != null && pillIsDark == isDark) return
        if (handPillView != null && pillIsDark != isDark) {
            hideHandPillInternal()
        }
        pillIsDark = isDark
        val badgeSize = dp(48)
        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (isDark) "#EE151012" else "#FAFFFFFF"))
            setStroke(dp(2), Color.parseColor(COLOR_ACCENT))
        }
        val badge = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(badgeSize, badgeSize)
            background = circleBg
            elevation = dp(10).toFloat()
            scaleX = 0.72f
            scaleY = 0.72f
            alpha = 0f
        }
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_throw_hand_open)
            setColorFilter(Color.parseColor(if (isDark) DARK_INK else LIGHT_INK))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER)
        }
        badge.addView(icon)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            badgeSize,
            badgeSize,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(36)
        }

        try {
            windowManager.addView(badge, params)
            handPillView = badge
            handBadgeBg = circleBg
            handIconView = icon
            animateScaleFade(badge, 0.72f, 1.0f, 0f, 1f, 180L)
        } catch (_: Exception) {
            handPillView = null
        }
    }

    private fun updateHandPill(state: GestureShareUiState) {
        val isDark = pillIsDark
        val isBooting = state.cameraStatus == "starting" && !state.handDetected

        if (isBooting) {
            handBadgeBg?.setStroke(dp(2), Color.parseColor(COLOR_ACCENT))
            if (lastPillCameraStatus != "starting") {
                lastPillCameraStatus = "starting"
                handIconView?.apply {
                    clearColorFilter()
                    setImageResource(R.drawable.ic_throw_cat)
                }
            }
            return
        }

        lastPillCameraStatus = state.cameraStatus
        val strokeColor = when (state.currentGesture) {
            "OPEN_PALM" -> Color.parseColor(COLOR_ACCENT)
            "CLOSED_FIST" -> Color.parseColor(if (isDark) "#FFFFFF" else LIGHT_INK)
            else -> Color.parseColor(if (isDark) COLOR_ACCENT_SOFT else COLOR_ACCENT)
        }
        handBadgeBg?.setStroke(dp(2), strokeColor)

        val iconRes = if (state.currentGesture == "CLOSED_FIST") {
            R.drawable.ic_throw_hand_fist
        } else {
            R.drawable.ic_throw_hand_open
        }
        val iconTint = when (state.currentGesture) {
            "CLOSED_FIST" -> Color.parseColor(if (isDark) COLOR_ACCENT_SOFT else COLOR_ACCENT)
            "OPEN_PALM" -> Color.parseColor(if (isDark) DARK_INK else LIGHT_INK)
            else -> Color.parseColor(if (isDark) "#D9FFFFFF" else "#B8140B0D")
        }
        handIconView?.apply {
            setImageResource(iconRes)
            setColorFilter(iconTint)
        }

        if (lastHandGesture != state.currentGesture) {
            lastHandGesture = state.currentGesture
            handPillView?.let { pill ->
                val bounce = if (state.currentGesture == "CLOSED_FIST") 0.88f else 1.07f
                ObjectAnimator.ofFloat(pill, View.SCALE_X, pill.scaleX, bounce, 1.0f).apply {
                    duration = 200L
                    interpolator = DecelerateInterpolator()
                    start()
                }
                ObjectAnimator.ofFloat(pill, View.SCALE_Y, pill.scaleY, bounce, 1.0f).apply {
                    duration = 200L
                    interpolator = DecelerateInterpolator()
                    start()
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Full-Screen Transfer Overlay
    // ------------------------------------------------------------------------

    private fun hideFullOverlayInternal() {
        autoFadeRunnable?.let { mainHandler.removeCallbacks(it) }
        autoFadeRunnable = null
        balVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        balVerifyRunnable = null

        haloRingView?.stopAnimation()
        haloRingView = null
        val root = overlayRoot
        overlayRoot = null
        overlayLayoutParams = null
        loadedThumbKey = null
        lastVisualMode = ""
        if (root != null) {
            try { windowManager.removeViewImmediate(root) } catch (_: Exception) {}
        }
    }

    private fun ensureFullOverlayAttached() {
        val wantDark = GestureSharePrefs.isDarkThemePreferred(context)
        if (overlayRoot != null && overlayIsDark == wantDark) return
        if (overlayRoot != null && overlayIsDark != wantDark) {
            hideFullOverlayInternal()
        }
        overlayIsDark = wantDark

        val bgScrim = Color.parseColor(if (wantDark) DARK_BG_SCRIM else LIGHT_BG_SCRIM)
        val glowScrim = Color.parseColor(if (wantDark) DARK_GLOW else LIGHT_GLOW)

        val rootBg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(glowScrim, bgScrim, bgScrim)
        )

        val root = FrameLayout(context).apply {
            background = rootBg
            alpha = 0f
        }

        // Top Header Bar (THROW wordmark + Cancel/Close button)
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(42), dp(22), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val brandRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val catBadge = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                marginEnd = dp(8)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }
        val catIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_throw_cat)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
        }
        catBadge.addView(catIcon)
        val brand = TextView(context).apply {
            text = "THROW"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.25f
        }
        brandRow.addView(catBadge)
        brandRow.addView(brand)
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        closeBtn = Button(context).apply {
            text = "CANCEL"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#24FFFFFF"))
                cornerRadius = dp(999).toFloat()
            }
            setOnClickListener { onCancelOrClose() }
        }
        topBar.addView(brandRow)
        topBar.addView(spacer)
        topBar.addView(closeBtn)
        root.addView(topBar)

        // Center Transfer Stage (Role Header + Circular Progress Halo + Floating Media Card + Status)
        val stage = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(72), dp(24), dp(36))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        val headerTextColor = Color.WHITE
        val headerSubColor = Color.parseColor("#E6FFFFFF")
        val bodyInkColor = Color.parseColor(if (overlayIsDark) DARK_INK else LIGHT_INK)
        val bodyMutedColor = Color.parseColor(if (overlayIsDark) DARK_MUTED else LIGHT_MUTED)
        val cardBgColor = Color.parseColor(if (overlayIsDark) DARK_CARD_BG else LIGHT_CARD_BG)
        val cardStrokeColor = Color.parseColor(if (overlayIsDark) DARK_CARD_STROKE else LIGHT_CARD_STROKE)

        topRoleEyebrow = TextView(context).apply {
            setTextColor(headerSubColor)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.22f
            gravity = Gravity.CENTER
        }
        topPeerTitle = TextView(context).apply {
            setTextColor(headerTextColor)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(18))
        }
        stage.addView(topRoleEyebrow)
        stage.addView(topPeerTitle)

        // Halo Circle + Floating Aspect-Preserved Media Card Stack (276dp diameter framing ring)
        val haloBoxSize = dp(276)
        val haloStack = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(haloBoxSize, haloBoxSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        haloRingView = CircularTransferHaloView(context).apply {
            setThemeDark(overlayIsDark)
            layoutParams = FrameLayout.LayoutParams(haloBoxSize, haloBoxSize, Gravity.CENTER)
        }
        haloStack.addView(haloRingView)

        val card = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(170), dp(196), Gravity.CENTER)
            background = GradientDrawable().apply {
                setColor(cardBgColor)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), cardStrokeColor)
            }
            elevation = dp(18).toFloat()
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(24).toFloat())
                }
            }
        }

        cardThumbView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        card.addView(cardThumbView)

        // Centered subtle Play badge (Video) or Hand glyph (Link/Fallback)
        val playCircle = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#B307070B"))
                setStroke(dp(1), Color.parseColor("#80FFFFFF"))
            }
            visibility = View.GONE
        }
        val playTri = PlayTriangleView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        }
        playCircle.addView(playTri)
        cardCenterGlyph = playCircle
        card.addView(playCircle)

        // Top-left type pill (e.g. "PDF", "SPOTIFY", "YOUTUBE")
        cardTopBadge = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(COLOR_ACCENT_DEEP))
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                setMargins(dp(10), dp(10), 0, 0)
            }
            visibility = View.GONE
        }
        card.addView(cardTopBadge)

        // Bottom-left metadata pill (Duration / Page count / File size)
        cardBottomPill = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#BA07070B"))
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply {
                setMargins(dp(10), 0, dp(10), dp(10))
            }
            visibility = View.GONE
        }
        card.addView(cardBottomPill)

        // Fallback text inside card when no thumbnail exists (e.g. Spotify/YouTube link)
        cardTitleFallback = TextView(context).apply {
            setTextColor(bodyInkColor)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            visibility = View.GONE
        }
        card.addView(cardTitleFallback)

        floatingCard = card
        haloStack.addView(card)
        stage.addView(haloStack)

        statusPrimaryText = TextView(context).apply {
            setTextColor(bodyInkColor)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(4))
        }
        statusSubText = TextView(context).apply {
            setTextColor(bodyMutedColor)
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 2
        }
        stage.addView(statusPrimaryText)
        stage.addView(statusSubText)

        candidatesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(14), 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(240), LinearLayout.LayoutParams.WRAP_CONTENT)
            visibility = View.GONE
        }
        stage.addView(candidatesContainer)

        fallbackOpenBtn = Button(context).apply {
            text = "Open Received Media"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor(COLOR_ACCENT_DEEP))
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(220), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
            visibility = View.GONE
        }
        stage.addView(fallbackOpenBtn)

        transferStageBox = stage
        root.addView(stage)

        // Centered Sender Completion View ("THROWN SUCCESSFULLY" — Frame 4 Left Phone)
        val sBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            visibility = View.GONE
        }
        val checkOuter = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                bottomMargin = dp(18)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#24F2263E"))
                setStroke(dp(2), Color.parseColor(COLOR_ACCENT))
            }
        }
        val thumbSmall = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
        }
        val checkGlyph = TextView(context).apply {
            text = "✓"
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.BOTTOM or Gravity.END)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(COLOR_ACCENT_DEEP))
                setStroke(dp(2), Color.parseColor(if (overlayIsDark) DARK_CARD_BG else LIGHT_CARD_BG))
            }
        }
        checkOuter.addView(thumbSmall)
        checkOuter.addView(checkGlyph)
        senderSuccessBadge = checkOuter
        senderSuccessThumb = thumbSmall
        sBox.addView(checkOuter)

        senderSuccessTitle = TextView(context).apply {
            text = "THROWN SUCCESSFULLY"
            setTextColor(bodyInkColor)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }
        val sentToLabel = TextView(context).apply {
            text = "Sent to"
            setTextColor(bodyMutedColor)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(2))
        }
        senderSuccessRecipient = TextView(context).apply {
            setTextColor(Color.parseColor(if (overlayIsDark) COLOR_ACCENT_SOFT else COLOR_ACCENT_DEEP))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        sBox.addView(senderSuccessTitle)
        sBox.addView(sentToLabel)
        sBox.addView(senderSuccessRecipient)
        senderSuccessBox = sBox
        root.addView(sBox)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) WindowManager.LayoutParams.FLAG_BLUR_BEHIND else 0

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = 42
            }
        }

        try {
            windowManager.addView(root, params)
            overlayRoot = root
            overlayLayoutParams = params
            root.animate().alpha(1f).setDuration(240L).setInterpolator(DecelerateInterpolator()).start()
        } catch (_: Exception) {
            overlayRoot = null
            overlayLayoutParams = null
        }
    }

    private fun updateOverlayTouchableForPhase(passThrough: Boolean) {
        val root = overlayRoot ?: return
        val params = overlayLayoutParams ?: return
        val hasPassThrough = (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        if (hasPassThrough == passThrough) return
        params.flags = if (passThrough) {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: Exception) {}
    }

    private fun bindFullOverlay(state: GestureShareUiState) {
        val root = overlayRoot ?: return
        updateOverlayTouchableForPhase(passThrough = state.sessionPhase == "identifying")
        val media = state.activeMedia
        val modeKey = "${state.sessionRole}:${state.sessionPhase}:${state.transferStage}"

        // 1. SENDER COMPLETION STATE (Frame 4 Left Phone)
        if (state.sessionRole == "send" && state.sessionPhase == "completed") {
            transferStageBox?.visibility = View.GONE
            senderSuccessBox?.visibility = View.VISIBLE
            closeBtn?.text = "DONE"
            senderSuccessRecipient?.text = state.peerDeviceName.ifBlank { "Nearby THROW Device" }
            loadThumbInto(senderSuccessThumb, media)

            if (lastVisualMode != modeKey) {
                lastVisualMode = modeKey
                senderSuccessBox?.let { animateScaleFade(it, 0.90f, 1.0f, 0f, 1f, 260L) }
                scheduleAutoFadeOut(delayMs = 2000L)
            }
            return
        }

        // Default to Main Transfer Stage
        senderSuccessBox?.visibility = View.GONE
        transferStageBox?.visibility = View.VISIBLE

        // 2. RECEIVER STANDBY / WAITING RING (Frame 3 Right Phone)
        if (state.sessionRole == "receive" && state.sessionPhase == "advertising") {
            topRoleEyebrow?.text = "READY TO RECEIVE"
            topPeerTitle?.text = Build.MODEL ?: "THROW Device"
            floatingCard?.visibility = View.GONE
            haloRingView?.updateState(CircularTransferHaloView.Mode.WAIT_RING, 0f)
            statusPrimaryText?.text = "Waiting for incoming throw..."
            statusSubText?.text = "Ask sender to make an Open → Close Grab"
            candidatesContainer?.visibility = View.GONE
            fallbackOpenBtn?.visibility = View.GONE
            closeBtn?.text = "CANCEL"
            lastVisualMode = modeKey
            return
        }

        // 3. ERROR STATE (Never fake success)
        if (state.sessionPhase == "error") {
            autoFadeRunnable?.let { mainHandler.removeCallbacks(it) }
            topRoleEyebrow?.text = "TRANSFER INTERRUPTED"
            topPeerTitle?.text = "Unable to complete"
            floatingCard?.visibility = View.GONE
            haloRingView?.updateState(CircularTransferHaloView.Mode.ERROR, 0f)
            statusPrimaryText?.text = state.statusMessage
            statusSubText?.text = "Original media remains untouched on device"
            candidatesContainer?.visibility = View.GONE
            fallbackOpenBtn?.visibility = View.GONE
            closeBtn?.text = "DISMISS"
            lastVisualMode = modeKey
            return
        }

        // 3b. IDENTIFYING STATE (Immediate feedback when SEND gesture starts)
        if (state.sessionPhase == "identifying") {
            topRoleEyebrow?.text = "GRABBED"
            topPeerTitle?.text = "Identifying content..."
            floatingCard?.visibility = View.VISIBLE
            updateFloatingCardLayoutAndContent(media, state)
            haloRingView?.updateState(CircularTransferHaloView.Mode.CONNECTING, 0f)
            if (media == null) {
                cardTopBadge?.text = "IDENTIFYING"
                cardTopBadge?.visibility = View.VISIBLE
                cardTitleFallback?.text = "Reading open media..."
                cardTitleFallback?.visibility = View.VISIBLE
            }
            statusPrimaryText?.text = "Identifying..."
            statusSubText?.text = state.statusMessage.ifBlank { "Matching open photo, video, PDF or link" }
            candidatesContainer?.visibility = View.GONE
            fallbackOpenBtn?.visibility = View.GONE
            closeBtn?.text = "CANCEL"
            if (lastVisualMode != modeKey) {
                lastVisualMode = modeKey
                floatingCard?.let { animateScaleFade(it, 0.86f, 1.0f, 0f, 1f, 190L) }
            }
            return
        }

        // 4. SENDER / RECEIVER ACTIVE MEDIA TRANSFER CARD (Frame 1 & Frame 4 Right)
        floatingCard?.visibility = View.VISIBLE
        val pct = (state.progress * 100f).roundToInt().coerceIn(0, 100)

        if (state.sessionRole == "send") {
            topRoleEyebrow?.text = if (state.peerDeviceName.isNotBlank()) "THROWING TO" else "READY TO THROW"
            topPeerTitle?.text = state.peerDeviceName.ifBlank { "Searching nearby receivers..." }
        } else {
            topRoleEyebrow?.text = "RECEIVING FROM"
            topPeerTitle?.text = state.peerDeviceName.ifBlank { "Nearby Sender" }
        }

        // Size the floating card preserving actual media aspect ratio cleanly
        updateFloatingCardLayoutAndContent(media, state)

        // Drive Circular Progress Halo from REAL transfer state
        when {
            state.sessionPhase == "completed" -> {
                haloRingView?.updateState(CircularTransferHaloView.Mode.COMPLETED, 1f)
            }
            state.sessionPhase == "saving" || state.transferStage == "VERIFYING" -> {
                haloRingView?.updateState(CircularTransferHaloView.Mode.PROGRESS, 1f)
            }
            state.sessionPhase == "transferring" -> {
                haloRingView?.updateState(CircularTransferHaloView.Mode.PROGRESS, state.progress)
            }
            else -> {
                haloRingView?.updateState(CircularTransferHaloView.Mode.CONNECTING, 0f)
            }
        }

        // Status text driven by actual transfer bytes & states
        when (state.sessionPhase) {
            "discovering", "select_receiver" -> {
                statusPrimaryText?.text = if (state.candidates.size > 1) {
                    "Select recipient"
                } else if (media?.isActionLink == true) {
                    "Sharing link · Searching..."
                } else {
                    "Searching for receiver..."
                }
                statusSubText?.text = media?.name ?: ""
            }
            "connecting" -> {
                statusPrimaryText?.text = "Connecting..."
                statusSubText?.text = media?.name ?: ""
            }
            "transferring" -> {
                val verb = if (state.sessionRole == "send") "Sending" else "Receiving"
                statusPrimaryText?.text = if (media?.isActionLink == true) {
                    "$verb link..."
                } else {
                    "$verb · $pct%"
                }
                statusSubText?.text = if (media?.isActionLink != true && state.totalBytes > 0L) {
                    "${formatBytesShort(state.bytesTransferred)} / ${formatBytesShort(state.totalBytes)}"
                } else {
                    media?.name ?: ""
                }
            }
            "saving" -> {
                statusPrimaryText?.text = "Verifying · 100%"
                statusSubText?.text = "Saving to Downloads/THROW..."
            }
            "completed" -> {
                statusPrimaryText?.text = if (media?.isActionLink == true) {
                    "Opened ${media.name}"
                } else {
                    "Received · 100%"
                }
                statusSubText?.text = state.savedDisplayPath
            }
            else -> {
                statusPrimaryText?.text = state.statusMessage
                statusSubText?.text = ""
            }
        }

        // Animate card entry / receiver completion expansion smoothly
        if (lastVisualMode != modeKey) {
            lastVisualMode = modeKey
            val card = floatingCard
            if (card != null) {
                when {
                    state.sessionRole == "send" &&
                        (state.sessionPhase == "discovering" || state.transferStage == "SESSION_CREATED") -> {
                        // Sender grab shrink: starts near full feel and shrinks softly upward into floating card
                        card.translationY = dp(18).toFloat()
                        card.animate()
                            .scaleX(0.92f)
                            .scaleY(0.92f)
                            .alpha(0.94f)
                            .translationY(-dp(6).toFloat())
                            .setDuration(360L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    state.sessionRole == "receive" && state.sessionPhase == "transferring" -> {
                        // Receiver card pop-in from small scale (250-350ms)
                        animateScaleFade(card, 0.56f, 1.0f, 0f, 1f, 300L)
                    }
                    state.sessionRole == "receive" && state.sessionPhase == "completed" -> {
                        if (media?.isActionLink == true) {
                            fallbackOpenBtn?.visibility = View.VISIBLE
                            fallbackOpenBtn?.text = if (media.isYouTubeLink) "OPEN IN YOUTUBE" else "OPEN IN SPOTIFY"
                            fallbackOpenBtn?.setOnClickListener {
                                try {
                                    val pkg = if (media.isYouTubeLink) "com.google.android.youtube" else "com.spotify.music"
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(state.savedUri)).apply {
                                            setPackage(pkg)
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                    )
                                } catch (_: Exception) {
                                    try {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(state.savedUri)).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    } catch (_: Exception) {}
                                }
                                hideFullOverlayInternal()
                            }
                            scheduleAutoFadeOut(delayMs = 2400L)
                        } else {
                            // Receiver completion: expand floating card & fade dark overlay to reveal ThrowMediaViewerActivity
                            runReceiverExpansionAndBalFallback(root, card, state)
                        }
                    }
                }
            }
        }

        // Multi-receiver selector pills
        val candBox = candidatesContainer
        if (candBox != null) {
            candBox.removeAllViews()
            if (state.sessionPhase == "select_receiver" && state.candidates.isNotEmpty()) {
                candBox.visibility = View.VISIBLE
                for (cand in state.candidates) {
                    val btn = Button(context).apply {
                        text = "Send to ${cand.deviceName}"
                        setTextColor(Color.WHITE)
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        isAllCaps = false
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(COLOR_ACCENT_DEEP))
                            cornerRadius = dp(999).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dp(6)
                        }
                        setOnClickListener { onSelectCandidate(cand) }
                    }
                    candBox.addView(btn)
                }
            } else {
                candBox.visibility = View.GONE
            }
        }

        closeBtn?.text = if (state.sessionPhase == "completed" || state.sessionPhase == "error") {
            "DONE"
        } else {
            "CANCEL"
        }
    }

    private fun updateFloatingCardLayoutAndContent(media: ActiveMediaItem?, state: GestureShareUiState) {
        val card = floatingCard ?: return
        val maxW = dp(176).toFloat()
        val maxH = dp(206).toFloat()
        val aspect = media?.aspectRatio?.takeIf { it > 0.2f } ?: 0.85f

        val cardW: Int
        val cardH: Int
        if (aspect >= 1f) {
            cardW = maxW.roundToInt()
            cardH = (maxW / aspect).roundToInt().coerceIn(dp(104), maxH.roundToInt())
        } else {
            cardH = maxH.roundToInt()
            cardW = (maxH * aspect).roundToInt().coerceIn(dp(116), maxW.roundToInt())
        }
        val lp = card.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && (lp.width != cardW || lp.height != cardH)) {
            lp.width = cardW
            lp.height = cardH
            card.layoutParams = lp
        }

        val thumbKey = "${media?.previewPath}|${media?.uriString}|${media?.name}"
        if (loadedThumbKey != thumbKey) {
            loadedThumbKey = thumbKey
            loadThumbInto(cardThumbView, media)
        }

        when {
            media == null -> {
                cardCenterGlyph?.visibility = View.GONE
                cardTopBadge?.visibility = View.GONE
                cardBottomPill?.visibility = View.GONE
                cardTitleFallback?.visibility = View.GONE
            }
            media.isVideo -> {
                cardCenterGlyph?.visibility = View.VISIBLE
                cardTopBadge?.visibility = View.GONE
                cardTitleFallback?.visibility = View.GONE
                val dur = MediaPreviewHelper.formatDurationShort(media.durationMs)
                val sz = formatBytesShort(state.totalBytes.takeIf { it > 0L } ?: media.size)
                cardBottomPill?.text = if (dur.isNotBlank()) "$dur · $sz" else sz
                cardBottomPill?.visibility = View.VISIBLE
            }
            media.isPdf -> {
                cardCenterGlyph?.visibility = View.GONE
                cardTopBadge?.text = "PDF"
                cardTopBadge?.visibility = View.VISIBLE
                cardTitleFallback?.visibility = View.GONE
                val pages = if (media.pageCount > 0) "${media.pageCount}p · " else ""
                val sz = formatBytesShort(state.totalBytes.takeIf { it > 0L } ?: media.size)
                cardBottomPill?.text = "$pages${media.name}"
                cardBottomPill?.visibility = View.VISIBLE
            }
            media.isSpotifyLink || media.isYouTubeLink -> {
                cardCenterGlyph?.visibility = View.GONE
                cardTopBadge?.text = if (media.isSpotifyLink) "SPOTIFY · LINK" else "YOUTUBE · LINK"
                cardTopBadge?.visibility = View.VISIBLE
                val hasRemoteThumb = media.thumbnailUrl.isNotBlank()
                cardTitleFallback?.text = media.name
                cardTitleFallback?.visibility = if (hasRemoteThumb) View.GONE else View.VISIBLE
                cardBottomPill?.text = media.name
                cardBottomPill?.visibility = if (hasRemoteThumb) View.VISIBLE else View.GONE
            }
            media.isScreenPreview -> {
                cardCenterGlyph?.visibility = View.GONE
                cardTopBadge?.text = "SCREEN PREVIEW"
                cardTopBadge?.visibility = View.VISIBLE
                cardTitleFallback?.visibility = View.GONE
                val sz = formatBytesShort(state.totalBytes.takeIf { it > 0L } ?: media.size)
                cardBottomPill?.text = sz
                cardBottomPill?.visibility = View.VISIBLE
            }
            else -> {
                // Original Image (or Multi-File Batch)
                cardCenterGlyph?.visibility = View.GONE
                if (state.fileCount > 1) {
                    cardTopBadge?.text = "${state.fileCount} FILES"
                    cardTopBadge?.visibility = View.VISIBLE
                } else {
                    cardTopBadge?.visibility = View.GONE
                }
                cardTitleFallback?.visibility = View.GONE
                val sz = formatBytesShort(state.totalBytes.takeIf { it > 0L } ?: media.size)
                cardBottomPill?.text = if (state.fileCount > 1) "${state.fileCount} items · $sz" else sz
                cardBottomPill?.visibility = View.VISIBLE
            }
        }
    }

    private fun loadThumbInto(target: ImageView?, media: ActiveMediaItem?) {
        if (target == null || media == null) {
            target?.setImageDrawable(null)
            return
        }
        val key = "${media.previewPath}|${media.uriString}"
        if (media.isActionLink) {
            val remote = media.thumbnailUrl
            if (remote.isBlank()) {
                target.setImageDrawable(null)
                return
            }
            thumbExecutor.execute {
                val bmp = try {
                    val conn = java.net.URL(remote).openConnection()
                    conn.connectTimeout = 2500
                    conn.readTimeout = 2500
                    conn.getInputStream().use { android.graphics.BitmapFactory.decodeStream(it) }
                } catch (_: Exception) {
                    null
                }
                mainHandler.post {
                    if (bmp != null && (loadedThumbKey?.startsWith(key) == true)) {
                        target.setImageBitmap(bmp)
                        cardTitleFallback?.visibility = View.GONE
                    } else if (bmp == null && loadedThumbKey?.startsWith(key) == true) {
                        cardTitleFallback?.visibility = View.VISIBLE
                    }
                }
            }
            return
        }

        thumbExecutor.execute {
            val bmp = MediaPreviewHelper.loadBitmapForItem(context, media)
            mainHandler.post {
                if (bmp != null && (loadedThumbKey == key || loadedThumbKey?.startsWith(key) == true || senderSuccessThumb === target)) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun runReceiverExpansionAndBalFallback(
        root: FrameLayout,
        card: FrameLayout,
        state: GestureShareUiState
    ) {
        balVerifyRunnable?.let { mainHandler.removeCallbacks(it) }

        // Expand media smoothly (480ms) & fade scrim as ThrowMediaViewerActivity opens
        card.animate()
            .scaleX(1.42f)
            .scaleY(1.42f)
            .alpha(0.15f)
            .setDuration(480L)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .start()

        root.animate()
            .alpha(0f)
            .setStartDelay(220L)
            .setDuration(280L)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    // Check if Viewer Activity came to foreground (respect OEM BAL restrictions)
                    val verify = Runnable {
                        val viewerOpened = ThrowMediaViewerActivity.activeViewerUri == state.savedUri &&
                            state.savedUri.isNotBlank()
                        if (viewerOpened) {
                            hideFullOverlayInternal()
                            GestureShareBus.update {
                                it.copy(
                                    sessionRole = "idle",
                                    sessionPhase = "standby",
                                    transferStage = "IDLE"
                                )
                            }
                        } else if (overlayRoot === root && state.savedUri.isNotBlank()) {
                            // OEM restricted automatic background Activity launch -> show 1-tap Open fallback
                            root.alpha = 1f
                            card.scaleX = 1f
                            card.scaleY = 1f
                            card.alpha = 1f
                            fallbackOpenBtn?.visibility = View.VISIBLE
                            fallbackOpenBtn?.text = if (state.activeMedia?.isPdf == true) {
                                "Open Received PDF"
                            } else {
                                "Open Received Media"
                            }
                            fallbackOpenBtn?.setOnClickListener {
                                val intent = Intent(context, ThrowMediaViewerActivity::class.java).apply {
                                    putExtra(ThrowMediaViewerActivity.EXTRA_URI, state.savedUri)
                                    putExtra(ThrowMediaViewerActivity.EXTRA_MIME, state.activeMedia?.mimeType ?: "*/*")
                                    putExtra(ThrowMediaViewerActivity.EXTRA_NAME, state.activeMedia?.name ?: "Received Media")
                                    putExtra(ThrowMediaViewerActivity.EXTRA_SENDER, state.peerDeviceName)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                try { context.startActivity(intent) } catch (_: Exception) {}
                                hideFullOverlayInternal()
                            }
                        }
                    }
                    balVerifyRunnable = verify
                    mainHandler.postDelayed(verify, 380L)
                }
            })
            .start()
    }

    private fun scheduleAutoFadeOut(delayMs: Long) {
        autoFadeRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            val root = overlayRoot ?: return@Runnable
            root.animate()
                .alpha(0f)
                .setDuration(280L)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        hideFullOverlayInternal()
                        GestureShareBus.update {
                            it.copy(
                                sessionRole = "idle",
                                sessionPhase = "standby",
                                transferStage = "IDLE",
                                statusMessage = "Gesture ready — Open→Close = SEND · Close→Open = RECEIVE"
                            )
                        }
                    }
                })
                .start()
        }
        autoFadeRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun animateScaleFade(
        target: View,
        fromScale: Float,
        toScale: Float,
        fromAlpha: Float,
        toAlpha: Float,
        durationMs: Long,
        overshoot: Boolean = true
    ) {
        target.scaleX = fromScale
        target.scaleY = fromScale
        target.alpha = fromAlpha
        val sx = ObjectAnimator.ofFloat(target, View.SCALE_X, fromScale, toScale)
        val sy = ObjectAnimator.ofFloat(target, View.SCALE_Y, fromScale, toScale)
        val al = ObjectAnimator.ofFloat(target, View.ALPHA, fromAlpha, toAlpha)
        AnimatorSet().apply {
            playTogether(sx, sy, al)
            duration = durationMs
            interpolator = if (overshoot) OvershootInterpolator(1.06f) else DecelerateInterpolator()
            start()
        }
    }

    private fun dp(v: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    private fun formatBytesShort(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB", mb) else "${bytes / 1024} KB"
    }

    // ------------------------------------------------------------------------
    // Minimal Electric-Purple & White Custom Canvas Views
    // ------------------------------------------------------------------------

    private class PlayTriangleView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            path.reset()
            path.moveTo(w * 0.28f, h * 0.16f)
            path.lineTo(w * 0.86f, h * 0.50f)
            path.lineTo(w * 0.28f, h * 0.84f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    private class CircularTransferHaloView(context: Context) : View(context) {
        enum class Mode { WAIT_RING, CONNECTING, PROGRESS, COMPLETED, ERROR }

        private var mode: Mode = Mode.CONNECTING
        private var transferProgress: Float = 0f
        private var displayProgress: Float = 0f
        private var animPhase: Float = 0f
        private var isDarkTheme: Boolean = true

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val rect = RectF()
        private var progressAnimator: ValueAnimator? = null

        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                animPhase = it.animatedValue as Float
                invalidate()
            }
        }

        fun setThemeDark(dark: Boolean) {
            isDarkTheme = dark
            invalidate()
        }

        fun updateState(newMode: Mode, progress: Float) {
            val changed = mode != newMode
            mode = newMode
            val target = progress.coerceIn(0f, 1f)
            if (newMode == Mode.PROGRESS && kotlin.math.abs(target - transferProgress) > 0.002f) {
                transferProgress = target
                progressAnimator?.cancel()
                progressAnimator = ValueAnimator.ofFloat(displayProgress, target).apply {
                    duration = 160L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener {
                        displayProgress = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                transferProgress = target
                if (newMode != Mode.PROGRESS) {
                    displayProgress = target
                }
            }
            if (newMode == Mode.PROGRESS || newMode == Mode.COMPLETED || newMode == Mode.ERROR) {
                if (newMode != Mode.WAIT_RING && newMode != Mode.CONNECTING && !animator.isStarted) {
                    invalidate()
                }
            }
            if (!animator.isStarted && (newMode == Mode.WAIT_RING || newMode == Mode.CONNECTING)) {
                animator.start()
            } else if (changed || newMode == Mode.PROGRESS) {
                invalidate()
            }
        }

        fun stopAnimation() {
            animator.cancel()
            progressAnimator?.cancel()
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            animator.cancel()
            progressAnimator?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val cx = width * 0.5f
            val cy = height * 0.5f
            val trackClr = if (isDarkTheme) Color.argb(46, 255, 255, 255) else Color.argb(36, 20, 11, 13)

            when (mode) {
                Mode.WAIT_RING -> {
                    val baseR = 46f * d
                    val pulseR = baseR + 28f * d * animPhase
                    val pulseAlpha = ((1f - animPhase) * 180f).toInt().coerceIn(0, 255)
                    trackPaint.strokeWidth = 2.4f * d
                    trackPaint.color = Color.argb(pulseAlpha, 242, 38, 62)
                    canvas.drawCircle(cx, cy, pulseR, trackPaint)

                    progressPaint.strokeWidth = 3.2f * d
                    progressPaint.color = if (isDarkTheme) Color.WHITE else Color.parseColor(COLOR_ACCENT)
                    canvas.drawCircle(cx, cy, baseR, progressPaint)
                }

                Mode.CONNECTING -> {
                    val r = (minOf(width, height) * 0.45f)
                    rect.set(cx - r, cy - r, cx + r, cy + r)
                    trackPaint.strokeWidth = 2.6f * d
                    trackPaint.color = trackClr
                    canvas.drawCircle(cx, cy, r, trackPaint)

                    progressPaint.strokeWidth = 3.4f * d
                    progressPaint.color = Color.parseColor(COLOR_ACCENT)
                    val startAngle = -90f + animPhase * 360f
                    canvas.drawArc(rect, startAngle, 95f, false, progressPaint)
                }

                Mode.PROGRESS -> {
                    val r = (minOf(width, height) * 0.45f)
                    rect.set(cx - r, cy - r, cx + r, cy + r)
                    trackPaint.strokeWidth = 2.6f * d
                    trackPaint.color = trackClr
                    canvas.drawCircle(cx, cy, r, trackPaint)

                    progressPaint.strokeWidth = 3.8f * d
                    progressPaint.color = Color.parseColor(COLOR_ACCENT)
                    val sweep = (displayProgress * 360f).coerceAtLeast(8f)
                    canvas.drawArc(rect, -90f, sweep, false, progressPaint)
                }

                Mode.COMPLETED -> {
                    val r = (minOf(width, height) * 0.45f)
                    progressPaint.strokeWidth = 3.8f * d
                    progressPaint.color = Color.parseColor(if (isDarkTheme) COLOR_ACCENT_SOFT else COLOR_ACCENT)
                    canvas.drawCircle(cx, cy, r, progressPaint)
                }

                Mode.ERROR -> {
                    val r = (minOf(width, height) * 0.45f)
                    progressPaint.strokeWidth = 3.2f * d
                    progressPaint.color = Color.parseColor(COLOR_ERROR)
                    canvas.drawCircle(cx, cy, r, progressPaint)
                }
            }
        }
    }
}
