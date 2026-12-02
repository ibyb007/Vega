package com.vega

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import coil.ImageLoader
import coil.dispose
import coil.request.ImageRequest
import com.facebook.react.modules.network.OkHttpClientProvider
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VegaPauseCastMember(
    val name: String,
    val character: String = "",
    val photo: String = "",
)

data class VegaPauseMetadata(
    val title: String = "",
    val logoUrl: String = "",
    val year: String = "",
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String = "",
    val description: String = "",
    val cast: List<VegaPauseCastMember> = emptyList(),
)

data class VegaOverlayOption(
    val title: String,
    val detail: String = "",
    val chips: List<String> = emptyList(),
    val selected: Boolean = false,
    val disabled: Boolean = false,
    val url: String = "",
)

data class VegaSubtitleAddonEntry(
    val id: String,
    val name: String,
)

data class VegaAddonSubtitleItem(
    val id: String,
    val title: String,
    val url: String,
)

data class VegaAddonSubtitlesState(
    val addonId: String? = null,
    val addonName: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val items: List<VegaAddonSubtitleItem> = emptyList(),
    val selectedTitle: String? = null,
)

data class VegaTrackItem(
    val index: Int,
    val title: String,
    val language: String,
    val mimeType: String,
    val bitrate: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val selected: Boolean = false,
)

interface VegaOverlayListener {
    fun onTogglePlayPause(nextPaused: Boolean)
    fun onUserSeek(targetSeconds: Double)
    fun onResizeModeChanged(mode: String)
    fun onSelectAudioTrack(index: Int, language: String, title: String)
    fun onSelectTextTrack(index: Int, disabled: Boolean)
    fun onSelectVideoTrack(mode: String, index: Int)
    fun onLoadSubtitleAddon(addonId: String)
    fun onSelectAddonSubtitle(addonId: String, index: Int)
    fun onSubtitleOffsetChanged(offsetMs: Int)
    fun onSelectServer(index: Int)
    fun onSelectQualitySource(index: Int)
    fun onAction(action: String)
    fun onVisibilityChanged(controlsVisible: Boolean, dialogOpen: Boolean)
    fun onRequestPlayerRelayout()
}

private enum class ActiveDialog {
    NONE,
    SUBTITLES,
    AUDIO,
    SERVER,
    QUALITY,
}

private enum class VegaIconKind {
    PLAY,
    PAUSE,
    REWIND,
    FORWARD,
    NEXT_EP,
    VLC,
    AUDIO,
    BOOST,
    SUBTITLES,
    SERVER,
    QUALITY,
    EPISODES,
    ASPECT,
    CHECK,
    CHEVRON_RIGHT,
    ARROW_LEFT,
}

