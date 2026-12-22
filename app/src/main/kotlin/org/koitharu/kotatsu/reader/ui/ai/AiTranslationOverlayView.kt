package org.koitharu.kotatsu.reader.ui.ai

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import org.koitharu.kotatsu.core.prefs.AppSettings
import kotlin.math.max
import kotlin.math.min

class AiTranslationOverlayView @JvmOverloads constructor(
	context: Context,
	attrs: AttributeSet? = null,
	defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

	private var blocks: List<TranslatedBlock> = emptyList()
	private var ssiv: SubsamplingScaleImageView? = null
	private var isSeamlessMode = false
	
	private var settings: AppSettings? = null
	
	// State tracking for smart invalidation
	private var lastScale = -1f
	private var lastCenterX = -1f
	private var lastCenterY = -1f
	
	init {
		setLayerType(LAYER_TYPE_NONE, null)
	}
	
	private val backgroundPaint = Paint().apply {
		color = Color.WHITE
		alpha = 250 
		style = Paint.Style.FILL
		isAntiAlias = true
	}
	
	private val seamlessPaint = Paint().apply {
		style = Paint.Style.FILL
		isAntiAlias = true
	}
	
	private val baseTextPaint = TextPaint().apply {
		color = Color.BLACK
		isAntiAlias = true
		typeface = Typeface.DEFAULT_BOLD
	}

	private data class PreparedBlock(
		val eraseRect: RectF,
		val bubbleRect: RectF,
		val picture: Picture,
		val backgroundColor: Int,
		val eraseCornerRadius: Float,
		val bubbleCornerRadius: Float,
	)
	private var preparedBlocks = mutableListOf<PreparedBlock>()

	fun setSettings(appSettings: AppSettings) {
		this.settings = appSettings
		isSeamlessMode = appSettings.isAiSeamlessTranslationEnabled
	}

	fun setTranslatedBlocks(newBlocks: List<TranslatedBlock>) {
		blocks = newBlocks.sortedByDescending { it.boundingBox.width() * it.boundingBox.height() }
		prepareLayouts()
		invalidate() // Start the smart redraw loop
	}

	fun clear() {
		blocks = emptyList()
		preparedBlocks.clear()
		invalidate()
	}

	fun setupWithSSIV(ssiv: SubsamplingScaleImageView) {
		this.ssiv = ssiv
	}

	private fun prepareLayouts() {
		preparedBlocks.clear()
		val pageW = ssiv?.sWidth ?: 0
		val pageH = ssiv?.sHeight ?: 0
		// Scale readable typography proportionally to actual page resolution so narrow bubbles
		// on high-res manga never shrink into microscopic text specks.
		val minTextSize = if (pageW > 0) (pageW * 0.017f).coerceIn(13f, 26f) else 13f
		val maxTextSize = if (pageW > 0) (pageW * 0.032f).coerceIn(22f, 44f) else 36f
		val minReadableW = if (pageW > 0) (pageW * 0.13f).coerceIn(90f, 210f) else 90f
		val maxPageBubbleW = if (pageW > 0) (pageW * 0.36f) else Float.MAX_VALUE
		
		for (block in blocks) {
			val text = block.text
			if (text.isBlank()) continue
			
			val eraseRect = block.boundingBox
			val fitRect = block.fitBounds
			val eraseW = eraseRect.width()
			val eraseH = eraseRect.height()
			val fitW = fitRect.width()
			val fitH = fitRect.height()
			
			if (eraseW <= 0 || eraseH <= 0 || fitW <= 0 || fitH <= 0) continue

			// Lay out text inside the contour-contained speech bubble interior (fitBounds) so text
			// dynamically scales UP to match real bubble proportions without ever crossing outlines.
			val padX = (fitW * 0.06f).coerceIn(5f, 16f)
			val padY = (fitH * 0.05f).coerceIn(4f, 14f)
			val hasExpandedInterior = fitW > eraseW * 1.15f
			val maxBubbleW = if (hasExpandedInterior) {
				fitW
			} else {
				max(eraseW * 1.35f, minReadableW).coerceAtMost(max(eraseW, maxPageBubbleW))
			}
			val availableWidth = (maxBubbleW - 2 * padX).toInt().coerceAtLeast(1)
			val rawAvailableHeight = max(fitH - 2 * padY, minTextSize * 2.2f)
			val availableHeight = (if (pageH > 0) min(rawAvailableHeight, pageH * 0.35f) else rawAvailableHeight)
				.toInt().coerceAtLeast(1)

			val words = text.split(Regex("\\s+"))
			
			// Auto-size font generously inside the real bubble interior for natural comic lettering
			var textSize = min(fitH * 0.34f, maxBubbleW * 0.26f).coerceIn(minTextSize, maxTextSize)
			val step = 1f
			
			var finalLayout: StaticLayout? = null

			val paint = TextPaint(baseTextPaint)

			while (textSize >= minTextSize) {
				paint.textSize = textSize
				val maxWordWidth = words.maxOfOrNull { paint.measureText(it) } ?: 0f
				
				if (maxWordWidth > availableWidth) {
					textSize -= step
					continue
				}

				val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, availableWidth)
					.setAlignment(Layout.Alignment.ALIGN_CENTER)
					.setLineSpacing(0f, 1.05f)
					.setIncludePad(false)
					.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)

				val layout = builder.build()
				if (layout.height <= availableHeight) {
					finalLayout = layout
					break
				}
				textSize -= step
			}

			if (finalLayout == null) {
				paint.textSize = minTextSize
				finalLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, availableWidth)
					.setAlignment(Layout.Alignment.ALIGN_CENTER)
					.setLineSpacing(0f, 1.05f)
					.setIncludePad(false)
					.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
					.build()
			}

			// Compute tight pill bounds around the actual rendered lines, centered inside the bubble
			// interior and strictly clamped so it never leaves an enclosed speech bubble outline.
			var maxLineW = 0f
			for (l in 0 until finalLayout.lineCount) {
				maxLineW = max(maxLineW, finalLayout.getLineWidth(l))
			}
			val tightW = (maxLineW + 2 * padX).coerceAtLeast(32f)
			val tightH = (finalLayout.height + 2 * padY).coerceAtLeast(24f)
			val cx = if (hasExpandedInterior) fitRect.centerX() else eraseRect.centerX()
			val cy = if (hasExpandedInterior) fitRect.centerY() else eraseRect.centerY()
			val fittedRect = RectF(
				cx - tightW / 2f,
				cy - tightH / 2f,
				cx + tightW / 2f,
				cy + tightH / 2f,
			)
			if (hasExpandedInterior) {
				if (fittedRect.left < fitRect.left) fittedRect.offset(fitRect.left - fittedRect.left, 0f)
				if (fittedRect.right > fitRect.right) fittedRect.offset(fitRect.right - fittedRect.right, 0f)
				if (fittedRect.top < fitRect.top) fittedRect.offset(0f, fitRect.top - fittedRect.top)
				if (fittedRect.bottom > fitRect.bottom) fittedRect.offset(0f, fitRect.bottom - fittedRect.bottom)
			}
			// Clamp pill cleanly inside page margins so edge bubbles never clip off-screen
			if (pageW > 0 && pageH > 0) {
				if (fittedRect.left < 0f) fittedRect.offset(-fittedRect.left, 0f)
				if (fittedRect.right > pageW.toFloat()) fittedRect.offset(pageW.toFloat() - fittedRect.right, 0f)
				if (fittedRect.top < 0f) fittedRect.offset(0f, -fittedRect.top)
				if (fittedRect.bottom > pageH.toFloat()) fittedRect.offset(0f, pageH.toFloat() - fittedRect.bottom)
			}
			val textOffsetX = (tightW - finalLayout.width) / 2f
			val textOffsetY = (tightH - finalLayout.height) / 2f

			// Crisp high-contrast text color based on background luminance
			val r = Color.red(block.backgroundColor)
			val g = Color.green(block.backgroundColor)
			val b = Color.blue(block.backgroundColor)
			val lum = 0.299 * r + 0.587 * g + 0.114 * b
			val textColor = if (lum > 150) Color.BLACK else Color.WHITE
			
			finalLayout.paint.style = Paint.Style.FILL
			finalLayout.paint.color = textColor

			val picture = Picture()
			val picCanvas = picture.beginRecording(tightW.toInt().coerceAtLeast(1), tightH.toInt().coerceAtLeast(1))
			picCanvas.translate(textOffsetX, textOffsetY)
			finalLayout.draw(picCanvas)
			picture.endRecording()

			preparedBlocks.add(PreparedBlock(
				eraseRect = eraseRect,
				bubbleRect = fittedRect,
				picture = picture,
				backgroundColor = block.backgroundColor,
				eraseCornerRadius = min(eraseW, eraseH) * 0.12f,
				bubbleCornerRadius = min(tightW, tightH) * 0.22f,
			))
		}
	}

	override fun onDraw(canvas: Canvas) {
		super.onDraw(canvas)
		val ssiv = this.ssiv ?: return
		if (!ssiv.isReady || preparedBlocks.isEmpty()) return

		val currentScale = ssiv.scale
		val center = ssiv.getCenter() ?: return
		
		// Use sourceToViewCoord(0,0) as a direct anchor to prevent coordinate drift/jitter
		val vOrigin = ssiv.sourceToViewCoord(0f, 0f) ?: return
		val tx = vOrigin.x
		val ty = vOrigin.y

		canvas.save()
		// Push transformation to GPU
		canvas.translate(tx, ty)
		canvas.scale(currentScale, currentScale)

		seamlessPaint.alpha = 255
		seamlessPaint.style = Paint.Style.FILL

		val count = preparedBlocks.size
		for (i in 0 until count) {
			val prep = preparedBlocks[i]
			
			// 1. Minimal erasure rect strictly covering original Japanese strokes
			seamlessPaint.color = prep.backgroundColor
			canvas.drawRoundRect(prep.eraseRect, prep.eraseCornerRadius, prep.eraseCornerRadius, seamlessPaint)
			// 2. Compact pill fitted tightly to the English text itself
			canvas.drawRoundRect(prep.bubbleRect, prep.bubbleCornerRadius, prep.bubbleCornerRadius, seamlessPaint)

			canvas.save()
			canvas.translate(prep.bubbleRect.left, prep.bubbleRect.top)
			canvas.drawPicture(prep.picture)
			canvas.restore()
		}
		
		canvas.restore()
		
		// Smart redraw check
		if (Math.abs(currentScale - lastScale) > 0.001f || 
			Math.abs(center.x - lastCenterX) > 0.5f || Math.abs(center.y - lastCenterY) > 0.5f) {
			lastScale = currentScale
			lastCenterX = center.x
			lastCenterY = center.y
			postInvalidateOnAnimation()
		}
	}
}
