package org.koitharu.kotatsu.main.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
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
 * Clean, silent, fast cold-launch emblem reveal for Tsukimi.
 * Zero audio, zero gimmicky masks: crisp scale + alpha ease matching standard Google app launches.
 */
class SplashIntroOverlay private constructor(
	context: Context,
) : View(context) {

	private val bgColor: Int = ContextCompat.getColor(context, R.color.launcher_background)
	private val logoBitmap: Bitmap? = runCatching {
		BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher_foreground)
	}.getOrNull()
	private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
	private val destRect = RectF()
	private var iconAlpha = 0f
	private var iconScale = 0.90f
	private var dismissed = false

	init {
		isClickable = true
		isFocusable = true
		setOnClickListener { dismiss() }
	}

	private fun start() {
		animate()
			.alpha(1f)
			.setDuration(INTRO_MS)
			.setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
			.setUpdateListener { va ->
				val t = va.animatedFraction
				iconAlpha = t.coerceIn(0f, 1f)
				iconScale = 0.90f + 0.10f * t
				invalidate()
			}
			.withEndAction {
				postDelayed({ dismiss() }, HOLD_MS)
			}
			.start()
	}

	private fun dismiss() {
		if (dismissed) return
		dismissed = true
		animate().cancel()
		animate()
			.alpha(0f)
			.setDuration(EXIT_MS)
			.setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
			.withEndAction {
				(parent as? ViewGroup)?.removeView(this)
			}
			.start()
	}

	override fun onDetachedFromWindow() {
		animate().cancel()
		super.onDetachedFromWindow()
	}

	override fun onDraw(canvas: Canvas) {
		canvas.drawColor(bgColor)
		val bmp = logoBitmap ?: return
		val w = width.toFloat()
		val h = height.toFloat()
		if (w <= 0f || h <= 0f) return

		val size = min(w, h) * 0.42f * iconScale
		val left = (w - size) / 2f
		val top = (h - size) / 2f
		destRect.set(left, top, left + size, top + size)
		bitmapPaint.alpha = (iconAlpha * 255f).toInt().coerceIn(0, 255)
		canvas.drawBitmap(bmp, null, destRect, bitmapPaint)
	}

	companion object {
		private const val INTRO_MS = 280L
		private const val HOLD_MS = 180L
		private const val EXIT_MS = 180L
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
			overlay.post { overlay.start() }
		}
	}
}
