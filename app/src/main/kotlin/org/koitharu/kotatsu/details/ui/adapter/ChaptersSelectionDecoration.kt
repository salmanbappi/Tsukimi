package org.koitharu.kotatsu.details.ui.adapter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.ui.list.decor.AbstractSelectionItemDecoration
import org.koitharu.kotatsu.core.util.ext.getItem
import org.koitharu.kotatsu.core.util.ext.getThemeColor
import org.koitharu.kotatsu.details.ui.model.ChapterListItem
import androidx.appcompat.R as appcompatR
import com.google.android.material.R as materialR

class ChaptersSelectionDecoration(context: Context) : AbstractSelectionItemDecoration() {

	private val density = context.resources.displayMetrics.density
	private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
	private val pillRadius = 12f * density
	private val insetH = 8f * density
	private val insetV = 2f * density
	private val pillBounds = RectF()
	private val checkIcon = ContextCompat.getDrawable(context, materialR.drawable.ic_mtrl_checked_circle)
	private val iconSize = (22f * density).toInt()
	private val iconEndMargin = (20f * density).toInt()
	private val accentColor = context.getThemeColor(appcompatR.attr.colorPrimary, Color.RED)
	// Pure Google Material tonal selection fill (no harsh cyan wireframe border)
	private val fillColor = ColorUtils.setAlphaComponent(accentColor, 0x26)
	private val gridFillColor = ColorUtils.setAlphaComponent(accentColor, 0x33)

	init {
		paint.color = fillColor
		paint.style = Paint.Style.FILL
		hasBackground = true
		hasForeground = true
		isIncludeDecorAndMargins = false
		checkIcon?.setTint(accentColor)
	}

	override fun getItemId(parent: RecyclerView, child: View): Long {
		val holder = parent.getChildViewHolder(child) ?: return RecyclerView.NO_ID
		val item = holder.getItem(ChapterListItem::class.java) ?: return RecyclerView.NO_ID
		return item.chapter.id
	}

	override fun onDrawBackground(
		canvas: Canvas,
		parent: RecyclerView,
		child: View,
		bounds: RectF,
		state: RecyclerView.State,
	) {
		if (child is CardView) {
			return
		}
		pillBounds.set(
			bounds.left + insetH,
			bounds.top + insetV,
			bounds.right - insetH,
			bounds.bottom - insetV,
		)
		paint.color = fillColor
		paint.style = Paint.Style.FILL
		canvas.drawRoundRect(pillBounds, pillRadius, pillRadius, paint)
	}

	override fun onDrawForeground(
		canvas: Canvas,
		parent: RecyclerView,
		child: View,
		bounds: RectF,
		state: RecyclerView.State
	) {
		if (child !is CardView) {
			return
		}
		val isGridCard = bounds.width() < parent.width * 0.6f
		if (isGridCard) {
			val r = if (child.radius > 0f) child.radius else pillRadius
			pillBounds.set(bounds.left + insetV, bounds.top + insetV, bounds.right - insetV, bounds.bottom - insetV)
			paint.color = gridFillColor
			paint.style = Paint.Style.FILL
			canvas.drawRoundRect(pillBounds, r, r, paint)
			checkIcon?.run {
				val pad = (8f * density).toInt()
				setBounds(
					(pillBounds.right - iconSize - pad).toInt(),
					(pillBounds.top + pad).toInt(),
					(pillBounds.right - pad).toInt(),
					(pillBounds.top + pad + iconSize).toInt(),
				)
				draw(canvas)
			}
		} else {
			pillBounds.set(
				bounds.left + insetH,
				bounds.top + insetV,
				bounds.right - insetH,
				bounds.bottom - insetV,
			)
			val r = if (child.radius > 0f) child.radius else pillRadius
			paint.color = fillColor
			paint.style = Paint.Style.FILL
			canvas.drawRoundRect(pillBounds, r, r, paint)
			checkIcon?.run {
				val cy = pillBounds.centerY().toInt()
				val right = (bounds.right - iconEndMargin).toInt()
				setBounds(
					right - iconSize,
					cy - iconSize / 2,
					right,
					cy + iconSize / 2,
				)
				draw(canvas)
			}
		}
	}
}