private class VegaVectorIconDrawable(
    private val kind: VegaIconKind,
    private var iconColor: Int,
    private val sizePx: Int,
) : Drawable() {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.FILL
    }

    fun setIconColor(color: Int) {
        if (iconColor != color) {
            iconColor = color
            strokePaint.color = color
            fillPaint.color = color
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val s = min(w, h) / 24f
        val ox = b.left + (w - 24f * s) * 0.5f
        val oy = b.top + (h - 24f * s) * 0.5f
        strokePaint.strokeWidth = 2.0f * s

        canvas.save()
        canvas.translate(ox, oy)

        when (kind) {
            VegaIconKind.PLAY -> {
                val p = Path().apply {
                    moveTo(7f * s, 5f * s)
                    lineTo(19f * s, 12f * s)
                    lineTo(7f * s, 19f * s)
                    close()
                }
                canvas.drawPath(p, fillPaint)
            }
            VegaIconKind.PAUSE -> {
                canvas.drawRoundRect(RectF(6f * s, 5f * s, 10f * s, 19f * s), 1.2f * s, 1.2f * s, fillPaint)
                canvas.drawRoundRect(RectF(14f * s, 5f * s, 18f * s, 19f * s), 1.2f * s, 1.2f * s, fillPaint)
            }
            VegaIconKind.REWIND -> {
                val p1 = Path().apply {
                    moveTo(11f * s, 7f * s)
                    lineTo(4f * s, 12f * s)
                    lineTo(11f * s, 17f * s)
                    close()
                }
                val p2 = Path().apply {
                    moveTo(20f * s, 7f * s)
                    lineTo(13f * s, 12f * s)
                    lineTo(20f * s, 17f * s)
                    close()
                }
                canvas.drawPath(p1, fillPaint)
                canvas.drawPath(p2, fillPaint)
            }
            VegaIconKind.FORWARD -> {
                val p1 = Path().apply {
                    moveTo(4f * s, 7f * s)
                    lineTo(11f * s, 12f * s)
                    lineTo(4f * s, 17f * s)
                    close()
                }
                val p2 = Path().apply {
                    moveTo(13f * s, 7f * s)
                    lineTo(20f * s, 12f * s)
                    lineTo(13f * s, 17f * s)
                    close()
                }
                canvas.drawPath(p1, fillPaint)
                canvas.drawPath(p2, fillPaint)
            }
            VegaIconKind.NEXT_EP -> {
                val p = Path().apply {
                    moveTo(5f * s, 5f * s)
                    lineTo(15f * s, 12f * s)
                    lineTo(5f * s, 19f * s)
                    close()
                }
                canvas.drawPath(p, fillPaint)
                canvas.drawRoundRect(RectF(17f * s, 5f * s, 19.5f * s, 19f * s), 1f * s, 1f * s, fillPaint)
            }
            VegaIconKind.VLC -> {
                val cone = Path().apply {
                    moveTo(12f * s, 3.5f * s)
                    lineTo(17.5f * s, 18.5f * s)
                    lineTo(6.5f * s, 18.5f * s)
                    close()
                }
                canvas.drawPath(cone, strokePaint)
                canvas.drawLine(8.3f * s, 13.5f * s, 15.7f * s, 13.5f * s, strokePaint)
                canvas.drawLine(4.5f * s, 19.5f * s, 19.5f * s, 19.5f * s, strokePaint)
            }
            VegaIconKind.AUDIO -> {
                val speaker = Path().apply {
                    moveTo(4f * s, 9.5f * s)
                    lineTo(8f * s, 9.5f * s)
                    lineTo(13f * s, 5.5f * s)
                    lineTo(13f * s, 18.5f * s)
                    lineTo(8f * s, 14.5f * s)
                    lineTo(4f * s, 14.5f * s)
                    close()
                }
                canvas.drawPath(speaker, fillPaint)
                canvas.drawArc(RectF(13f * s, 8.5f * s, 17.5f * s, 15.5f * s), -55f, 110f, false, strokePaint)
                canvas.drawArc(RectF(13.5f * s, 5.5f * s, 21f * s, 18.5f * s), -55f, 110f, false, strokePaint)
            }
            VegaIconKind.BOOST -> {
                val bolt = Path().apply {
                    moveTo(13.5f * s, 3f * s)
                    lineTo(5.5f * s, 13.5f * s)
                    lineTo(11.5f * s, 13.5f * s)
                    lineTo(10.5f * s, 21f * s)
                    lineTo(18.5f * s, 10.5f * s)
                    lineTo(12.5f * s, 10.5f * s)
                    close()
                }
                canvas.drawPath(bolt, fillPaint)
            }
            VegaIconKind.SUBTITLES -> {
                // Rounded pill-box CC silhouette matching NuvioTV ic_player_subtitles.svg
                val box = Path().apply {
                    moveTo(1f * s, 12f * s)
                    cubicTo(1f * s, 5f * s, 2.5f * s, 4f * s, 12f * s, 4f * s)
                    cubicTo(21.5f * s, 4f * s, 23f * s, 5f * s, 23f * s, 12f * s)
                    cubicTo(23f * s, 19f * s, 21.5f * s, 20f * s, 12f * s, 20f * s)
                    cubicTo(2.5f * s, 20f * s, 1f * s, 19f * s, 1f * s, 12f * s)
                    close()
                }
                canvas.drawPath(box, strokePaint)

                val leftC = Path().apply {
                    moveTo(10f * s, 10f * s)
                    cubicTo(10f * s, 8.75f * s, 9f * s, 8f * s, 7.75f * s, 8f * s)
                    cubicTo(6.5f * s, 8f * s, 5.5f * s, 8.75f * s, 5.5f * s, 10f * s)
                    lineTo(5.5f * s, 14f * s)
                    cubicTo(5.5f * s, 15.25f * s, 6.5f * s, 16f * s, 7.75f * s, 16f * s)
                    cubicTo(9f * s, 16f * s, 10f * s, 15.25f * s, 10f * s, 14f * s)
                }
                canvas.drawPath(leftC, strokePaint)

                val rightC = Path().apply {
                    moveTo(18f * s, 10f * s)
                    cubicTo(18f * s, 8.75f * s, 17f * s, 8f * s, 15.75f * s, 8f * s)
                    cubicTo(14.5f * s, 8f * s, 13.5f * s, 8.75f * s, 13.5f * s, 10f * s)
                    lineTo(13.5f * s, 14f * s)
                    cubicTo(13.5f * s, 15.25f * s, 14.5f * s, 16f * s, 15.75f * s, 16f * s)
                    cubicTo(17f * s, 16f * s, 18f * s, 15.25f * s, 18f * s, 14f * s)
                }
                canvas.drawPath(rightC, strokePaint)
            }
            VegaIconKind.SERVER -> {
                canvas.drawRoundRect(RectF(4f * s, 4.5f * s, 20f * s, 10.5f * s), 2f * s, 2f * s, strokePaint)
                canvas.drawRoundRect(RectF(4f * s, 13.5f * s, 20f * s, 19.5f * s), 2f * s, 2f * s, strokePaint)
                canvas.drawCircle(7.5f * s, 7.5f * s, 1.1f * s, fillPaint)
                canvas.drawCircle(7.5f * s, 16.5f * s, 1.1f * s, fillPaint)
            }
            VegaIconKind.QUALITY -> {
                canvas.drawLine(4f * s, 7f * s, 20f * s, 7f * s, strokePaint)
                canvas.drawLine(4f * s, 12f * s, 20f * s, 12f * s, strokePaint)
                canvas.drawLine(4f * s, 17f * s, 20f * s, 17f * s, strokePaint)
                canvas.drawCircle(9f * s, 7f * s, 2f * s, fillPaint)
                canvas.drawCircle(15f * s, 12f * s, 2f * s, fillPaint)
                canvas.drawCircle(10f * s, 17f * s, 2f * s, fillPaint)
            }
            VegaIconKind.EPISODES -> {
                canvas.drawLine(8f * s, 7f * s, 20f * s, 7f * s, strokePaint)
                canvas.drawLine(8f * s, 12f * s, 20f * s, 12f * s, strokePaint)
                canvas.drawLine(8f * s, 17f * s, 20f * s, 17f * s, strokePaint)
                canvas.drawCircle(4.5f * s, 7f * s, 1.1f * s, fillPaint)
                canvas.drawCircle(4.5f * s, 12f * s, 1.1f * s, fillPaint)
                canvas.drawCircle(4.5f * s, 17f * s, 1.1f * s, fillPaint)
            }
            VegaIconKind.ASPECT -> {
                canvas.drawRoundRect(RectF(3.5f * s, 5.5f * s, 20.5f * s, 18.5f * s), 2f * s, 2f * s, strokePaint)
                val tl = Path().apply {
                    moveTo(7f * s, 11f * s)
                    lineTo(7f * s, 8.5f * s)
                    lineTo(9.5f * s, 8.5f * s)
                }
                val br = Path().apply {
                    moveTo(17f * s, 13f * s)
                    lineTo(17f * s, 15.5f * s)
                    lineTo(14.5f * s, 15.5f * s)
                }
                canvas.drawPath(tl, strokePaint)
                canvas.drawPath(br, strokePaint)
            }
            VegaIconKind.CHECK -> {
                val p = Path().apply {
                    moveTo(5.5f * s, 12.5f * s)
                    lineTo(10f * s, 17f * s)
                    lineTo(18.5f * s, 7.5f * s)
                }
                canvas.drawPath(p, strokePaint)
            }
            VegaIconKind.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    moveTo(9f * s, 6f * s)
                    lineTo(15f * s, 12f * s)
                    lineTo(9f * s, 18f * s)
                }
                canvas.drawPath(p, strokePaint)
            }
            VegaIconKind.ARROW_LEFT -> {
                val p = Path().apply {
                    moveTo(14f * s, 6f * s)
                    lineTo(8f * s, 12f * s)
                    lineTo(14f * s, 18f * s)
                }
                canvas.drawPath(p, strokePaint)
                canvas.drawLine(8.5f * s, 12f * s, 18.5f * s, 12f * s, strokePaint)
            }
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private class VegaSeekTrackView(
    context: Context,
    private val density: Float,
) : View(context) {

    var durationSec: Double = 0.0
        set(value) {
            field = max(0.0, value)
            invalidate()
        }

    var currentSec: Double = 0.0
        set(value) {
            field = max(0.0, value)
            invalidate()
        }

    var bufferedSec: Double = 0.0
        set(value) {
            field = max(0.0, value)
            invalidate()
        }

    var onTouchSeek: ((Double) -> Unit)? = null

    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(68, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val bufferedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A5CF6")
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A5CF6")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val trackRect = RectF()
    private val bufferedRect = RectF()
    private val activeRect = RectF()

    init {
        isFocusable = true
        isFocusableInTouchMode = false
        setOnFocusChangeListener { _, _ -> invalidate() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (durationSec <= 0.0) return false
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val pad = 8f * density
                val usableW = (width - pad * 2f).coerceAtLeast(1f)
                val ratio = ((event.x - pad) / usableW).coerceIn(0f, 1f)
                onTouchSeek?.invoke(ratio.toDouble() * durationSec)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val focused = isFocused
        val padX = 8f * density
        val trackHeight = (if (focused) 8f else 5f) * density
        val cy = h * 0.5f
        val left = padX
        val right = (w - padX).coerceAtLeast(left + 1f)
        val top = cy - trackHeight * 0.5f
        val bottom = cy + trackHeight * 0.5f
        val radius = trackHeight * 0.5f

        trackRect.set(left, top, right, bottom)
        canvas.drawRoundRect(trackRect, radius, radius, trackBgPaint)

        val dur = durationSec
        val span = right - left
        val bufRatio = if (dur > 0.0) (bufferedSec / dur).toFloat().coerceIn(0f, 1f) else 0f
        if (bufRatio > 0f) {
            bufferedRect.set(left, top, left + span * bufRatio, bottom)
            canvas.drawRoundRect(bufferedRect, radius, radius, bufferedPaint)
        }

        val curRatio = if (dur > 0.0) (currentSec / dur).toFloat().coerceIn(0f, 1f) else 0f
        val activeRight = left + span * curRatio
        if (curRatio > 0f) {
            activeRect.set(left, top, activeRight, bottom)
            canvas.drawRoundRect(activeRect, radius, radius, activePaint)
        }

        val thumbRadius = (if (focused) 8.5f else 5.5f) * density
        canvas.drawCircle(activeRight, cy, thumbRadius, thumbPaint)
        if (focused) {
            canvas.drawCircle(activeRight, cy, thumbRadius, thumbRingPaint)
        }
    }
}

private class VegaSubtitleDelaySliderView(
    context: Context,
    private val density: Float,
) : View(context) {

    var minDelayMs: Int = -180_000
    var maxDelayMs: Int = 180_000
    var delayMs: Int = 0
        set(value) {
            val clamped = value.coerceIn(minDelayMs, maxDelayMs)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var onTouchDelayMs: ((Int) -> Unit)? = null

    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(42, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val trackRect = RectF()
    private val tickRect = RectF()
    private val thumbRect = RectF()

    init {
        isFocusable = true
        isFocusableInTouchMode = false
        setOnFocusChangeListener { _, _ -> invalidate() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val thumbW = 22f * density
                val left = thumbW * 0.5f
                val usableW = (width - thumbW).coerceAtLeast(1f)
                val ratio = ((event.x - left) / usableW).coerceIn(0f, 1f)
                val rawMs = minDelayMs + ratio * (maxDelayMs - minDelayMs)
                val snappedMs = ((rawMs / 100f).roundToInt() * 100).coerceIn(minDelayMs, maxDelayMs)
                onTouchDelayMs?.invoke(snappedMs)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val focused = isFocused
        val accentColor = if (focused) Color.parseColor("#4AA3FF") else Color.WHITE
        val cy = h * 0.5f
        val thumbW = 22f * density
        val thumbH = 8f * density
        val trackH = 4f * density

        trackRect.set(0f, cy - trackH * 0.5f, w, cy + trackH * 0.5f)
        canvas.drawRoundRect(trackRect, trackH * 0.5f, trackH * 0.5f, trackBgPaint)

        tickPaint.color = Color.argb(if (focused) 140 else 64, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        val tickW = max(1f, density)
        for (i in 0..4) {
            val tickH = (if (i == 2) 13f else 9f) * density
            val tx = (w * i / 4f).coerceIn(tickW * 0.5f, w - tickW * 0.5f)
            tickRect.set(tx - tickW * 0.5f, cy - tickH * 0.5f, tx + tickW * 0.5f, cy + tickH * 0.5f)
            canvas.drawRect(tickRect, tickPaint)
        }

        val span = (maxDelayMs - minDelayMs).coerceAtLeast(1)
        val fraction = ((delayMs - minDelayMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        val thumbLeft = (w - thumbW) * fraction
        thumbPaint.color = Color.argb(242, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        thumbRect.set(thumbLeft, cy - thumbH * 0.5f, thumbLeft + thumbW, cy + thumbH * 0.5f)
        canvas.drawRoundRect(thumbRect, thumbH * 0.5f, thumbH * 0.5f, thumbPaint)
    }
}

private class MaxHeightScrollView(context: Context) : ScrollView(context) {
    var maxHeightPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val spec = if (maxHeightPx > 0) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val capped = if (mode == MeasureSpec.UNSPECIFIED) maxHeightPx else min(size, maxHeightPx)
            MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST)
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, spec)
    }
}

class VegaPlayerOverlayView(
    context: Context,
    private val listener: VegaOverlayListener,
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    // Feature state driven from VegaPlayerView / props
    var nativeControlsEnabled: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (!value) {
                    cancelPauseOverlay(requestRootFocus = false, notify = false)
                    hideSubtitleDelayOverlay(requestRootFocus = false, notify = false)
                    hideControlsInternal(requestRootFocus = false, notify = true)
                    hideSeekOverlay()
                }
                visibility = if (value) View.VISIBLE else View.GONE
            }
        }

    var overlaySuppressed: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (value) {
                    cancelPauseOverlay(requestRootFocus = false, notify = false)
                    hideSubtitleDelayOverlay(requestRootFocus = false, notify = false)
                    hideControlsInternal(requestRootFocus = false, notify = true)
                    hideSeekOverlay()
                } else if (nativeControlsEnabled) {
                    post { requestPlayerFocusIfUnfocused() }
                    schedulePauseOverlay()
                }
            }
        }

    private var mediaTitle: String = ""
    private var hasNextEpisode: Boolean = false
    private var hasEpisodes: Boolean = false
    private var audioBoostProfile: String = "off"
    private var resizeMode: String = "contain"
    private var selectedSourceQualityLabel: String = ""
    private var activeMediaUrl: String = ""
    private var hasLoadedPlayback: Boolean = false
    private var pauseMetadata: VegaPauseMetadata = VegaPauseMetadata()

    private var serverOptions: List<VegaOverlayOption> = emptyList()
    private var qualityOptions: List<VegaOverlayOption> = emptyList()
    private var subtitleAddons: List<VegaSubtitleAddonEntry> = emptyList()
    private var addonSubtitlesState: VegaAddonSubtitlesState = VegaAddonSubtitlesState()

    private var videoTracks: List<VegaTrackItem> = emptyList()
    private var audioTracks: List<VegaTrackItem> = emptyList()
    private var textTracks: List<VegaTrackItem> = emptyList()
    private var subtitleOffsetMs: Int = 0
    private var subtitleDelayOverlayVisible: Boolean = false
    private var subtitleDelayDialogValueView: TextView? = null

    private var isPaused: Boolean = false
    private var currentSec: Double = 0.0
    private var bufferedSec: Double = 0.0
    private var durationSec: Double = 0.0
    private var playbackRate: Float = 1.0f

    // Interactive HUD & Pause Overlay state
    private val activePillButtons = mutableSetOf<View>()
    private var controlsVisible: Boolean = false
    private var pauseOverlayVisible: Boolean = false
    private var selectedCastMember: VegaPauseCastMember? = null
    private val pauseCastChips = mutableListOf<TextView>()
    private var activeLogoUrlRequest: String = ""
    private var activeCastPhotoUrlRequest: String = ""
    private var activeDialog: ActiveDialog = ActiveDialog.NONE
    private var dialogAddonId: String? = null
    private var lastDialogTriggerView: View? = null

    // Continuous D-pad seek state
    private var seekOverlayVisible: Boolean = false
    private var lastSeekKeyTimeMs: Long = 0L
    private var seekStreak: Int = 0
    private var activeScrubSeconds: Double = 0.0
    private var scrubDisplayHoldUntilMs: Long = 0L
    private var lastSeekDeltaLabel: String = ""

    // Consumes matching BACK/CENTER ACTION_UP when ACTION_DOWN handled closing or opening UI
    private var consumedBackDown: Boolean = false
    private var consumedConfirmDown: Boolean = false

    // View references
    private val playerFocusAnchor: View
    private val pauseOverlayContainer: FrameLayout
    private val pauseOverlayFocusAnchor: View
    private val pauseClockText: TextView
    private val pauseMetaContainer: LinearLayout
    private val pauseLogoImage: ImageView
    private val pauseTitleText: TextView
    private val pauseMetaSubtitleText: TextView
    private val pauseEpisodeTitleText: TextView
    private val pauseDescText: TextView
    private val pauseCastLabel: TextView
    private val pauseCastScroll: HorizontalScrollView
    private val pauseCastRow: LinearLayout
    private val pauseCastDetailContainer: LinearLayout
    private val pauseCastBackBtn: TextView
    private val pauseCastPhotoFallback: TextView
    private val pauseCastPhotoImage: ImageView
    private val pauseCastDetailName: TextView
    private val pauseCastDetailRole: TextView

    private val topClockCard: LinearLayout
    private val clockTimeLeftText: TextView
    private val clockEndsAtText: TextView
    private val subtitleDelayCard: LinearLayout
    private val subtitleDelayValueText: TextView
    private val subtitleDelaySlider: VegaSubtitleDelaySliderView
    private val subtitleDelayResetBtn: TextView
    private val seekOverlayCard: LinearLayout
    private val seekOverlayIcon: ImageView
    private val seekOverlayTimeText: TextView
    private val seekOverlayDeltaText: TextView
    private val seekOverlayTrack: VegaSeekTrackView

    private val controlsContainer: LinearLayout
    private val titleText: TextView
    private val currentTimeText: TextView
    private val durationTimeText: TextView
    private val seekBarView: VegaSeekTrackView
    private val actionsScroll: HorizontalScrollView
    private val actionsRow: LinearLayout

    // Action buttons
    private val playPauseBtn: LinearLayout
    private val playPauseIcon: ImageView
    private val rewindBtn: LinearLayout
    private val forwardBtn: LinearLayout
    private val nextEpBtn: LinearLayout
    private val vlcBtn: LinearLayout
    private val audioBtn: LinearLayout
    private val audioBoostBtn: LinearLayout
    private val audioBoostText: TextView
    private val subtitlesBtn: LinearLayout
    private val subtitlesBtnIcon: ImageView
    private val serverBtn: LinearLayout
    private val qualityBtn: LinearLayout
    private val qualityBtnText: TextView
    private val episodesBtn: LinearLayout
    private val aspectBtn: LinearLayout
    private val aspectBtnText: TextView

    // Dialog views
    private val dialogBackdrop: FrameLayout
    private val dialogBox: LinearLayout
    private val dialogTitleText: TextView
    private val dialogSubtitleText: TextView
    private val dialogScroll: MaxHeightScrollView
    private val dialogList: LinearLayout

    private val inactivityHideRunnable = Runnable {
        if (activeDialog == ActiveDialog.NONE && controlsVisible) {
            hideControlsInternal(requestRootFocus = !overlaySuppressed, notify = true)
        }
    }

    private val seekOverlayHideRunnable = Runnable {
        hideSeekOverlay()
    }

    private val subtitleDelayHideRunnable = Runnable {
        if (subtitleDelayOverlayVisible) {
            hideSubtitleDelayOverlay(requestRootFocus = !overlaySuppressed && !controlsVisible, notify = true)
        }
    }

    private val clockTickRunnable = Runnable {
        updateTopClockOverlay()
    }

    private val pauseOverlayDelayRunnable = Runnable {
        if (canSchedulePauseOverlay() && !pauseOverlayVisible) {
            showPauseOverlay()
        }
    }

    private val pauseClockRunnable = Runnable {
        updatePauseClockText()
    }

    init {
        clipChildren = false
        clipToPadding = false
        visibility = View.GONE

        // Zero-size focus anchor so the video view holds D-pad focus when controls are hidden.
        playerFocusAnchor = View(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isFocusableInTouchMode = false
            layoutParams = LayoutParams(1, 1, Gravity.TOP or Gravity.START)
        }
        addView(playerFocusAnchor)

        // ---- NuvioTV-style "You're watching" Pause Overlay ----
        pauseOverlayContainer = FrameLayout(context).apply {
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            isFocusable = false
            isClickable = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        pauseOverlayFocusAnchor = View(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isFocusableInTouchMode = false
            layoutParams = LayoutParams(1, 1, Gravity.TOP or Gravity.START)
        }
        val pauseLeftScrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.argb(232, 0, 0, 0),
                    Color.argb(148, 0, 0, 0),
                    Color.argb(46, 0, 0, 0),
                ),
            )
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val pauseBottomScrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(32, 0, 0, 0),
                    Color.argb(92, 0, 0, 0),
                    Color.argb(236, 0, 0, 0),
                ),
            )
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        pauseClockText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setShadowLayer(6f, 0f, 2f, Color.argb(170, 0, 0, 0))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(32)
                rightMargin = dp(48)
            }
        }

        pauseMetaContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(dp(640), LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(48)
                bottomMargin = dp(48)
            }
        }
        val pauseWatchingLabel = TextView(context).apply {
            text = "You're watching"
            setTextColor(Color.parseColor("#B4B9C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        pauseLogoImage = ImageView(context).apply {
            visibility = View.GONE
            adjustViewBounds = true
            maxWidth = dp(340)
            maxHeight = dp(84)
            scaleType = ImageView.ScaleType.FIT_START
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(84)).apply {
                topMargin = dp(8)
            }
        }
        pauseTitleText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(6f, 0f, 2f, Color.argb(160, 0, 0, 0))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        pauseMetaSubtitleText = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        pauseEpisodeTitleText = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        pauseDescText = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#B4B9C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dpF(2), 1.0f)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        pauseCastLabel = TextView(context).apply {
            visibility = View.GONE
            text = "CAST"
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
        }
        pauseCastScroll = HorizontalScrollView(context).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        pauseCastRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), dp(4), dp(8), dp(4))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }
        pauseCastScroll.addView(pauseCastRow)

        pauseMetaContainer.addView(pauseWatchingLabel)
        pauseMetaContainer.addView(pauseLogoImage)
        pauseMetaContainer.addView(pauseTitleText)
        pauseMetaContainer.addView(pauseMetaSubtitleText)
        pauseMetaContainer.addView(pauseEpisodeTitleText)
        pauseMetaContainer.addView(pauseDescText)
        pauseMetaContainer.addView(pauseCastLabel)
        pauseMetaContainer.addView(pauseCastScroll)

        // Cast member detail sub-view (opened only when user selects a cast pill)
        pauseCastDetailContainer = LinearLayout(context).apply {
            visibility = View.GONE
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(dp(640), LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(48)
                bottomMargin = dp(48)
            }
        }
        pauseCastBackBtn = TextView(context).apply {
            id = View.generateViewId()
            text = "←  Back to details"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = buildPauseChipBg(focused = false)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            setOnFocusChangeListener { v, hasFocus ->
                v.background = buildPauseChipBg(focused = hasFocus)
                val s = if (hasFocus) 1.04f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(80L).start()
            }
            setOnClickListener {
                closeCastDetail()
            }
        }
        val pauseCastDetailRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(20)
            }
        }
        val castPhotoCard = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1B24"))
                cornerRadius = dpF(14)
                setStroke(dp(1), Color.argb(38, 255, 255, 255))
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpF(14))
                }
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(210))
        }
        pauseCastPhotoFallback = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#C4B5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        pauseCastPhotoImage = ImageView(context).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        castPhotoCard.addView(pauseCastPhotoFallback)
        castPhotoCard.addView(pauseCastPhotoImage)

        val castDetailTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(24)
            }
        }
        pauseCastDetailName = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        pauseCastDetailRole = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#B4B9C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        castDetailTextCol.addView(pauseCastDetailName)
        castDetailTextCol.addView(pauseCastDetailRole)
        pauseCastDetailRow.addView(castPhotoCard)
        pauseCastDetailRow.addView(castDetailTextCol)

        pauseCastDetailContainer.addView(pauseCastBackBtn)
        pauseCastDetailContainer.addView(pauseCastDetailRow)

        pauseOverlayContainer.addView(pauseOverlayFocusAnchor)
        pauseOverlayContainer.addView(pauseLeftScrim)
        pauseOverlayContainer.addView(pauseBottomScrim)
        pauseOverlayContainer.addView(pauseClockText)
        pauseOverlayContainer.addView(pauseMetaContainer)
        pauseOverlayContainer.addView(pauseCastDetailContainer)
        addView(pauseOverlayContainer)

        // ---- NuvioTV-style Top-Right Time Left & Ends-At Clock Overlay ----
        topClockCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            visibility = View.GONE
            isFocusable = false
            isClickable = false
            background = GradientDrawable().apply {
                setColor(Color.argb(128, 10, 10, 16))
                cornerRadius = dpF(12)
                setStroke(dp(1), Color.argb(26, 255, 255, 255))
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(24)
                rightMargin = dp(28)
            }
        }
        clockTimeLeftText = TextView(context).apply {
            setTextColor(Color.argb(245, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.END
            setShadowLayer(4f, 0f, 1f, Color.argb(160, 0, 0, 0))
        }
        clockEndsAtText = TextView(context).apply {
            setTextColor(Color.argb(200, 229, 231, 235))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT
            gravity = Gravity.END
            setShadowLayer(4f, 0f, 1f, Color.argb(160, 0, 0, 0))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        }
        topClockCard.addView(clockTimeLeftText)
        topClockCard.addView(clockEndsAtText)
        addView(topClockCard)

        // ---- Seek-Only Floating Overlay ----
        seekOverlayCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.argb(230, 14, 14, 20))
                cornerRadius = dpF(14)
                setStroke(dp(1), Color.argb(46, 255, 255, 255))
            }
            setPadding(dp(20), dp(12), dp(20), dp(12))
            layoutParams = LayoutParams(dp(420), LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(40)
            }
        }
        val seekTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        seekOverlayIcon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(10) }
        }
        seekOverlayTimeText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        seekOverlayDeltaText = TextView(context).apply {
            setTextColor(Color.parseColor("#A78BFA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekTopRow.addView(seekOverlayIcon)
        seekTopRow.addView(seekOverlayTimeText)
        seekTopRow.addView(seekOverlayDeltaText)

        seekOverlayTrack = VegaSeekTrackView(context, density).apply {
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(14)).apply {
                topMargin = dp(6)
            }
        }
        seekOverlayCard.addView(seekTopRow)
        seekOverlayCard.addView(seekOverlayTrack)
        addView(seekOverlayCard)

        // ---- NuvioTV-style Floating Top Subtitle Delay Overlay ----
        subtitleDelayCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable().apply {
                setColor(Color.argb(214, 15, 15, 18))
                cornerRadius = dpF(22)
                setStroke(dp(1), Color.argb(38, 255, 255, 255))
            }
            setPadding(dp(24), dp(18), dp(24), dp(16))
            elevation = dpF(10)
            layoutParams = LayoutParams(dp(520), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(28)
            }
        }
        val delayHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        val delayTitleTv = TextView(context).apply {
            text = "Subtitle Delay"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        subtitleDelayValueText = TextView(context).apply {
            text = formatSubtitleDelaySeconds(0)
            setTextColor(Color.argb(242, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
        }
        delayHeaderRow.addView(delayTitleTv)
        delayHeaderRow.addView(subtitleDelayValueText)

        subtitleDelaySlider = VegaSubtitleDelaySliderView(context, density).apply {
            id = View.generateViewId()
            minDelayMs = SUBTITLE_DELAY_MIN_MS
            maxDelayMs = SUBTITLE_DELAY_MAX_MS
            onTouchDelayMs = { targetMs ->
                setSubtitleDelayMs(targetMs)
                resetSubtitleDelayHideTimer()
            }
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(32)).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
        }
        subtitleDelaySlider.setOnFocusChangeListener { _, hasFocus ->
            subtitleDelaySlider.invalidate()
            if (hasFocus) resetSubtitleDelayHideTimer()
        }

        subtitleDelayResetBtn = TextView(context).apply {
            id = View.generateViewId()
            text = "Reset"
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = buildDelayResetBtnBg(focused = false)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        subtitleDelayResetBtn.setOnFocusChangeListener { v, hasFocus ->
            v.background = buildDelayResetBtnBg(focused = hasFocus)
            val s = if (hasFocus) 1.02f else 1.0f
            v.animate().scaleX(s).scaleY(s).setDuration(70L).start()
            if (hasFocus) resetSubtitleDelayHideTimer()
        }
        subtitleDelayResetBtn.setOnClickListener {
            resetSubtitleDelay()
            subtitleDelaySlider.requestFocus()
            resetSubtitleDelayHideTimer()
        }

        val delayHintTv = TextView(context).apply {
            text = "← / → Adjust 0.1s  ·  Back to close"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }

        subtitleDelaySlider.nextFocusDownId = subtitleDelayResetBtn.id
        subtitleDelaySlider.nextFocusUpId = subtitleDelaySlider.id
        subtitleDelaySlider.nextFocusLeftId = subtitleDelaySlider.id
        subtitleDelaySlider.nextFocusRightId = subtitleDelaySlider.id
        subtitleDelayResetBtn.nextFocusUpId = subtitleDelaySlider.id
        subtitleDelayResetBtn.nextFocusDownId = subtitleDelayResetBtn.id
        subtitleDelayResetBtn.nextFocusLeftId = subtitleDelayResetBtn.id
        subtitleDelayResetBtn.nextFocusRightId = subtitleDelayResetBtn.id

        subtitleDelayCard.addView(delayHeaderRow)
        subtitleDelayCard.addView(subtitleDelaySlider)
        subtitleDelayCard.addView(subtitleDelayResetBtn)
        subtitleDelayCard.addView(delayHintTv)
        addView(subtitleDelayCard)

        // ---- Bottom Controls Bar ----
        controlsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.argb(175, 10, 10, 14),
                    Color.argb(242, 10, 10, 14),
                ),
            )
            setPadding(dp(28), dp(42), dp(28), dp(22))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }

        titleText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        controlsContainer.addView(titleText)

        val seekRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        currentTimeText = TextView(context).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
        }
        seekBarView = VegaSeekTrackView(context, density).apply {
            id = View.generateViewId()
            onTouchSeek = { target -> performAbsoluteSeek(target, showSeekPopup = false) }
            layoutParams = LinearLayout.LayoutParams(0, dp(28), 1f).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
            }
        }
        durationTimeText = TextView(context).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("monospace", Typeface.NORMAL)
        }
        seekRow.addView(currentTimeText)
        seekRow.addView(seekBarView)
        seekRow.addView(durationTimeText)
        controlsContainer.addView(seekRow)

        actionsScroll = HorizontalScrollView(context).apply {
            isFocusable = false
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        actionsScroll.addView(actionsRow)
        controlsContainer.addView(actionsScroll)

        // Build all action buttons
        playPauseIcon = ImageView(context)
        playPauseBtn = createControlButton(
            iconView = playPauseIcon,
            labelView = null,
            isCircularOrIconOnly = true,
            onClick = { togglePlayPause() },
        )
        rewindBtn = createControlButton(
            iconKind = VegaIconKind.REWIND,
            label = null,
            isCircularOrIconOnly = true,
            onClick = { stepSeek(direction = -1, showSeekPopup = false) },
        )
        forwardBtn = createControlButton(
            iconKind = VegaIconKind.FORWARD,
            label = null,
            isCircularOrIconOnly = true,
            onClick = { stepSeek(direction = 1, showSeekPopup = false) },
        )
        nextEpBtn = createControlButton(
            iconKind = VegaIconKind.NEXT_EP,
            label = "Next Ep",
            onClick = {
                hideControlsInternal(requestRootFocus = true, notify = true)
                listener.onAction("nextEpisode")
            },
        )
        vlcBtn = createControlButton(
            iconKind = VegaIconKind.VLC,
            label = "VLC",
            customTextColor = Color.parseColor("#F59E0B"),
            customBgColor = Color.argb(38, 245, 158, 11),
            onClick = {
                hideControlsInternal(requestRootFocus = true, notify = true)
                listener.onAction("vlc")
            },
        )
        audioBtn = createControlButton(
            iconKind = VegaIconKind.AUDIO,
            label = "Audio",
            onClick = { openDialog(ActiveDialog.AUDIO, audioBtn) },
        )
        val boostRefs = createDynamicPillButton(VegaIconKind.BOOST, "Boost") {
            resetInactivityTimer()
            listener.onAction("cycleAudioBoost")
        }
        audioBoostBtn = boostRefs.container
        audioBoostText = boostRefs.textView

        subtitlesBtnIcon = ImageView(context)
        subtitlesBtn = createControlButton(
            iconKind = VegaIconKind.SUBTITLES,
            iconView = subtitlesBtnIcon,
            label = null,
            labelView = null,
            isCircularOrIconOnly = true,
            onClick = { openDialog(ActiveDialog.SUBTITLES, subtitlesBtn) },
        )

        serverBtn = createControlButton(
            iconKind = VegaIconKind.SERVER,
            label = "Server",
            onClick = { openDialog(ActiveDialog.SERVER, serverBtn) },
        )
        val qualRefs = createDynamicPillButton(VegaIconKind.QUALITY, "Auto") {
            openDialog(ActiveDialog.QUALITY, qualityBtn)
        }
        qualityBtn = qualRefs.container
        qualityBtnText = qualRefs.textView

        episodesBtn = createControlButton(
            iconKind = VegaIconKind.EPISODES,
            label = "Episodes",
            onClick = {
                hideControlsInternal(requestRootFocus = false, notify = true)
                listener.onAction("episodes")
            },
        )
        val aspectRefs = createDynamicPillButton(VegaIconKind.ASPECT, "Fit") {
            cycleAspectRatio()
        }
        aspectBtn = aspectRefs.container
        aspectBtnText = aspectRefs.textView

        val allButtons = listOf(
            playPauseBtn,
            rewindBtn,
            forwardBtn,
            nextEpBtn,
            vlcBtn,
            audioBtn,
            audioBoostBtn,
            subtitlesBtn,
            serverBtn,
            qualityBtn,
            episodesBtn,
            aspectBtn,
        )
        allButtons.forEach { actionsRow.addView(it) }

        addView(controlsContainer)

        // ---- Picker Dialog Backdrop & Card ----
        dialogBackdrop = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.argb(128, 0, 0, 0))
            isClickable = true
            isFocusable = false
            setOnClickListener { closeDialog() }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        dialogBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 19, 19, 26))
                cornerRadius = dpF(18)
                setStroke(dp(1), Color.argb(42, 255, 255, 255))
            }
            setPadding(dp(20), dp(18), dp(20), dp(14))
            elevation = dpF(12)
            layoutParams = LayoutParams(dp(560), LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }

        dialogTitleText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        dialogSubtitleText = TextView(context).apply {
            setTextColor(Color.parseColor("#B4B9C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        }
        val divider = View(context).apply {
            setBackgroundColor(Color.argb(30, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(12)
                bottomMargin = dp(10)
            }
        }
        dialogScroll = MaxHeightScrollView(context).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = true
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        dialogList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        dialogScroll.addView(dialogList)

        dialogBox.addView(dialogTitleText)
        dialogBox.addView(dialogSubtitleText)
        dialogBox.addView(divider)
        dialogBox.addView(dialogScroll)
        dialogBackdrop.addView(dialogBox)
        addView(dialogBackdrop)

        updateButtonsAppearance()
        rebuildButtonFocusChain()
    }

    // ---- Public Prop & Player State Sync ------------------------------------

    fun setMetadata(
        title: String,
        hasNextEpisode: Boolean,
        hasEpisodes: Boolean,
        audioBoostProfile: String,
        resizeMode: String,
        selectedQualityLabel: String,
        activeUrl: String,
    ) {
        this.mediaTitle = title
        this.hasNextEpisode = hasNextEpisode
        this.hasEpisodes = hasEpisodes
        this.audioBoostProfile = audioBoostProfile.ifBlank { "off" }
        this.resizeMode = resizeMode.ifBlank { "contain" }
        this.selectedSourceQualityLabel = selectedQualityLabel
        this.activeMediaUrl = activeUrl

        titleText.text = mediaTitle
        updateButtonsAppearance()
        rebuildButtonFocusChain()
        listener.onRequestPlayerRelayout()
    }

    fun setSourceOptions(
        servers: List<VegaOverlayOption>,
        qualities: List<VegaOverlayOption>,
        addons: List<VegaSubtitleAddonEntry>,
        addonState: VegaAddonSubtitlesState,
    ) {
        this.serverOptions = servers
        this.qualityOptions = qualities
        this.subtitleAddons = addons
        this.addonSubtitlesState = addonState

        updateButtonsAppearance()
        rebuildButtonFocusChain()

        if (activeDialog == ActiveDialog.SERVER ||
            activeDialog == ActiveDialog.QUALITY ||
            activeDialog == ActiveDialog.SUBTITLES
        ) {
            renderActiveDialog()
        }
        listener.onRequestPlayerRelayout()
    }

    fun setPauseMetadata(meta: VegaPauseMetadata) {
        this.pauseMetadata = meta
        if (selectedCastMember != null) {
            val match = meta.cast.firstOrNull {
                it.name == selectedCastMember?.name && it.character == selectedCastMember?.character
            }
            if (match == null) {
                selectedCastMember = null
            }
        }
        bindPauseMetadataViews()
        if (pauseOverlayVisible) {
            if (selectedCastMember == null) {
                renderPauseLogo()
            } else {
                selectedCastMember?.let { renderCastDetail(it) }
            }
        }
    }

    fun setHasLoadedPlayback(loaded: Boolean) {
        this.hasLoadedPlayback = loaded
        if (!loaded) {
            cancelPauseOverlay(requestRootFocus = false, notify = true)
        } else if (isPaused) {
            schedulePauseOverlay()
        }
    }

    fun updatePlaybackState(
        paused: Boolean,
        positionSec: Double,
        bufferedSec: Double,
        durationSec: Double,
    ) {
        val pausedChanged = this.isPaused != paused
        this.isPaused = paused
        if (durationSec > 0.0) {
            this.durationSec = durationSec
        }
        val now = SystemClock.uptimeMillis()
        val displaySec = if (now < scrubDisplayHoldUntilMs) activeScrubSeconds else max(0.0, positionSec)
        this.currentSec = displaySec
        this.bufferedSec = max(0.0, bufferedSec)

        if (pausedChanged) {
            updatePlayPauseButtonIcon()
            if (paused) {
                schedulePauseOverlay()
            } else {
                cancelPauseOverlay(
                    requestRootFocus = !overlaySuppressed && !controlsVisible && activeDialog == ActiveDialog.NONE,
                    notify = true,
                )
            }
        }

        seekBarView.durationSec = this.durationSec
        seekBarView.currentSec = this.currentSec
        seekBarView.bufferedSec = this.bufferedSec
        currentTimeText.text = formatTime(this.currentSec)
        durationTimeText.text = formatTime(this.durationSec)

        if (seekOverlayVisible) {
            seekOverlayTrack.durationSec = this.durationSec
            seekOverlayTrack.currentSec = this.currentSec
            seekOverlayTrack.bufferedSec = this.bufferedSec
            seekOverlayTimeText.text = "${formatTime(this.currentSec)} / ${formatTime(this.durationSec)}"
        }
        if (controlsVisible) {
            updateTopClockOverlay()
        }
    }

    fun setPlaybackRate(rate: Float) {
        if (rate > 0f && this.playbackRate != rate) {
            this.playbackRate = rate
            if (controlsVisible) {
                updateTopClockOverlay()
            }
        }
    }

    fun updateTracks(
        videos: List<VegaTrackItem>,
        audios: List<VegaTrackItem>,
        texts: List<VegaTrackItem>,
    ) {
        this.videoTracks = videos
        this.audioTracks = audios
        this.textTracks = texts

        updateButtonsAppearance()
        rebuildButtonFocusChain()

        if (activeDialog == ActiveDialog.SUBTITLES ||
            activeDialog == ActiveDialog.AUDIO ||
            activeDialog == ActiveDialog.QUALITY
        ) {
            renderActiveDialog()
        }
    }

    fun setSubtitleOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
        if (this.subtitleOffsetMs == clamped) return
        this.subtitleOffsetMs = clamped
        refreshSubtitleDelayViews()
        updateButtonsAppearance()
    }

    fun showControls() {
        if (!nativeControlsEnabled || overlaySuppressed) return
        hideSeekOverlay()
        hideSubtitleDelayOverlay(requestRootFocus = false, notify = false)
        hidePauseOverlay(requestRootFocus = false, notify = false)
        if (!controlsVisible) {
            controlsVisible = true
            controlsContainer.visibility = View.VISIBLE
            notifyVisibilityChanged()
            listener.onRequestPlayerRelayout()
        } else {
            notifyVisibilityChanged()
        }
        rebuildButtonFocusChain()
        resetInactivityTimer()
        updateTopClockOverlay()
        if (activeDialog == ActiveDialog.NONE) {
            playPauseBtn.requestFocus()
        }
        post {
            if (controlsVisible && activeDialog == ActiveDialog.NONE) {
                playPauseBtn.requestFocus()
            }
        }
    }

    fun hideControls() {
        if (activeDialog != ActiveDialog.NONE) {
            closeDialog()
        }
        hideSubtitleDelayOverlay(requestRootFocus = false, notify = false)
        hideControlsInternal(requestRootFocus = !overlaySuppressed && !pauseOverlayVisible, notify = true)
    }

    fun requestPlayerFocusIfUnfocused() {
        if (!nativeControlsEnabled || overlaySuppressed) return
        if (activeDialog == ActiveDialog.NONE &&
            !subtitleDelayOverlayVisible &&
            !pauseOverlayVisible &&
            !controlsVisible &&
            !hasFocus()
        ) {
            playerFocusAnchor.requestFocus()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (nativeControlsEnabled && !overlaySuppressed) {
            post { requestPlayerFocusIfUnfocused() }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        handler.removeCallbacks(inactivityHideRunnable)
        handler.removeCallbacks(seekOverlayHideRunnable)
        handler.removeCallbacks(subtitleDelayHideRunnable)
        handler.removeCallbacks(clockTickRunnable)
        handler.removeCallbacks(pauseOverlayDelayRunnable)
        handler.removeCallbacks(pauseClockRunnable)
        pauseLogoImage.dispose()
        pauseCastPhotoImage.dispose()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            val targetWidth = min(dp(580), (w * 0.78f).roundToInt()).coerceAtLeast(dp(340))
            val targetMaxScrollHeight = (h * 0.65f).roundToInt().coerceAtLeast(dp(180))
            val lp = dialogBox.layoutParams as? LayoutParams
            if (lp != null && (lp.width != targetWidth || lp.height != LayoutParams.WRAP_CONTENT)) {
                lp.width = targetWidth
                lp.height = LayoutParams.WRAP_CONTENT
                dialogBox.layoutParams = lp
            }
            dialogBox.minimumWidth = targetWidth
            dialogScroll.maxHeightPx = targetMaxScrollHeight
            dialogScroll.requestLayout()

            val delayTargetWidth = min(dp(640), (w * 0.60f).roundToInt()).coerceAtLeast(dp(360))
            val delayLp = subtitleDelayCard.layoutParams as? LayoutParams
            if (delayLp != null && delayLp.width != delayTargetWidth) {
                delayLp.width = delayTargetWidth
                subtitleDelayCard.layoutParams = delayLp
            }

            val pauseMetaTargetWidth = (w * 0.62f).roundToInt().coerceAtLeast(dp(360))
            val pauseMetaLp = pauseMetaContainer.layoutParams as? LayoutParams
            if (pauseMetaLp != null && pauseMetaLp.width != pauseMetaTargetWidth) {
                pauseMetaLp.width = pauseMetaTargetWidth
                pauseMetaContainer.layoutParams = pauseMetaLp
            }
            val pauseCastLp = pauseCastDetailContainer.layoutParams as? LayoutParams
            if (pauseCastLp != null && pauseCastLp.width != pauseMetaTargetWidth) {
                pauseCastLp.width = pauseMetaTargetWidth
                pauseCastDetailContainer.layoutParams = pauseCastLp
            }
        }
    }

    // ---- D-Pad & Remote Key Handling ---------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!nativeControlsEnabled || overlaySuppressed) {
            return super.dispatchKeyEvent(event)
        }

        val keyCode = event.keyCode

        // Intercept BACK cleanly across dialog -> controls -> seekOverlay -> exit player.
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount > 0) {
                    consumedBackDown = true
                    return true
                }
                when {
                    activeDialog == ActiveDialog.SUBTITLES && dialogAddonId != null -> {
                        dialogAddonId = null
                        renderActiveDialog()
                        consumedBackDown = true
                        return true
                    }
                    activeDialog != ActiveDialog.NONE -> {
                        closeDialog()
                        consumedBackDown = true
                        return true
                    }
                    subtitleDelayOverlayVisible -> {
                        hideSubtitleDelayOverlay(requestRootFocus = true, notify = true)
                        consumedBackDown = true
                        return true
                    }
                    pauseOverlayVisible && selectedCastMember != null -> {
                        closeCastDetail()
                        consumedBackDown = true
                        return true
                    }
                    pauseOverlayVisible -> {
                        hidePauseOverlay(requestRootFocus = true, notify = true)
                        consumedBackDown = true
                        return true
                    }
                    controlsVisible -> {
                        hideControlsInternal(requestRootFocus = true, notify = true)
                        consumedBackDown = true
                        return true
                    }
                    seekOverlayVisible -> {
                        hideSeekOverlay()
                        consumedBackDown = true
                        return true
                    }
                    else -> {
                        consumedBackDown = false
                        return false
                    }
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                if (consumedBackDown) {
                    consumedBackDown = false
                    return true
                }
                return false
            }
        }

        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        ) {
            if (event.action == KeyEvent.ACTION_UP && consumedConfirmDown) {
                consumedConfirmDown = false
                return true
            }
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }

        // Dedicated media remote keys work regardless of overlay state.
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                togglePlayPause()
                if (controlsVisible) resetInactivityTimer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isPaused) togglePlayPause()
                if (controlsVisible) resetInactivityTimer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (!isPaused) togglePlayPause()
                if (controlsVisible) resetInactivityTimer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                stepSeek(direction = 1, showSeekPopup = !controlsVisible)
                if (controlsVisible) resetInactivityTimer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                stepSeek(direction = -1, showSeekPopup = !controlsVisible)
                if (controlsVisible) resetInactivityTimer()
                return true
            }
        }

        // NuvioTV-style Subtitle Delay overlay owns Left/Right/Up/Down/Reset while visible.
        if (subtitleDelayOverlayVisible) {
            resetSubtitleDelayHideTimer()
            if (subtitleDelayResetBtn.isFocused) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        subtitleDelaySlider.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        resetSubtitleDelay()
                        subtitleDelaySlider.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_DOWN -> return true
                }
            } else {
                if (!subtitleDelaySlider.isFocused) {
                    subtitleDelaySlider.requestFocus()
                }
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        adjustSubtitleDelay(-SUBTITLE_DELAY_STEP_MS)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        adjustSubtitleDelay(SUBTITLE_DELAY_STEP_MS)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        subtitleDelayResetBtn.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> return true
                }
            }
            return true
        }

        // Modal dialog owns D-pad navigation exclusively while open.
        if (activeDialog != ActiveDialog.NONE) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // NuvioTV-style "You're watching" Pause Overlay owns D-pad while visible.
        if (pauseOverlayVisible) {
            if (selectedCastMember != null) {
                return when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (event.repeatCount == 0) {
                            consumedConfirmDown = true
                            closeCastDetail()
                        }
                        true
                    }
                    else -> {
                        if (!pauseCastBackBtn.isFocused) pauseCastBackBtn.requestFocus()
                        true
                    }
                }
            }

            val focusedChipIdx = pauseCastChips.indexOfFirst { it.isFocused }
            if (focusedChipIdx >= 0) {
                return when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        pauseOverlayFocusAnchor.requestFocus()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (focusedChipIdx > 0) {
                            val nextChip = pauseCastChips[focusedChipIdx - 1]
                            nextChip.requestFocus()
                            ensureCastChipVisible(nextChip)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (focusedChipIdx + 1 < pauseCastChips.size) {
                            val nextChip = pauseCastChips[focusedChipIdx + 1]
                            nextChip.requestFocus()
                            ensureCastChipVisible(nextChip)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (event.repeatCount == 0) {
                            consumedConfirmDown = true
                            pauseCastChips[focusedChipIdx].performClick()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> true
                    else -> true
                }
            }

            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    hidePauseOverlay(requestRootFocus = false, notify = true)
                    showControls()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (pauseCastChips.isNotEmpty()) {
                        pauseCastChips[0].requestFocus()
                        ensureCastChipVisible(pauseCastChips[0])
                    } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        hidePauseOverlay(requestRootFocus = false, notify = true)
                        showControls()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (pauseCastChips.isNotEmpty()) {
                        pauseCastChips[0].requestFocus()
                        ensureCastChipVisible(pauseCastChips[0])
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount > 0) {
                        consumedConfirmDown = true
                        return true
                    }
                    consumedConfirmDown = true
                    hidePauseOverlay(requestRootFocus = true, notify = true)
                    if (isPaused) {
                        togglePlayPause()
                    }
                    true
                }
                else -> true
            }
        }

        // Controls hidden -> OK toggles play/pause immediately; L/R seeks; Up/Down shows controls bar.
        if (!controlsVisible) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    stepSeek(direction = -1, showSeekPopup = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    stepSeek(direction = 1, showSeekPopup = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount > 0) {
                        consumedConfirmDown = true
                        return true
                    }
                    togglePlayPause()
                    if (isPaused) {
                        consumedConfirmDown = true
                        showControls()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    showControls()
                    true
                }
                else -> super.dispatchKeyEvent(event)
            }
        }

        // Controls visible -> keep inactivity timer alive and support seekbar scrubbing on L/R.
        resetInactivityTimer()
        if (seekBarView.isFocused) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    stepSeek(direction = -1, showSeekPopup = false)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    stepSeek(direction = 1, showSeekPopup = false)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    playPauseBtn.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> return true
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    togglePlayPause()
                    return true
                }
            }
        } else {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (durationSec > 0.0) {
                    seekBarView.requestFocus()
                    return true
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    // ---- Playback / Seek State Machine -------------------------------------

    private fun togglePlayPause() {
        val nextPaused = !isPaused
        isPaused = nextPaused
        updatePlayPauseButtonIcon()
        if (nextPaused) {
            schedulePauseOverlay()
        } else {
            cancelPauseOverlay(
                requestRootFocus = !overlaySuppressed && !controlsVisible && activeDialog == ActiveDialog.NONE,
                notify = true,
            )
        }
        listener.onTogglePlayPause(nextPaused)
    }

    private fun stepSeek(direction: Int, showSeekPopup: Boolean) {
        if (pauseOverlayVisible) {
            hidePauseOverlay(requestRootFocus = !controlsVisible && !overlaySuppressed, notify = true)
        }
        if (isPaused) {
            schedulePauseOverlay()
        }
        val now = SystemClock.uptimeMillis()
        val isRapid = now - lastSeekKeyTimeMs < 480L
        seekStreak = if (isRapid) seekStreak + 1 else 1
        lastSeekKeyTimeMs = now

        val stepSeconds = when {
            seekStreak > 8 -> 45.0
            seekStreak > 4 -> 25.0
            else -> 10.0
        }
        val baseSeconds = if (now < scrubDisplayHoldUntilMs) activeScrubSeconds else currentSec
        val target = (baseSeconds + direction * stepSeconds)
            .let { if (durationSec > 0.0) it.coerceIn(0.0, durationSec) else it.coerceAtLeast(0.0) }

        val prefix = if (direction > 0) "+" else "-"
        lastSeekDeltaLabel = "$prefix${stepSeconds.roundToInt()}s"

        performAbsoluteSeek(target, showSeekPopup, isForward = direction > 0)
    }

    private fun performAbsoluteSeek(
        targetSeconds: Double,
        showSeekPopup: Boolean,
        isForward: Boolean = targetSeconds >= currentSec,
    ) {
        val clamped = if (durationSec > 0.0) targetSeconds.coerceIn(0.0, durationSec) else max(0.0, targetSeconds)
        activeScrubSeconds = clamped
        scrubDisplayHoldUntilMs = SystemClock.uptimeMillis() + 900L
        currentSec = clamped

        seekBarView.durationSec = durationSec
        seekBarView.currentSec = clamped
        currentTimeText.text = formatTime(clamped)

        listener.onUserSeek(clamped)

        if (showSeekPopup && !controlsVisible) {
            seekOverlayVisible = true
            seekOverlayIcon.setImageDrawable(
                VegaVectorIconDrawable(
                    if (isForward) VegaIconKind.FORWARD else VegaIconKind.REWIND,
                    Color.parseColor("#8A5CF6"),
                    dp(20),
                ),
            )
            seekOverlayTimeText.text = "${formatTime(clamped)} / ${formatTime(durationSec)}"
            seekOverlayDeltaText.text = lastSeekDeltaLabel
            seekOverlayTrack.durationSec = durationSec
            seekOverlayTrack.currentSec = clamped
            seekOverlayTrack.bufferedSec = bufferedSec
            seekOverlayCard.visibility = View.VISIBLE

            handler.removeCallbacks(seekOverlayHideRunnable)
            handler.postDelayed(seekOverlayHideRunnable, 1600L)
            listener.onRequestPlayerRelayout()
        }
    }

    private fun hideSeekOverlay() {
        handler.removeCallbacks(seekOverlayHideRunnable)
        if (seekOverlayVisible) {
            seekOverlayVisible = false
            seekOverlayCard.visibility = View.GONE
            lastSeekDeltaLabel = ""
        }
    }

    private fun resetInactivityTimer() {
        handler.removeCallbacks(inactivityHideRunnable)
        if (controlsVisible && activeDialog == ActiveDialog.NONE) {
            handler.postDelayed(inactivityHideRunnable, 3500L)
        }
        if (isPaused) {
            schedulePauseOverlay()
        }
    }

    private fun hideControlsInternal(requestRootFocus: Boolean, notify: Boolean) {
        handler.removeCallbacks(inactivityHideRunnable)
        val wasVisible = controlsVisible
        controlsVisible = false
        controlsContainer.visibility = View.GONE
        updateTopClockOverlay()
        if (requestRootFocus && nativeControlsEnabled && !overlaySuppressed && !pauseOverlayVisible) {
            post { playerFocusAnchor.requestFocus() }
        }
        if (notify && wasVisible) {
            notifyVisibilityChanged()
        }
    }

    private fun notifyVisibilityChanged() {
        listener.onVisibilityChanged(
            controlsVisible,
            activeDialog != ActiveDialog.NONE || subtitleDelayOverlayVisible || pauseOverlayVisible,
        )
    }

    private fun cycleAspectRatio() {
        val nextMode = when (resizeMode) {
            "contain" -> "cover"
            "cover" -> "stretch"
            else -> "contain"
        }
        resizeMode = nextMode
        updateButtonsAppearance()
        resetInactivityTimer()
        listener.onResizeModeChanged(nextMode)
    }

    // ---- Controls Bar Construction & Updating ------------------------------

    private data class PillButtonRefs(
        val container: LinearLayout,
        val iconView: ImageView,
        val textView: TextView,
    )

    private fun createControlButton(
        iconKind: VegaIconKind? = null,
        iconView: ImageView? = null,
        label: String? = null,
        labelView: TextView? = null,
        isCircularOrIconOnly: Boolean = false,
        customTextColor: Int = Color.WHITE,
        customBgColor: Int = Color.argb(26, 255, 255, 255),
        onClick: () -> Unit,
    ): LinearLayout {
        val iv = iconView ?: ImageView(context)
        if (iconKind != null) {
            iv.setImageDrawable(VegaVectorIconDrawable(iconKind, customTextColor, dp(18)))
        }

        val btn = LinearLayout(context).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            tag = customBgColor
            background = buildPillBg(customBgColor, focused = false, active = false)
            if (isCircularOrIconOnly) {
                setPadding(dp(12), dp(10), dp(12), dp(10))
            } else {
                setPadding(dp(13), dp(9), dp(13), dp(9))
            }
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            }
        }

        iv.layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
            if (!label.isNullOrEmpty() || labelView != null) {
                rightMargin = dp(6)
            }
        }
        btn.addView(iv)

        if (!label.isNullOrEmpty() || labelView != null) {
            val tv = labelView ?: TextView(context).apply {
                text = label.orEmpty()
                setTextColor(customTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
            }
            btn.addView(tv)
        }

        btn.setOnFocusChangeListener { v, hasFocus ->
            val bg = (v.tag as? Int) ?: customBgColor
            val isActive = activePillButtons.contains(v)
            v.background = buildPillBg(bg, focused = hasFocus, active = isActive)
            val scale = if (hasFocus) 1.07f else 1.0f
            v.animate().scaleX(scale).scaleY(scale).setDuration(80L).start()
            if (hasFocus) {
                ensureButtonVisibleInHorizontalScroll(v)
                resetInactivityTimer()
            }
        }
        btn.setOnClickListener {
            resetInactivityTimer()
            onClick()
        }
        return btn
    }

    private fun createDynamicPillButton(
        iconKind: VegaIconKind,
        initialText: String,
        onClick: () -> Unit,
    ): PillButtonRefs {
        val iv = ImageView(context)
        val tv = TextView(context).apply {
            text = initialText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val btn = createControlButton(
            iconKind = iconKind,
            iconView = iv,
            label = initialText,
            labelView = tv,
            onClick = onClick,
        )
        return PillButtonRefs(btn, iv, tv)
    }

    private fun ensureButtonVisibleInHorizontalScroll(child: View) {
        val targetLeft = child.left - dp(24)
        val targetRight = child.right + dp(24)
        val curScroll = actionsScroll.scrollX
        val viewW = actionsScroll.width
        if (viewW <= 0) return
        if (targetLeft < curScroll) {
            actionsScroll.smoothScrollTo(max(0, targetLeft), 0)
        } else if (targetRight > curScroll + viewW) {
            actionsScroll.smoothScrollTo(targetRight - viewW, 0)
        }
    }

    private fun updatePlayPauseButtonIcon() {
        playPauseIcon.setImageDrawable(
            VegaVectorIconDrawable(
                if (isPaused) VegaIconKind.PLAY else VegaIconKind.PAUSE,
                Color.WHITE,
                dp(18),
            ),
        )
    }

    private fun updateButtonsAppearance() {
        updatePlayPauseButtonIcon()
        nextEpBtn.visibility = if (hasNextEpisode) View.VISIBLE else View.GONE
        episodesBtn.visibility = if (hasEpisodes) View.VISIBLE else View.GONE
        serverBtn.visibility = if (serverOptions.isNotEmpty()) View.VISIBLE else View.GONE
        val hasQualityChoices = qualityOptions.isNotEmpty() || videoTracks.size > 1
        qualityBtn.visibility = if (hasQualityChoices) View.VISIBLE else View.GONE

        // Audio Boost label & active state
        val boostActive = audioBoostProfile != "off"
        audioBoostText.text = when (audioBoostProfile) {
            "dialogue" -> "Dialogue"
            "rich" -> "Rich"
            "cinematic" -> "Cinematic"
            else -> "Boost: Off"
        }
        audioBoostText.setTextColor(if (boostActive) Color.parseColor("#C4B5FD") else Color.WHITE)
        setPillActiveState(audioBoostBtn, boostActive)

        // Subtitles icon-only active highlight (selected track or active delay)
        val subActive = textTracks.any { it.selected } || !addonSubtitlesState.selectedTitle.isNullOrBlank()
        val subTintActive = subActive || subtitleOffsetMs != 0
        (subtitlesBtnIcon.drawable as? VegaVectorIconDrawable)?.setIconColor(
            if (subTintActive) Color.parseColor("#C4B5FD") else Color.WHITE,
        )
        setPillActiveState(subtitlesBtn, subTintActive)

        // Quality badge text
        qualityBtnText.text = computeQualityBadge()

        // Aspect Ratio label
        aspectBtnText.text = when (resizeMode) {
            "cover" -> "Cover"
            "stretch" -> "Stretch"
            else -> "Fit"
        }
    }

    private fun setPillActiveState(btn: LinearLayout, active: Boolean) {
        if (active) activePillButtons.add(btn) else activePillButtons.remove(btn)
        val base = if (active) Color.argb(68, 138, 92, 246) else Color.argb(26, 255, 255, 255)
        btn.tag = base
        btn.background = buildPillBg(base, focused = btn.isFocused, active = active)
    }

    private fun rebuildButtonFocusChain() {
        val seekId = if (durationSec > 0.0) seekBarView.id else View.NO_ID
        val visible = mutableListOf<View>()
        for (i in 0 until actionsRow.childCount) {
            val child = actionsRow.getChildAt(i)
            if (child.visibility == View.VISIBLE) {
                visible.add(child)
            }
        }
        visible.forEachIndexed { idx, view ->
            view.nextFocusUpId = seekId
            view.nextFocusDownId = view.id
            view.nextFocusLeftId = if (idx > 0) visible[idx - 1].id else view.id
            view.nextFocusRightId = if (idx + 1 < visible.size) visible[idx + 1].id else view.id
        }
    }

    private fun computeQualityBadge(): String {
        val activeVideo = videoTracks.firstOrNull { it.selected }
        if (activeVideo != null && activeVideo.height > 0) {
            return when {
                activeVideo.height >= 2160 -> "4K"
                activeVideo.height >= 1440 -> "QHD"
                activeVideo.height >= 1080 -> "FHD"
                activeVideo.height >= 720 -> "HD"
                else -> "SD"
            }
        }
        if (selectedSourceQualityLabel.isNotBlank()) {
            return selectedSourceQualityLabel
        }
        return "Auto"
    }

    // ---- Dialogs -----------------------------------------------------------

    private fun openDialog(dialog: ActiveDialog, trigger: View) {
        handler.removeCallbacks(inactivityHideRunnable)
        cancelPauseOverlay(requestRootFocus = false, notify = false)
        activeDialog = dialog
        dialogAddonId = null
        lastDialogTriggerView = trigger
        dialogBackdrop.visibility = View.VISIBLE
        updateTopClockOverlay()
        renderActiveDialog()
        notifyVisibilityChanged()
        listener.onRequestPlayerRelayout()
    }

    private fun closeDialog() {
        if (activeDialog == ActiveDialog.NONE) return
        activeDialog = ActiveDialog.NONE
        dialogAddonId = null
        subtitleDelayDialogValueView = null
        dialogBackdrop.visibility = View.GONE
        dialogList.removeAllViews()
        updateTopClockOverlay()
        notifyVisibilityChanged()
        if (controlsVisible) {
            resetInactivityTimer()
            val target = lastDialogTriggerView?.takeIf { it.visibility == View.VISIBLE } ?: playPauseBtn
            post { target.requestFocus() }
        } else if (!overlaySuppressed && !subtitleDelayOverlayVisible && !pauseOverlayVisible) {
            post { playerFocusAnchor.requestFocus() }
        }
        if (isPaused) {
            schedulePauseOverlay()
        }
        listener.onRequestPlayerRelayout()
    }

    private fun renderActiveDialog() {
        subtitleDelayDialogValueView = null
        dialogList.removeAllViews()
        var initialFocusView: View? = null

        when (activeDialog) {
            ActiveDialog.SUBTITLES -> {
                val addonId = dialogAddonId
                if (addonId != null) {
                    val addonName = addonSubtitlesState.addonName
                        ?: subtitleAddons.firstOrNull { it.id == addonId }?.name
                        ?: "Subtitle Addon"
                    dialogTitleText.text = addonName
                    dialogSubtitleText.text = "Select an online subtitle"

                    val backRow = addDialogRow(
                        title = "Back to Subtitles",
                        leadingIcon = VegaIconKind.ARROW_LEFT,
                        onClick = {
                            dialogAddonId = null
                            renderActiveDialog()
                        },
                    )
                    initialFocusView = backRow

                    when {
                        addonSubtitlesState.loading -> {
                            addDialogLoadingRow("Fetching subtitles...")
                        }
                        !addonSubtitlesState.error.isNullOrBlank() -> {
                            addDialogMessageRow(addonSubtitlesState.error ?: "Failed to load subtitles")
                        }
                        addonSubtitlesState.items.isEmpty() -> {
                            addDialogMessageRow("No subtitles found")
                        }
                        else -> {
                            addonSubtitlesState.items.forEachIndexed { idx, item ->
                                val isSel = addonSubtitlesState.selectedTitle != null &&
                                    addonSubtitlesState.selectedTitle == item.title
                                val row = addDialogRow(
                                    title = item.title,
                                    selected = isSel,
                                    onClick = {
                                        listener.onSelectAddonSubtitle(addonId, idx)
                                        closeDialog()
                                    },
                                )
                                if (isSel) initialFocusView = row
                            }
                        }
                    }
                } else {
                    dialogTitleText.text = "Subtitles"
                    dialogSubtitleText.text = "Select a subtitle track or adjust delay"

                    addSubtitleDelayRow()
                    addDialogSectionLabel("Tracks")

                    val anySelected = textTracks.any { it.selected }
                    val offRow = addDialogRow(
                        title = "Off",
                        selected = !anySelected,
                        onClick = {
                            listener.onSelectTextTrack(-1, disabled = true)
                            closeDialog()
                        },
                    )
                    if (!anySelected) initialFocusView = offRow

                    textTracks.forEach { track ->
                        val label = formatTextTrackDisplay(track)
                        val row = addDialogRow(
                            title = label,
                            selected = track.selected,
                            onClick = {
                                listener.onSelectTextTrack(track.index, disabled = false)
                                closeDialog()
                            },
                        )
                        if (track.selected) initialFocusView = row
                    }

                    if (subtitleAddons.isNotEmpty()) {
                        addDialogSectionLabel("Subtitle Addons")
                        subtitleAddons.forEach { addon ->
                            addDialogRow(
                                title = addon.name,
                                detail = "Search online subtitles",
                                trailingChevron = true,
                                onClick = {
                                    dialogAddonId = addon.id
                                    addonSubtitlesState = VegaAddonSubtitlesState(
                                        addonId = addon.id,
                                        addonName = addon.name,
                                        loading = true,
                                    )
                                    renderActiveDialog()
                                    listener.onLoadSubtitleAddon(addon.id)
                                },
                            )
                        }
                    }
                }
            }

            ActiveDialog.AUDIO -> {
                dialogTitleText.text = "Audio Track"
                dialogSubtitleText.text = "Select an audio track"
                if (audioTracks.isEmpty()) {
                    addDialogMessageRow("No audio tracks available")
                } else {
                    audioTracks.forEach { track ->
                        val row = addDialogRow(
                            title = formatAudioTrackDisplay(track),
                            selected = track.selected,
                            onClick = {
                                listener.onSelectAudioTrack(track.index, track.language, track.title)
                                closeDialog()
                            },
                        )
                        if (track.selected || initialFocusView == null) {
                            if (track.selected) initialFocusView = row
                        }
                    }
                    if (initialFocusView == null && dialogList.childCount > 0) {
                        initialFocusView = dialogList.getChildAt(0)
                    }
                }
            }

            ActiveDialog.SERVER -> {
                dialogTitleText.text = "Server"
                dialogSubtitleText.text = "Select a source server"
                if (serverOptions.isEmpty()) {
                    addDialogMessageRow("No servers available")
                } else {
                    serverOptions.forEachIndexed { idx, opt ->
                        val selected = opt.selected || (activeMediaUrl.isNotEmpty() && opt.url == activeMediaUrl)
                        val row = addDialogRow(
                            title = opt.title,
                            detail = opt.detail,
                            chips = opt.chips,
                            selected = selected,
                            onClick = {
                                listener.onSelectServer(idx)
                                closeDialog()
                            },
                        )
                        if (selected) initialFocusView = row
                    }
                    if (initialFocusView == null && dialogList.childCount > 0) {
                        initialFocusView = dialogList.getChildAt(0)
                    }
                }
            }

            ActiveDialog.QUALITY -> {
                dialogTitleText.text = "Quality"
                dialogSubtitleText.text = "Select stream or video quality"

                var hasAny = false
                if (qualityOptions.isNotEmpty()) {
                    hasAny = true
                    if (videoTracks.size > 1) {
                        addDialogSectionLabel("Stream Sources")
                    }
                    qualityOptions.forEachIndexed { idx, opt ->
                        val selected = opt.selected || (activeMediaUrl.isNotEmpty() && opt.url == activeMediaUrl)
                        val row = addDialogRow(
                            title = opt.title,
                            detail = opt.detail,
                            chips = opt.chips,
                            selected = selected,
                            onClick = {
                                listener.onSelectQualitySource(idx)
                                closeDialog()
                            },
                        )
                        if (selected && initialFocusView == null) initialFocusView = row
                    }
                }

                if (videoTracks.size > 1) {
                    hasAny = true
                    if (qualityOptions.isNotEmpty()) {
                        addDialogSectionLabel("Adaptive Video Track")
                    }
                    val hasManualSelected = videoTracks.any { it.selected } && qualityOptions.none {
                        it.selected || (activeMediaUrl.isNotEmpty() && it.url == activeMediaUrl)
                    }
                    val autoRow = addDialogRow(
                        title = "Auto",
                        detail = "Adaptive bitrate",
                        selected = !hasManualSelected && qualityOptions.isEmpty(),
                        onClick = {
                            listener.onSelectVideoTrack("auto", -1)
                            closeDialog()
                        },
                    )
                    if (initialFocusView == null) initialFocusView = autoRow

                    videoTracks.forEach { track ->
                        val row = addDialogRow(
                            title = formatVideoTrackDisplay(track),
                            selected = track.selected,
                            onClick = {
                                listener.onSelectVideoTrack("index", track.index)
                                closeDialog()
                            },
                        )
                        if (track.selected) initialFocusView = row
                    }
                }

                if (!hasAny) {
                    val autoRow = addDialogRow(
                        title = "Auto",
                        detail = computeQualityBadge(),
                        selected = true,
                        onClick = { closeDialog() },
                    )
                    initialFocusView = autoRow
                }
            }

            ActiveDialog.NONE -> Unit
        }

        // Lock D-pad focus inside the dialog rows (supports horizontal multi-button rows like Subtitle Sync).
        val focusRows = mutableListOf<List<View>>()
        for (i in 0 until dialogList.childCount) {
            val child = dialogList.getChildAt(i)
            if (child.isFocusable) {
                focusRows.add(listOf(child))
            } else if (child is ViewGroup) {
                val rowButtons = mutableListOf<View>()
                collectFocusableChildren(child, rowButtons)
                if (rowButtons.isNotEmpty()) {
                    focusRows.add(rowButtons)
                }
            }
        }
        focusRows.forEachIndexed { rIdx, cols ->
            val prevCols = if (rIdx > 0) focusRows[rIdx - 1] else null
            val nextCols = if (rIdx + 1 < focusRows.size) focusRows[rIdx + 1] else null
            cols.forEachIndexed { cIdx, btn ->
                btn.nextFocusLeftId = if (cIdx > 0) cols[cIdx - 1].id else btn.id
                btn.nextFocusRightId = if (cIdx + 1 < cols.size) cols[cIdx + 1].id else btn.id
                btn.nextFocusUpId = if (prevCols != null) {
                    val targetIdx = if (cols.size == 1 && prevCols.size > 1) prevCols.size / 2 else min(cIdx, prevCols.lastIndex)
                    prevCols[targetIdx].id
                } else {
                    btn.id
                }
                btn.nextFocusDownId = if (nextCols != null) {
                    val targetIdx = if (cols.size == 1 && nextCols.size > 1) nextCols.size / 2 else min(cIdx, nextCols.lastIndex)
                    nextCols[targetIdx].id
                } else {
                    btn.id
                }
            }
        }

        listener.onRequestPlayerRelayout()
        val firstFocusable = focusRows.firstOrNull()?.firstOrNull()
        val targetFocus = initialFocusView?.takeIf { it.isFocusable } ?: firstFocusable
        targetFocus?.let { row ->
            post {
                row.requestFocus()
                dialogScroll.smoothScrollTo(0, max(0, row.top - dp(40)))
            }
        }
    }

    private fun collectFocusableChildren(group: ViewGroup, out: MutableList<View>) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (child.isFocusable) {
                out.add(child)
            } else if (child is ViewGroup) {
                collectFocusableChildren(child, out)
            }
        }
    }

    private fun addSubtitleDelayRow() {
        val row = LinearLayout(context).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            background = buildDialogRowBg(focused = false, selected = subtitleOffsetMs != 0)
            setPadding(dp(15), dp(12), dp(15), dp(12))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }

        val labelTv = TextView(context).apply {
            text = "Subtitle Delay"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val badgeTv = TextView(context).apply {
            text = formatSubtitleDelayBadge(subtitleOffsetMs)
            setTextColor(
                if (subtitleOffsetMs != 0) Color.parseColor("#C4B5FD") else Color.parseColor("#B4B9C4"),
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
        }
        subtitleDelayDialogValueView = badgeTv

        row.addView(labelTv)
        row.addView(badgeTv)
        row.setOnFocusChangeListener { v, hasFocus ->
            v.background = buildDialogRowBg(focused = hasFocus, selected = subtitleOffsetMs != 0)
            val s = if (hasFocus) 1.02f else 1.0f
            v.animate().scaleX(s).scaleY(s).setDuration(70L).start()
        }
        row.setOnClickListener {
            showSubtitleDelayOverlay()
        }
        dialogList.addView(row)
    }

    private fun showSubtitleDelayOverlay() {
        if (!nativeControlsEnabled || overlaySuppressed) return
        handler.removeCallbacks(inactivityHideRunnable)
        cancelPauseOverlay(requestRootFocus = false, notify = false)
        subtitleDelayOverlayVisible = true
        if (activeDialog != ActiveDialog.NONE) {
            closeDialog()
        }
        if (controlsVisible) {
            hideControlsInternal(requestRootFocus = false, notify = false)
        }
        hideSeekOverlay()
        refreshSubtitleDelayViews()
        subtitleDelayCard.visibility = View.VISIBLE
        updateTopClockOverlay()
        resetSubtitleDelayHideTimer()
        notifyVisibilityChanged()
        listener.onRequestPlayerRelayout()
        post { subtitleDelaySlider.requestFocus() }
    }

    private fun hideSubtitleDelayOverlay(requestRootFocus: Boolean, notify: Boolean) {
        handler.removeCallbacks(subtitleDelayHideRunnable)
        val wasVisible = subtitleDelayOverlayVisible
        subtitleDelayOverlayVisible = false
        subtitleDelayCard.visibility = View.GONE
        updateTopClockOverlay()
        if (requestRootFocus && nativeControlsEnabled && !overlaySuppressed && !pauseOverlayVisible) {
            post { playerFocusAnchor.requestFocus() }
        }
        if (isPaused) {
            schedulePauseOverlay()
        }
        if (notify && wasVisible) {
            notifyVisibilityChanged()
            listener.onRequestPlayerRelayout()
        }
    }

    private fun resetSubtitleDelayHideTimer() {
        handler.removeCallbacks(subtitleDelayHideRunnable)
        if (subtitleDelayOverlayVisible) {
            handler.postDelayed(subtitleDelayHideRunnable, SUBTITLE_DELAY_OVERLAY_TIMEOUT_MS)
        }
    }

    private fun adjustSubtitleDelay(deltaMs: Int) {
        setSubtitleDelayMs(subtitleOffsetMs + deltaMs)
    }

    private fun resetSubtitleDelay() {
        setSubtitleDelayMs(0)
    }

    private fun setSubtitleDelayMs(targetMs: Int) {
        val next = targetMs.coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
        subtitleOffsetMs = next
        refreshSubtitleDelayViews()
        updateButtonsAppearance()
        listener.onSubtitleOffsetChanged(next)
    }

    private fun refreshSubtitleDelayViews() {
        subtitleDelayValueText.text = formatSubtitleDelaySeconds(subtitleOffsetMs)
        subtitleDelaySlider.delayMs = subtitleOffsetMs
        subtitleDelayDialogValueView?.let { badge ->
            badge.text = formatSubtitleDelayBadge(subtitleOffsetMs)
            badge.setTextColor(
                if (subtitleOffsetMs != 0) Color.parseColor("#C4B5FD") else Color.parseColor("#B4B9C4"),
            )
        }
    }

    private fun buildDelayResetBtnBg(focused: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(if (focused) Color.argb(56, 255, 255, 255) else Color.argb(28, 255, 255, 255))
            cornerRadius = dpF(10)
            if (focused) {
                setStroke(dp(2), Color.WHITE)
            }
        }
    }

    private fun formatSubtitleDelayBadge(delayMs: Int): String = when {
        delayMs > 0 -> "+${delayMs}ms"
        delayMs < 0 -> "${delayMs}ms"
        else -> "0ms"
    }

    private fun formatSubtitleDelaySeconds(delayMs: Int): String {
        return String.format(Locale.US, "%+.3fs", delayMs / 1000f)
    }

    private fun addDialogSectionLabel(text: String) {
        val label = TextView(context).apply {
            this.text = text.uppercase(Locale.US)
            setTextColor(Color.parseColor("#B4B9C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
                leftMargin = dp(4)
            }
        }
        dialogList.addView(label)
    }

    private fun addDialogMessageRow(message: String) {
        val tv = TextView(context).apply {
            text = message
            setTextColor(Color.parseColor("#B4B9C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        dialogList.addView(tv)
    }

    private fun addDialogLoadingRow(message: String) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(14))
        }
        val spinner = ProgressBar(context).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(12) }
        }
        val tv = TextView(context).apply {
            text = message
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        row.addView(spinner)
        row.addView(tv)
        dialogList.addView(row)
    }

    private fun addDialogRow(
        title: String,
        detail: String = "",
        chips: List<String> = emptyList(),
        selected: Boolean = false,
        trailingChevron: Boolean = false,
        leadingIcon: VegaIconKind? = null,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            background = buildDialogRowBg(focused = false, selected = selected)
            setPadding(dp(15), dp(12), dp(15), dp(12))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }

        if (leadingIcon != null) {
            val lead = ImageView(context).apply {
                setImageDrawable(VegaVectorIconDrawable(leadingIcon, Color.WHITE, dp(16)))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(10) }
            }
            row.addView(lead)
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(context).apply {
            text = title
            setTextColor(if (selected) Color.WHITE else Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        body.addView(titleTv)

        if (chips.isNotEmpty()) {
            val chipsWrap = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(5)
                }
            }
            chips.take(5).forEach { chipLabel ->
                val chip = TextView(context).apply {
                    text = chipLabel.uppercase(Locale.US)
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    background = GradientDrawable().apply {
                        setColor(Color.argb(34, 255, 255, 255))
                        cornerRadius = dpF(6)
                    }
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        rightMargin = dp(6)
                    }
                }
                chipsWrap.addView(chip)
            }
            body.addView(chipsWrap)
        }

        if (detail.isNotBlank()) {
            val detailTv = TextView(context).apply {
                text = detail
                setTextColor(Color.argb(145, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                }
            }
            body.addView(detailTv)
        }

        row.addView(body)

        if (selected) {
            val checkIv = ImageView(context).apply {
                setImageDrawable(VegaVectorIconDrawable(VegaIconKind.CHECK, Color.parseColor("#A78BFA"), dp(18)))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(10) }
            }
            row.addView(checkIv)
        } else if (trailingChevron) {
            val chevIv = ImageView(context).apply {
                setImageDrawable(VegaVectorIconDrawable(VegaIconKind.CHEVRON_RIGHT, Color.parseColor("#B4B9C4"), dp(18)))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(10) }
            }
            row.addView(chevIv)
        }

        row.setOnFocusChangeListener { v, hasFocus ->
            v.background = buildDialogRowBg(focused = hasFocus, selected = selected)
            val s = if (hasFocus) 1.02f else 1.0f
            v.animate().scaleX(s).scaleY(s).setDuration(70L).start()
        }
        row.setOnClickListener { onClick() }
        dialogList.addView(row)
        return row
    }

    // ---- Drawables & Formatting Helpers ------------------------------------

    private fun buildPillBg(baseColor: Int, focused: Boolean, active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(
                when {
                    focused -> Color.argb(65, 255, 255, 255)
                    else -> baseColor
                },
            )
            cornerRadius = dpF(10)
            when {
                focused -> setStroke(dp(2), Color.WHITE)
                active -> setStroke(dp(1), Color.parseColor("#8A5CF6"))
                else -> setStroke(dp(1), Color.argb(28, 255, 255, 255))
            }
        }
    }

    private fun buildDialogRowBg(focused: Boolean, selected: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(
                when {
                    selected && focused -> Color.argb(105, 138, 92, 246)
                    selected -> Color.argb(72, 138, 92, 246)
                    focused -> Color.argb(45, 255, 255, 255)
                    else -> Color.argb(18, 255, 255, 255)
                },
            )
            cornerRadius = dpF(10)
            when {
                focused -> setStroke(dp(2), Color.WHITE)
                selected -> setStroke(dp(1), Color.parseColor("#8A5CF6"))
                else -> setStroke(dp(1), Color.argb(18, 255, 255, 255))
            }
        }
    }

    private fun updateTopClockOverlay() {
        handler.removeCallbacks(clockTickRunnable)
        val shouldShow = nativeControlsEnabled &&
            !overlaySuppressed &&
            controlsVisible &&
            !pauseOverlayVisible &&
            activeDialog == ActiveDialog.NONE &&
            !subtitleDelayOverlayVisible
        if (!shouldShow) {
            topClockCard.visibility = View.GONE
            return
        }

        val nowMs = System.currentTimeMillis()
        val timeFormatter = DateFormat.getTimeFormat(context)
        if (durationSec > 0.0) {
            val effectiveSpeed = if (playbackRate > 0f) playbackRate else 1f
            val remainingMediaMs = ((durationSec - currentSec).coerceAtLeast(0.0) * 1000.0).toLong()
            val remainingMs = ceil(remainingMediaMs.toDouble() / effectiveSpeed.toDouble()).toLong()
            val endTimeText = timeFormatter.format(Date(nowMs + remainingMs))

            clockTimeLeftText.text = formatTimeLeft(remainingMs)
            clockEndsAtText.text = "Ends at $endTimeText"
            clockEndsAtText.visibility = View.VISIBLE
        } else {
            clockTimeLeftText.text = timeFormatter.format(Date(nowMs))
            clockEndsAtText.visibility = View.GONE
        }

        topClockCard.visibility = View.VISIBLE
        val nextDelayMs = (1_000L - (nowMs % 1_000L)).coerceAtLeast(250L)
        handler.postDelayed(clockTickRunnable, nextDelayMs)
    }

    // ---- NuvioTV "You're watching" Pause Overlay Helpers ------------------

    private fun canSchedulePauseOverlay(): Boolean {
        return nativeControlsEnabled &&
            !overlaySuppressed &&
            hasLoadedPlayback &&
            isPaused &&
            activeDialog == ActiveDialog.NONE &&
            !subtitleDelayOverlayVisible
    }

    private fun schedulePauseOverlay() {
        handler.removeCallbacks(pauseOverlayDelayRunnable)
        if (canSchedulePauseOverlay() && !pauseOverlayVisible) {
            handler.postDelayed(pauseOverlayDelayRunnable, PAUSE_OVERLAY_DELAY_MS)
        }
    }

    private fun cancelPauseOverlay(requestRootFocus: Boolean, notify: Boolean) {
        handler.removeCallbacks(pauseOverlayDelayRunnable)
        if (pauseOverlayVisible) {
            hidePauseOverlay(requestRootFocus = requestRootFocus, notify = notify)
        }
    }

    private fun showPauseOverlay() {
        if (!canSchedulePauseOverlay()) return
        handler.removeCallbacks(inactivityHideRunnable)
        handler.removeCallbacks(pauseOverlayDelayRunnable)
        hideSeekOverlay()
        if (controlsVisible) {
            hideControlsInternal(requestRootFocus = false, notify = false)
        }

        selectedCastMember = null
        pauseOverlayVisible = true
        pauseCastDetailContainer.visibility = View.GONE
        pauseMetaContainer.visibility = View.VISIBLE
        bindPauseMetadataViews()
        renderPauseLogo()
        updatePauseClockText()

        pauseOverlayContainer.animate().cancel()
        pauseOverlayContainer.alpha = 0f
        pauseOverlayContainer.visibility = View.VISIBLE
        pauseOverlayContainer.animate().alpha(1f).setDuration(250L).start()

        notifyVisibilityChanged()
        listener.onRequestPlayerRelayout()
        post {
            if (pauseOverlayVisible && selectedCastMember == null) {
                pauseOverlayFocusAnchor.requestFocus()
            }
        }
    }

    private fun hidePauseOverlay(requestRootFocus: Boolean, notify: Boolean) {
        handler.removeCallbacks(pauseClockRunnable)
        val wasVisible = pauseOverlayVisible
        pauseOverlayVisible = false
        selectedCastMember = null
        activeLogoUrlRequest = ""
        activeCastPhotoUrlRequest = ""

        pauseOverlayContainer.animate().cancel()
        pauseOverlayContainer.visibility = View.GONE
        pauseOverlayContainer.alpha = 1f
        pauseCastDetailContainer.visibility = View.GONE
        pauseMetaContainer.visibility = View.VISIBLE
        pauseLogoImage.dispose()
        pauseLogoImage.setImageDrawable(null)
        pauseCastPhotoImage.dispose()
        pauseCastPhotoImage.setImageDrawable(null)

        if (requestRootFocus &&
            nativeControlsEnabled &&
            !overlaySuppressed &&
            !controlsVisible &&
            !subtitleDelayOverlayVisible &&
            activeDialog == ActiveDialog.NONE
        ) {
            post { playerFocusAnchor.requestFocus() }
        }
        if (notify && wasVisible) {
            notifyVisibilityChanged()
            listener.onRequestPlayerRelayout()
        }
    }

    private fun bindPauseMetadataViews() {
        val fallbackTitle = pauseMetadata.title.ifBlank { mediaTitle }
        if (pauseMetadata.logoUrl.isBlank()) {
            pauseLogoImage.visibility = View.GONE
            pauseTitleText.text = fallbackTitle
            pauseTitleText.visibility = if (fallbackTitle.isNotBlank()) View.VISIBLE else View.GONE
        } else if (pauseLogoImage.visibility != View.VISIBLE) {
            pauseTitleText.text = fallbackTitle
            pauseTitleText.visibility = if (fallbackTitle.isNotBlank()) View.VISIBLE else View.GONE
        }

        val epLabel = formatEpisodeLabel(pauseMetadata.season, pauseMetadata.episode)
        val subParts = listOfNotNull(
            pauseMetadata.year.takeIf { it.isNotBlank() },
            epLabel.takeIf { it.isNotBlank() },
        )
        if (subParts.isNotEmpty()) {
            pauseMetaSubtitleText.text = subParts.joinToString("  •  ")
            pauseMetaSubtitleText.visibility = View.VISIBLE
        } else {
            pauseMetaSubtitleText.visibility = View.GONE
        }

        if (pauseMetadata.episodeTitle.isNotBlank()) {
            pauseEpisodeTitleText.text = pauseMetadata.episodeTitle
            pauseEpisodeTitleText.visibility = View.VISIBLE
        } else {
            pauseEpisodeTitleText.visibility = View.GONE
        }

        if (pauseMetadata.description.isNotBlank()) {
            pauseDescText.text = pauseMetadata.description
            pauseDescText.visibility = View.VISIBLE
        } else {
            pauseDescText.visibility = View.GONE
        }

        pauseCastRow.removeAllViews()
        pauseCastChips.clear()
        val castList = pauseMetadata.cast.filter { it.name.isNotBlank() }.take(8)
        if (castList.isEmpty()) {
            pauseCastLabel.visibility = View.GONE
            pauseCastScroll.visibility = View.GONE
        } else {
            pauseCastLabel.visibility = View.VISIBLE
            pauseCastScroll.visibility = View.VISIBLE
            castList.forEach { member ->
                val chip = TextView(context).apply {
                    id = View.generateViewId()
                    text = member.name
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = buildPauseChipBg(focused = false)
                    layoutParams = LinearLayout.LayoutParams(
                        LayoutParams.WRAP_CONTENT,
                        LayoutParams.WRAP_CONTENT,
                    ).apply {
                        rightMargin = dp(8)
                    }
                    setOnFocusChangeListener { v, hasFocus ->
                        v.background = buildPauseChipBg(focused = hasFocus)
                        val s = if (hasFocus) 1.04f else 1.0f
                        v.animate().scaleX(s).scaleY(s).setDuration(80L).start()
                    }
                    setOnClickListener {
                        openCastDetail(member)
                    }
                }
                pauseCastRow.addView(chip)
                pauseCastChips.add(chip)
            }
            pauseCastChips.forEachIndexed { idx, chip ->
                chip.nextFocusUpId = pauseOverlayFocusAnchor.id
                chip.nextFocusDownId = chip.id
                chip.nextFocusLeftId = if (idx > 0) pauseCastChips[idx - 1].id else chip.id
                chip.nextFocusRightId = if (idx + 1 < pauseCastChips.size) pauseCastChips[idx + 1].id else chip.id
            }
        }
    }

    private fun renderPauseLogo() {
        val url = pauseMetadata.logoUrl.trim()
        val fallbackTitle = pauseMetadata.title.ifBlank { mediaTitle }
        pauseLogoImage.dispose()
        activeLogoUrlRequest = url
        if (url.isEmpty()) {
            pauseLogoImage.setImageDrawable(null)
            pauseLogoImage.visibility = View.GONE
            pauseTitleText.text = fallbackTitle
            pauseTitleText.visibility = if (fallbackTitle.isNotBlank()) View.VISIBLE else View.GONE
            return
        }
        pauseLogoImage.visibility = View.GONE
        pauseTitleText.text = fallbackTitle
        pauseTitleText.visibility = if (fallbackTitle.isNotBlank()) View.VISIBLE else View.GONE

        val req = ImageRequest.Builder(context)
            .data(url)
            .size(dp(480), dp(140))
            .listener(
                onSuccess = { _, _ ->
                    if (pauseOverlayVisible && activeLogoUrlRequest == url) {
                        pauseLogoImage.visibility = View.VISIBLE
                        pauseTitleText.visibility = View.GONE
                    }
                },
                onError = { _, _ ->
                    if (activeLogoUrlRequest == url) {
                        pauseLogoImage.visibility = View.GONE
                        pauseTitleText.text = fallbackTitle
                        pauseTitleText.visibility = if (fallbackTitle.isNotBlank()) View.VISIBLE else View.GONE
                    }
                },
            )
            .target(pauseLogoImage)
            .build()
        getSharedImageLoader(context).enqueue(req)
    }

    private fun openCastDetail(member: VegaPauseCastMember) {
        if (!pauseOverlayVisible) return
        selectedCastMember = member
        pauseMetaContainer.visibility = View.GONE
        pauseCastDetailContainer.visibility = View.VISIBLE
        renderCastDetail(member)
        post {
            if (pauseOverlayVisible && selectedCastMember != null) {
                pauseCastBackBtn.requestFocus()
            }
        }
    }

    private fun closeCastDetail() {
        val previous = selectedCastMember
        selectedCastMember = null
        activeCastPhotoUrlRequest = ""
        pauseCastPhotoImage.dispose()
        pauseCastPhotoImage.setImageDrawable(null)
        pauseCastDetailContainer.visibility = View.GONE
        pauseMetaContainer.visibility = View.VISIBLE

        post {
            if (pauseOverlayVisible && selectedCastMember == null) {
                val idx = if (previous != null) {
                    pauseMetadata.cast.indexOfFirst { it.name == previous.name && it.character == previous.character }
                } else {
                    -1
                }
                val target = if (idx in pauseCastChips.indices) pauseCastChips[idx] else pauseOverlayFocusAnchor
                target.requestFocus()
                if (target in pauseCastChips) {
                    ensureCastChipVisible(target)
                }
            }
        }
    }

    private fun renderCastDetail(member: VegaPauseCastMember) {
        pauseCastDetailName.text = member.name
        if (member.character.isNotBlank()) {
            pauseCastDetailRole.text = "As ${member.character}"
            pauseCastDetailRole.visibility = View.VISIBLE
        } else {
            pauseCastDetailRole.visibility = View.GONE
        }

        val initials = member.name
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(2)
            .mapNotNull { it.firstOrNull()?.uppercaseChar() }
            .joinToString("")
        pauseCastPhotoFallback.text = initials.ifEmpty { "?" }

        val url = member.photo.trim()
        pauseCastPhotoImage.dispose()
        activeCastPhotoUrlRequest = url
        if (url.isEmpty()) {
            pauseCastPhotoImage.setImageDrawable(null)
            pauseCastPhotoImage.visibility = View.GONE
            pauseCastPhotoFallback.visibility = View.VISIBLE
            return
        }
        pauseCastPhotoImage.visibility = View.GONE
        pauseCastPhotoFallback.visibility = View.VISIBLE
        val req = ImageRequest.Builder(context)
            .data(url)
            .size(dp(280), dp(420))
            .listener(
                onSuccess = { _, _ ->
                    if (pauseOverlayVisible && selectedCastMember != null && activeCastPhotoUrlRequest == url) {
                        pauseCastPhotoImage.visibility = View.VISIBLE
                        pauseCastPhotoFallback.visibility = View.GONE
                    }
                },
                onError = { _, _ ->
                    if (activeCastPhotoUrlRequest == url) {
                        pauseCastPhotoImage.visibility = View.GONE
                        pauseCastPhotoFallback.visibility = View.VISIBLE
                    }
                },
            )
            .target(pauseCastPhotoImage)
            .build()
        getSharedImageLoader(context).enqueue(req)
    }

    private fun ensureCastChipVisible(chip: View) {
        pauseCastScroll.post {
            val scrollX = pauseCastScroll.scrollX
            val viewWidth = pauseCastScroll.width
            if (viewWidth <= 0) return@post
            val margin = dp(24)
            if (chip.left < scrollX + margin) {
                pauseCastScroll.smoothScrollTo(max(0, chip.left - margin), 0)
            } else if (chip.right > scrollX + viewWidth - margin) {
                pauseCastScroll.smoothScrollTo(max(0, chip.right - viewWidth + margin), 0)
            }
        }
    }

    private fun updatePauseClockText() {
        handler.removeCallbacks(pauseClockRunnable)
        if (!pauseOverlayVisible) return
        val nowMs = System.currentTimeMillis()
        pauseClockText.text = DateFormat.getTimeFormat(context).format(Date(nowMs))
        val nextMinuteDelayMs = (60_000L - (nowMs % 60_000L)).coerceAtLeast(1_000L)
        handler.postDelayed(pauseClockRunnable, nextMinuteDelayMs)
    }

    private fun buildPauseChipBg(focused: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(if (focused) Color.argb(68, 255, 255, 255) else Color.argb(28, 255, 255, 255))
            cornerRadius = dpF(16)
            if (focused) {
                setStroke(dp(2), Color.WHITE)
            } else {
                setStroke(dp(1), Color.argb(38, 255, 255, 255))
            }
        }
    }

    private fun formatEpisodeLabel(season: Int?, episode: Int?): String {
        return when {
            season != null && episode != null -> "S$season E$episode"
            episode != null -> "E$episode"
            season != null -> "S$season"
            else -> ""
        }
    }

    private fun formatTimeLeft(remainingMs: Long): String {
        val totalSeconds = (remainingMs / 1000L).coerceAtLeast(0L)
        if (totalSeconds < 60L) {
            return "${totalSeconds}s left"
        }
        val totalMinutes = (totalSeconds + 59L) / 60L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "${hours}h ${minutes}m left"
            hours > 0L -> "${hours}h left"
            else -> "${minutes}m left"
        }
    }

    private fun formatTime(sec: Double): String {
        val total = sec.coerceAtLeast(0.0).toLong()
        val hrs = total / 3600L
        val mins = (total % 3600L) / 60L
        val secs = total % 60L
        return if (hrs > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun formatLanguageName(raw: String): String {
        val clean = raw.trim().lowercase(Locale.US)
        if (clean.isEmpty() || clean == "und" || clean == "unknown") return ""
        KNOWN_LANGUAGES[clean]?.let { return it }
        return try {
            val name = Locale(clean).getDisplayLanguage(Locale.ENGLISH)
            if (name.isNullOrBlank() || name.equals(clean, ignoreCase = true)) {
                clean.uppercase(Locale.US)
            } else {
                name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
            }
        } catch (_: Exception) {
            clean.uppercase(Locale.US)
        }
    }

    private fun formatCodecTag(mimeType: String): String {
        val lower = mimeType.lowercase(Locale.US)
        return when {
            lower.contains("eac3-joc") -> "EAC3 Atmos"
            lower.contains("eac3") -> "EAC3"
            lower.contains("ac3") -> "AC3"
            lower.contains("true-hd") || lower.contains("truehd") -> "TrueHD"
            lower.contains("dts-hd") -> "DTS-HD"
            lower.contains("dts") -> "DTS"
            lower.contains("mp4a") || lower.contains("aac") -> "AAC"
            lower.contains("opus") -> "Opus"
            lower.contains("flac") -> "FLAC"
            lower.contains("subrip") -> "SRT"
            lower.contains("vtt") -> "VTT"
            lower.contains("ttml") -> "TTML"
            lower.contains("ssa") || lower.contains("ass") -> "ASS"
            lower.contains("pgs") -> "PGS"
            else -> ""
        }
    }

    private fun formatAudioTrackDisplay(track: VegaTrackItem): String {
        val parts = mutableListOf<String>()
        val lang = formatLanguageName(track.language)
        if (lang.isNotEmpty()) parts.add(lang)
        val cleanTitle = track.title.trim()
        if (cleanTitle.isNotEmpty() &&
            !cleanTitle.equals(track.language, ignoreCase = true) &&
            !cleanTitle.equals(lang, ignoreCase = true)
        ) {
            parts.add(cleanTitle)
        }
        val codec = formatCodecTag(track.mimeType)
        if (codec.isNotEmpty()) parts.add(codec)
        if (track.bitrate > 0) parts.add("${track.bitrate / 1000} kbps")
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else "Track ${track.index + 1}"
    }

    private fun formatTextTrackDisplay(track: VegaTrackItem): String {
        val lang = formatLanguageName(track.language)
        val cleanTitle = track.title.trim()
        val codec = formatCodecTag(track.mimeType)
        val parts = mutableListOf<String>()
        if (lang.isNotEmpty()) {
            parts.add(lang)
            if (cleanTitle.isNotEmpty() &&
                !cleanTitle.equals(lang, ignoreCase = true) &&
                !cleanTitle.equals(track.language, ignoreCase = true)
            ) {
                parts.add(cleanTitle)
            }
        } else if (cleanTitle.isNotEmpty()) {
            parts.add(cleanTitle)
        }
        if (codec.isNotEmpty() && !cleanTitle.contains(codec, ignoreCase = true)) {
            parts.add(codec)
        }
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else "Subtitle ${track.index + 1}"
    }

    private fun formatVideoTrackDisplay(track: VegaTrackItem): String {
        val h = track.height
        val res = when {
            h >= 2160 -> "${h}p (4K)"
            h >= 1440 -> "${h}p (QHD)"
            h >= 1080 -> "${h}p (FHD)"
            h >= 720 -> "${h}p (HD)"
            h > 0 -> "${h}p"
            else -> "Video ${track.index + 1}"
        }
        return if (track.bitrate > 0) {
            val mbps = track.bitrate / 1_000_000.0
            if (mbps >= 1.0) {
                String.format(Locale.US, "%s · %.1f Mbps", res, mbps)
            } else {
                String.format(Locale.US, "%s · %d kbps", res, track.bitrate / 1000)
            }
        } else {
            res
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()
    private fun dpF(value: Int): Float = value * density

    companion object {
        private const val SUBTITLE_DELAY_MIN_MS = -180_000
        private const val SUBTITLE_DELAY_MAX_MS = 180_000
        private const val SUBTITLE_DELAY_STEP_MS = 100
        private const val SUBTITLE_DELAY_OVERLAY_TIMEOUT_MS = 20_000L
        private const val PAUSE_OVERLAY_DELAY_MS = 5_000L

        @Volatile
        private var sharedImageLoader: ImageLoader? = null

        private fun getSharedImageLoader(context: Context): ImageLoader {
            return sharedImageLoader ?: synchronized(this) {
                sharedImageLoader ?: ImageLoader.Builder(context.applicationContext)
                    .okHttpClient { OkHttpClientProvider.getOkHttpClient() }
                    .crossfade(true)
                    .build()
                    .also { sharedImageLoader = it }
            }
        }

        private val KNOWN_LANGUAGES = mapOf(
            "en" to "English", "eng" to "English",
            "hi" to "Hindi", "hin" to "Hindi",
            "es" to "Spanish", "spa" to "Spanish",
            "fr" to "French", "fra" to "French", "fre" to "French",
            "de" to "German", "deu" to "German", "ger" to "German",
            "ja" to "Japanese", "jpn" to "Japanese",
            "ko" to "Korean", "kor" to "Korean",
            "zh" to "Chinese", "zho" to "Chinese", "chi" to "Chinese",
            "pt" to "Portuguese", "por" to "Portuguese",
            "ru" to "Russian", "rus" to "Russian",
            "it" to "Italian", "ita" to "Italian",
            "ar" to "Arabic", "ara" to "Arabic",
            "ta" to "Tamil", "tam" to "Tamil",
            "te" to "Telugu", "tel" to "Telugu",
            "ml" to "Malayalam", "mal" to "Malayalam",
            "bn" to "Bengali", "ben" to "Bengali",
            "mr" to "Marathi", "mar" to "Marathi",
            "tr" to "Turkish", "tur" to "Turkish",
            "nl" to "Dutch", "nld" to "Dutch", "dut" to "Dutch",
            "pl" to "Polish", "pol" to "Polish",
            "id" to "Indonesian", "ind" to "Indonesian",
            "th" to "Thai", "tha" to "Thai",
            "vi" to "Vietnamese", "vie" to "Vietnamese",
        )
    }
}
