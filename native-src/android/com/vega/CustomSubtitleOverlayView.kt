package com.vega

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.text.Cue
import com.facebook.react.bridge.ReadableMap

data class VegaSubtitleStyle(
    val fontSize: Int = 28,
    val paddingBottom: Int = 24,
    val opacity: Float = 0f,
    val subtitlesFollowVideo: Boolean = false,
    val textColor: String? = null,
    val fontFamily: String? = null,
    val edgeType: String? = "outline",
    val edgeColor: String? = null,
    val outlineWidth: Int = 2,
) {
    companion object {
        fun fromReadableMap(map: ReadableMap?): VegaSubtitleStyle {
            if (map == null) return VegaSubtitleStyle()
            return VegaSubtitleStyle(
                fontSize = if (map.hasKey("fontSize")) map.getInt("fontSize") else 28,
                paddingBottom = if (map.hasKey("paddingBottom")) map.getInt("paddingBottom") else 24,
                opacity = if (map.hasKey("opacity")) map.getDouble("opacity").toFloat() else 0f,
                subtitlesFollowVideo = if (map.hasKey("subtitlesFollowVideo")) {
                    map.getBoolean("subtitlesFollowVideo")
                } else {
                    false
                },
                textColor = if (map.hasKey("textColor")) map.getString("textColor") else null,
                fontFamily = if (map.hasKey("fontFamily")) map.getString("fontFamily") else null,
                edgeType = if (map.hasKey("edgeType")) map.getString("edgeType") else "outline",
                edgeColor = if (map.hasKey("edgeColor")) map.getString("edgeColor") else null,
                outlineWidth = if (map.hasKey("outlineWidth")) map.getInt("outlineWidth") else 2,
            )
        }
    }
}

/**
 * Custom subtitle canvas overlay rendered above Media3's PlayerView so subtitles
 * have consistent TV typography, outline/shadow edges, and screen-anchored
 * bottom padding regardless of aspect-ratio/resize mode.
 */
class CustomSubtitleOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var cues: List<Cue> = emptyList()
    private var style = VegaSubtitleStyle()

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
    }
    private val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setCues(newCues: List<Cue>) {
        cues = newCues
        postInvalidate()
    }

    fun setStyle(newStyle: VegaSubtitleStyle) {
        style = newStyle
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cues.isEmpty()) return

        val density = resources.displayMetrics.density
        val fontSizeSp = if (style.fontSize > 0) style.fontSize.toFloat() else 16f
        val textSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            fontSizeSp,
            resources.displayMetrics,
        )

        val typeface = when (style.fontFamily) {
            "sans-serif" -> Typeface.SANS_SERIF
            "serif" -> Typeface.SERIF
            "monospace" -> Typeface.MONOSPACE
            "casual" -> Typeface.create("casual", Typeface.NORMAL)
            "cursive" -> Typeface.create("cursive", Typeface.NORMAL)
            else -> Typeface.DEFAULT
        }

        textPaint.typeface = typeface
        textPaint.textSize = textSizePx
        strokePaint.typeface = typeface
        strokePaint.textSize = textSizePx

        val fgColor = parseColorOrDefault(style.textColor, Color.WHITE)
        val edColor = parseColorOrDefault(style.edgeColor, Color.BLACK)
        val bgAlpha = if (style.opacity in 0.0f..1.0f) (style.opacity * 255).toInt() else 0
        val edgeType = style.edgeType ?: "outline"
        val outlineWidthPx = style.outlineWidth.toFloat() * density
        val bottomPaddingPx = style.paddingBottom.toFloat() * density

        val contentFrame = (parent as? ViewGroup)?.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
        val followVideo = style.subtitlesFollowVideo &&
            contentFrame != null &&
            contentFrame.width > 0 &&
            contentFrame.height > 0

        val videoLeft = if (followVideo) contentFrame!!.left.toFloat() else 0f
        val videoTop = if (followVideo) contentFrame!!.top.toFloat() else 0f
        val videoWidth = if (followVideo) contentFrame!!.width.toFloat() else width.toFloat()
        val videoHeight = if (followVideo) contentFrame!!.height.toFloat() else height.toFloat()
        val videoBottom = if (followVideo) videoTop + videoHeight else height.toFloat()

        if (videoWidth <= 0f || videoHeight <= 0f) return

        val maxTextWidth = (videoWidth - (48f * density)).toInt().coerceAtLeast(10)

        for (cue in cues) {
            val text = cue.text ?: continue
            if (text.isEmpty()) continue

            textPaint.style = Paint.Style.FILL
            textPaint.color = fgColor

            val staticLayout = buildStaticLayout(text, textPaint, maxTextWidth)

            var minLineLeft = Float.MAX_VALUE
            var maxLineRight = Float.MIN_VALUE
            for (i in 0 until staticLayout.lineCount) {
                minLineLeft = minOf(minLineLeft, staticLayout.getLineLeft(i))
                maxLineRight = maxOf(maxLineRight, staticLayout.getLineRight(i))
            }
            if (minLineLeft > maxLineRight) {
                minLineLeft = 0f
                maxLineRight = staticLayout.width.toFloat()
            }

            val textHeight = staticLayout.height.toFloat()
            val padH = 12f * density
            val padV = 5f * density

            val x = videoLeft + (videoWidth - maxTextWidth) / 2f
            val boxLeft = x + minLineLeft - padH
            val boxRight = x + maxLineRight + padH
            val boxHeight = textHeight + padV * 2f
            val boxBottom = videoBottom - bottomPaddingPx - (4f * density)
            val boxTop = boxBottom - boxHeight
            val y = boxTop + padV

            if (bgAlpha > 0) {
                bgPaint.color = Color.argb(bgAlpha, 0, 0, 0)
                canvas.drawRoundRect(
                    RectF(boxLeft, boxTop, boxRight, boxBottom),
                    8f * density,
                    8f * density,
                    bgPaint,
                )
            }

            when (edgeType) {
                "outline" -> {
                    if (outlineWidthPx > 0f) {
                        strokePaint.strokeWidth = outlineWidthPx * 2f
                        strokePaint.color = edColor
                        val strokeLayout = buildStaticLayout(text, strokePaint, maxTextWidth)
                        canvas.save()
                        canvas.translate(x, y)
                        strokeLayout.draw(canvas)
                        canvas.restore()
                    }
                }
                "dropShadow" -> {
                    textPaint.setShadowLayer(
                        outlineWidthPx * 2f,
                        outlineWidthPx * 1.5f,
                        outlineWidthPx * 1.5f,
                        edColor,
                    )
                }
                "raised" -> drawOffsetShadow(canvas, text, edColor, maxTextWidth, x + outlineWidthPx, y + outlineWidthPx)
                "depressed" -> drawOffsetShadow(canvas, text, edColor, maxTextWidth, x - outlineWidthPx, y - outlineWidthPx)
            }

            textPaint.style = Paint.Style.FILL
            textPaint.color = fgColor
            canvas.save()
            canvas.translate(x, y)
            staticLayout.draw(canvas)
            canvas.restore()
            textPaint.clearShadowLayer()
        }
    }

    private fun drawOffsetShadow(
        canvas: Canvas,
        text: CharSequence,
        edgeColor: Int,
        maxTextWidth: Int,
        dx: Float,
        dy: Float,
    ) {
        val shadowPaint = TextPaint(textPaint).apply { color = edgeColor }
        val shadowLayout = buildStaticLayout(text, shadowPaint, maxTextWidth)
        canvas.save()
        canvas.translate(dx, dy)
        shadowLayout.draw(canvas)
        canvas.restore()
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        maxWidth: Int,
    ): StaticLayout {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.15f)
                .setIncludePad(false)
                .build()
        } else {
            @Suppress("DEPRECATION")
            StaticLayout(text, paint, maxWidth, Layout.Alignment.ALIGN_CENTER, 1.15f, 0f, false)
        }
    }

    private fun parseColorOrDefault(raw: String?, fallback: Int): Int {
        if (raw.isNullOrEmpty()) return fallback
        return try {
            Color.parseColor(raw)
        } catch (_: Exception) {
            fallback
        }
    }
}
