package org.koitharu.kotatsu.reader.ui.upscale

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import org.koitharu.kotatsu.core.util.ext.getThemeColor
import kotlin.math.sin
import androidx.appcompat.R as appcompatR

/**
 * Pure Google Material 3 wavy linear progress indicator (LinearWavyProgressIndicator-style).
 * Renders a smooth flowing sinusoidal active track with rounded stroke caps and a clean flat
 * remaining track. Automatically pauses animation when hidden to consume zero battery.
 */
class WavyProgressView @JvmOverloads constructor(
	context: Context,
	attrs: AttributeSet? = null,
	defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

	private val density = context.resources.displayMetrics.density
	private val accentColor = context.getThemeColor(appcompatR.attr.colorPrimary)
	private val trackColor = ColorUtils.setAlphaComponent(accentColor, 0x3D)

	private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = accentColor
		style = Paint.Style.STROKE
		strokeWidth = 3.5f * density
		strokeCap = Paint.Cap.ROUND
		strokeJoin = Paint.Join.ROUND
	}
	private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = trackColor
		style = Paint.Style.STROKE
		strokeWidth = 3.5f * density
		strokeCap = Paint.Cap.ROUND
	}
	private val wavePath = Path()

	private var targetProgress = 0f
	private var displayProgress = 0f
	private var phase = 0f
	private var lastFrameMs = 0L
	private var animating = false

	private val tick = object : Runnable {
		override fun run() {
			if (!animating || visibility != VISIBLE) {
				animating = false
				return
			}
			val now = SystemClock.uptimeMillis()
			val dt = if (lastFrameMs == 0L) 16L else (now - lastFrameMs).coerceIn(0L, 40L)
			lastFrameMs = now
			// Smooth wave scroll + gentle progress interpolation
			phase += dt * 0.0068f
			displayProgress += (targetProgress - displayProgress) * 0.22f
			invalidate()
			postOnAnimation(this)
		}
	}

	var progress: Float
		get() = targetProgress
		set(value) {
			val clamped = value.coerceIn(0f, 1f)
			targetProgress = clamped
			if (clamped < displayProgress) displayProgress = clamped
			ensureAnimating()
			invalidate()
		}

	override fun onVisibilityChanged(changedView: View, visibility: Int) {
		super.onVisibilityChanged(changedView, visibility)
		if (visibility == VISIBLE) {
			ensureAnimating()
		} else {
			stopAnimating()
		}
	}

	override fun onAttachedToWindow() {
		super.onAttachedToWindow()
		if (visibility == VISIBLE) ensureAnimating()
	}

	override fun onDetachedFromWindow() {
		stopAnimating()
		super.onDetachedFromWindow()
	}

	private fun ensureAnimating() {
		if (!animating && isAttachedToWindow && visibility == VISIBLE) {
			animating = true
			lastFrameMs = 0L
			postOnAnimation(tick)
		}
	}

	private fun stopAnimating() {
		animating = false
		removeCallbacks(tick)
	}

	override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
		val desiredH = (14f * density).toInt() + paddingTop + paddingBottom
		val desiredW = (180f * density).toInt() + paddingLeft + paddingRight
		setMeasuredDimension(
			resolveSize(desiredW, widthMeasureSpec),
			resolveSize(desiredH, heightMeasureSpec),
		)
	}

	override fun onDraw(canvas: Canvas) {
		val pad = activePaint.strokeWidth / 2f + 1f
		val startX = paddingLeft + pad
		val endX = width - paddingRight - pad
		val totalW = (endX - startX).coerceAtLeast(1f)
		val cy = height / 2f

		val p = displayProgress.coerceIn(0f, 1f)
		val activeEnd = startX + totalW * p
		val gap = (5f * density).coerceAtMost(totalW * 0.05f)

		// Subtle flat remaining track
		val trackStart = if (p > 0.01f) (activeEnd + gap).coerceAtMost(endX) else startX
		if (trackStart < endX) {
			canvas.drawLine(trackStart, cy, endX, cy, trackPaint)
		}

		// Smooth flowing sinusoidal active wave track (flattens gently at 100%)
		if (p > 0.005f) {
			val amplitude = (2.6f * density) * (1f - ((p - 0.9f) / 0.1f).coerceIn(0f, 1f))
			val wavelength = 24f * density
			val freq = (2.0 * Math.PI / wavelength).toFloat()
			val step = (2f * density).coerceAtLeast(2f)

			wavePath.reset()
			var x = startX
			var first = true
			while (x <= activeEnd) {
				val y = cy + sin((x - startX) * freq - phase) * amplitude
				if (first) {
					wavePath.moveTo(x, y)
					first = false
				} else {
					wavePath.lineTo(x, y)
				}
				x += step
			}
			val endY = cy + sin((activeEnd - startX) * freq - phase) * amplitude
			wavePath.lineTo(activeEnd, endY)
			canvas.drawPath(wavePath, activePaint)
		}
	}
}
