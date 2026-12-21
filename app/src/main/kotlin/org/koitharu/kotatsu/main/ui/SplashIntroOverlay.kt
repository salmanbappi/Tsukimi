package org.koitharu.kotatsu.main.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.util.ext.isAnimationsEnabled
import kotlin.math.min

/**
 * High-quality cold-launch brushstroke intro overlay for Tsukimi.
 * Renders the variant-specific Nano Banana sumi-e artwork on a matching edge-to-edge canvas
 * with a soft feathered diagonal ink-brush reveal synced to a subtle fude-on-washi sound.
 */
class SplashIntroOverlay private constructor(
	context: Context,
) : View(context) {

	private val bgColor: Int = ContextCompat.getColor(context, R.color.launcher_background)
	private val logoBitmap: Bitmap? = runCatching {
		BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher_foreground)
	}.getOrNull()

	private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
	private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
	}
	private val destRect = RectF()
	private var maskProgress = 0f
	private var animator: ValueAnimator? = null
	private var mediaPlayer: MediaPlayer? = null
	private var dismissed = false
	private var onFinished: (() -> Unit)? = null

	init {
		setLayerType(LAYER_TYPE_HARDWARE, null)
		isClickable = true
		isFocusable = true
		setOnClickListener { dismiss() }
	}

	private fun start(onDone: () -> Unit) {
		onFinished = onDone
		playBrushSoundIfAllowed()
		animator = ValueAnimator.ofFloat(0f, 1.35f).apply {
			duration = REVEAL_DURATION_MS
			interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
			addUpdateListener { va ->
				maskProgress = va.animatedValue as Float
				invalidate()
			}
			addListener(object : AnimatorListenerAdapter() {
				override fun onAnimationEnd(animation: Animator) {
					postDelayed({ dismiss() }, HOLD_AFTER_REVEAL_MS)
				}
			})
			start()
		}
	}

	private fun playBrushSoundIfAllowed() {
		try {
			val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
			if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
			val mp = MediaPlayer.create(context, R.raw.splash_brush) ?: return
			mp.setAudioAttributes(
				AudioAttributes.Builder()
					.setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
					.setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
					.build(),
			)
			mp.setVolume(0.45f, 0.45f)
			mp.setOnCompletionListener { releaseAudio() }
			mediaPlayer = mp
			mp.start()
		} catch (_: Throwable) {
			releaseAudio()
		}
	}

	private fun releaseAudio() {
		val mp = mediaPlayer
		mediaPlayer = null
		runCatching {
			if (mp?.isPlaying == true) mp.stop()
			mp?.release()
		}
	}

	fun dismiss() {
		if (dismissed) return
		dismissed = true
		animator?.cancel()
		animator = null
		animate()
			.alpha(0f)
			.setDuration(FADE_OUT_MS)
			.withEndAction {
				releaseAudio()
				(parent as? ViewGroup)?.removeView(this)
				onFinished?.invoke()
				onFinished = null
			}
			.start()
	}

	override fun onDetachedFromWindow() {
		animator?.cancel()
		animator = null
		releaseAudio()
		super.onDetachedFromWindow()
	}

	override fun onDraw(canvas: Canvas) {
		canvas.drawColor(bgColor)
		val bmp = logoBitmap ?: return
		val w = width.toFloat()
		val h = height.toFloat()
		if (w <= 0f || h <= 0f) return

		val baseSize = min(w, h) * 0.56f
		val eased = maskProgress.coerceIn(0f, 1f)
		val scale = 0.94f + 0.06f * eased
		val size = baseSize * scale
		val liftY = (1f - eased) * (h * 0.015f)
		val left = (w - size) / 2f
		val top = (h - size) / 2f + liftY
		destRect.set(left, top, left + size, top + size)

		val layerCount = canvas.saveLayer(destRect, null)
		canvas.drawBitmap(bmp, null, destRect, bitmapPaint)

		// Feathered diagonal brush-sweep mask: reveals the real sumi-e ink strokes smoothly
		val feather = size * 0.28f
		val travel = size * 1.45f + feather
		val sweepEnd = destRect.left + travel * maskProgress - feather
		maskPaint.shader = LinearGradient(
			sweepEnd,
			destRect.top + size * 0.15f,
			sweepEnd + feather,
			destRect.bottom - size * 0.15f,
			intArrayOf(Color.WHITE, Color.TRANSPARENT),
			floatArrayOf(0f, 1f),
			Shader.TileMode.CLAMP,
		)
		canvas.drawRect(destRect, maskPaint)
		canvas.restoreToCount(layerCount)
	}

	companion object {
		private const val REVEAL_DURATION_MS = 950L
		private const val HOLD_AFTER_REVEAL_MS = 220L
		private const val FADE_OUT_MS = 260L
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
			overlay.post { overlay.start {} }
		}
	}
}
