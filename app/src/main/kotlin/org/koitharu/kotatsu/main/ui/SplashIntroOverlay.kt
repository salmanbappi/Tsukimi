package org.koitharu.kotatsu.main.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.util.ext.isAnimationsEnabled
import kotlin.math.min

/**
 * Three-layer pure-transparent sumi-e cold-launch animation for Tsukimi.
 * Zero audio, zero background box, zero stick-figure vectors:
 *   1. Crescent moon arc paints smoothly counter-clockwise from its top tip (SweepGradient mask).
 *   2. Calligraphy kanji 月 brushes downward with a feathered ink edge and gentle lift.
 *   3. Hanko seal stamps into place with a refined overshoot settle.
 *
 * Uses a clamped per-frame delta clock (max 32ms/frame) instead of wall-clock ValueAnimator
 * so heavy MainActivity onCreate/inflation work NEVER jumps past the opening brushstrokes.
 */
class SplashIntroOverlay private constructor(
	context: Context,
) : View(context) {

	private val bgColor: Int = ContextCompat.getColor(context, R.color.launcher_background)
	private val moonBmp: Bitmap? = decode(R.drawable.tsukimi_splash_moon)
	private val kanjiBmp: Bitmap? = decode(R.drawable.tsukimi_splash_kanji)
	private val sealBmp: Bitmap? = decode(R.drawable.tsukimi_splash_seal)

	private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
	private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
	}
	private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
	private var cachedGlowRadius = -1f
	private var cachedGlowShader: RadialGradient? = null
	private val sweepMatrix = Matrix()
	private val destRect = RectF()

	private var timelineMs = 0f
	private var lastFrameMs = 0L
	private var running = false
	private var dismissed = false
	private val easeOutCubic = PathInterpolator(0.22f, 1f, 0.36f, 1f)
	private val sealOvershoot = OvershootInterpolator(1.65f)

	private val frameTick = object : Runnable {
		override fun run() {
			if (!running || dismissed) return
			val now = SystemClock.uptimeMillis()
			if (lastFrameMs == 0L) {
				lastFrameMs = now
			} else {
				// Clamp delta so any main-thread cold-start hiccup NEVER skips the opening animation
				val dt = (now - lastFrameMs).coerceIn(0L, MAX_FRAME_DELTA_MS)
				lastFrameMs = now
				timelineMs += dt.toFloat()
			}
			invalidate()
			if (timelineMs >= TOTAL_ANIM_MS.toFloat()) {
				dismiss()
			} else {
				postOnAnimation(this)
			}
		}
	}

	init {
		setLayerType(LAYER_TYPE_HARDWARE, null)
		isClickable = true
		isFocusable = true
		setOnClickListener { dismiss() }
	}

	private fun decode(resId: Int): Bitmap? = runCatching {
		BitmapFactory.decodeResource(resources, resId)
	}.getOrNull()

	private fun startImmediately() {
		if (dismissed || running) return
		running = true
		lastFrameMs = 0L
		timelineMs = 0f
		invalidate()
		postOnAnimation(frameTick)
	}

	private fun dismiss() {
		if (dismissed) return
		dismissed = true
		running = false
		removeCallbacks(frameTick)
		animate()
			.alpha(0f)
			.setDuration(EXIT_FADE_MS)
			.setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
			.withEndAction {
				(parent as? ViewGroup)?.removeView(this)
			}
			.start()
	}

	override fun onDetachedFromWindow() {
		running = false
		removeCallbacks(frameTick)
		animate().cancel()
		super.onDetachedFromWindow()
	}

	override fun onDraw(canvas: Canvas) {
		canvas.drawColor(bgColor)
		val w = width.toFloat()
		val h = height.toFloat()
		if (w <= 0f || h <= 0f) return

		val size = min(w, h) * 0.48f
		val left = (w - size) / 2f
		val top = (h - size) / 2f
		val cx = w / 2f
		val cy = h / 2f
		destRect.set(left, top, left + size, top + size)

		// Seamless ambient moonlight halo matching windowSplashScreenAnimatedIcon at 00:00
		val glowRadius = size * 0.78f
		if (cachedGlowShader == null || cachedGlowRadius != glowRadius) {
			cachedGlowRadius = glowRadius
			cachedGlowShader = RadialGradient(
				cx,
				cy,
				glowRadius,
				intArrayOf(
					Color.argb(46, 214, 228, 255),
					Color.argb(18, 214, 228, 255),
					Color.argb(0, 214, 228, 255),
				),
				floatArrayOf(0f, 0.45f, 1f),
				Shader.TileMode.CLAMP,
			)
			glowPaint.shader = cachedGlowShader
		}
		// Gently pulse the mist as the moon sweeps in, then settle softly behind the finished mark
		val breathT = (timelineMs / 1600f).coerceIn(0f, 1f)
		glowPaint.alpha = (255 * (0.88f + 0.12f * kotlin.math.sin(breathT * Math.PI).toFloat())).toInt().coerceIn(0, 255)
		canvas.drawCircle(cx, cy, glowRadius, glowPaint)

		// Stage 1: Crescent moon arc sweeps in counter-clockwise from its top tip (0..1200ms)
		val moonRaw = (timelineMs / 1200f).coerceIn(0f, 1f)
		val moonT = easeOutCubic.getInterpolation(moonRaw)
		if (moonBmp != null && moonT > 0.005f) {
			val saved = canvas.saveLayer(destRect, null)
			bmpPaint.alpha = 255
			canvas.drawBitmap(moonBmp, null, destRect, bmpPaint)
			if (moonT < 0.995f) {
				val endPos = (moonT * 0.90f).coerceIn(0.01f, 0.98f)
				val feather = 0.14f
				val colors = intArrayOf(Color.WHITE, Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT)
				val stops = floatArrayOf(0f, (endPos - feather).coerceAtLeast(0f), endPos, 1f)
				val shader = SweepGradient(cx, cy, colors, stops)
				sweepMatrix.reset()
				sweepMatrix.setScale(-1f, 1f, cx, cy)
				sweepMatrix.postRotate(120f, cx, cy)
				shader.setLocalMatrix(sweepMatrix)
				maskPaint.shader = shader
				canvas.drawRect(destRect, maskPaint)
			}
			canvas.restoreToCount(saved)
		}

		// Stage 2: Calligraphy kanji 月 brushes downward with feathered edge + subtle lift (650..1650ms)
		val kanjiRaw = ((timelineMs - 650f) / 1000f).coerceIn(0f, 1f)
		val kanjiT = easeOutCubic.getInterpolation(kanjiRaw)
		if (kanjiBmp != null && kanjiT > 0.005f) {
			val lift = (1f - kanjiT) * (size * 0.035f)
			val kRect = RectF(destRect.left, destRect.top + lift, destRect.right, destRect.bottom + lift)
			val saved = canvas.saveLayer(kRect, null)
			bmpPaint.alpha = (kanjiT * 1.15f).coerceIn(0f, 1f).let { (it * 255).toInt() }
			canvas.drawBitmap(kanjiBmp, null, kRect, bmpPaint)
			if (kanjiT < 0.995f) {
				val feather = size * 0.18f
				val yEdge = kRect.top + (kRect.height() + feather) * kanjiT - feather
				maskPaint.shader = LinearGradient(
					0f,
					yEdge,
					0f,
					yEdge + feather,
					intArrayOf(Color.WHITE, Color.TRANSPARENT),
					floatArrayOf(0f, 1f),
					Shader.TileMode.CLAMP,
				)
				canvas.drawRect(kRect, maskPaint)
			}
			canvas.restoreToCount(saved)
		}

		// Stage 3: Hanko seal stamps into place with subtle overshoot settle (1500..2000ms)
		val sealRaw = ((timelineMs - 1500f) / 500f).coerceIn(0f, 1f)
		if (sealBmp != null && sealRaw > 0.005f) {
			val sT = sealOvershoot.getInterpolation(sealRaw)
			val sealScale = 1.42f - 0.42f * sT
			val px = destRect.left + destRect.width() * 0.705f
			val py = destRect.top + destRect.height() * 0.66f
			canvas.save()
			canvas.scale(sealScale, sealScale, px, py)
			bmpPaint.alpha = (sealRaw * 1.8f).coerceIn(0f, 1f).let { (it * 255).toInt() }
			canvas.drawBitmap(sealBmp, null, destRect, bmpPaint)
			canvas.restore()
		}
	}

	companion object {
		private const val TOTAL_ANIM_MS = 2850L
		private const val EXIT_FADE_MS = 480L
		private const val MAX_FRAME_DELTA_MS = 32L
		private var hasPlayedInProcess = false

		fun attachIfNeeded(activity: Activity, savedInstanceState: Bundle?) {
			if (savedInstanceState != null || hasPlayedInProcess) return
			if (!activity.isAnimationsEnabled) return
			hasPlayedInProcess = true
			val root = activity.window?.decorView as? ViewGroup ?: return
			val overlay = SplashIntroOverlay(activity).apply {
				layoutParams = FrameLayout.LayoutParams(
					ViewGroup.LayoutParams.MATCH_PARENT,
					ViewGroup.LayoutParams.MATCH_PARENT,
				)
				elevation = 100f
			}
			root.addView(overlay)
			overlay.startImmediately()
		}
	}
}
