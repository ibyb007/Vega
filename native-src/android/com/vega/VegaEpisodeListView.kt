package com.vega

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.dispose
import coil.request.ImageRequest
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.network.OkHttpClientProvider
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.UIManagerHelper
import com.facebook.react.uimanager.events.Event

data class VegaDetailRow(
    val key: String,
    val index: Int,
    val isEpisode: Boolean,
    val title: String,
    val cardTitle: String,
    val thumb: String,
    val overview: String,
    val releaseDate: String,
    val sizeLabel: String,
    val episodeNumber: Int?,
    val runtimeLabel: String,
    val ratingLabel: String,
    val ratingSource: String,
    val isResumeTarget: Boolean,
    val resumeLabel: String,
)

/**
 * Native Kotlin RecyclerView for TVDetailsScreen's episode cards (horizontal)
 * and source/direct-link list (vertical). Replaces the JS fake cursor over
 * unclipped ScrollViews with genuine ViewHolder recycling, Coil thumbnails,
 * and UI-thread D-pad key handling.
 */
class VegaEpisodeListView(private val reactContext: ThemedReactContext) : FrameLayout(reactContext) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Int = (value * density).toInt()
    private fun dpF(value: Float): Float = value * density

    private val cardWidthPx = dp(300f)
    private val cardHeightPx = dp(176f)
    private val cardGapPx = dp(14f)
    private val hPadPx = dp(8f)
    private val vPadPx = dp(12f)
    private val verticalRowStepPx = dp(64f)

    private var isHorizontal = true
    private var rows: List<VegaDetailRow> = emptyList()
    private var selectedKey: String? = null
    private var selectedIndex: Int = 0
    private var hasListFocus: Boolean = false
    private var targetKeyProp: String? = null
    private var lastAppliedFocusNonce: Int = -1
    private var focusNonceProp: Int = 0
    private var preferredFocusRequested: Boolean = false
    private var didConsumeInitialPreferredFocus: Boolean = false
    private var paused: Boolean = false

    private val layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
    private val adapter = DetailAdapter()
    private val recycler = RecyclerView(context).apply {
        this.layoutManager = this@VegaEpisodeListView.layoutManager
        this.adapter = this@VegaEpisodeListView.adapter
        clipChildren = false
        clipToPadding = false
        isFocusable = false
        isFocusableInTouchMode = false
        itemAnimator = null
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private val measureAndLayoutRunnable = Runnable {
        if (width <= 0 || height <= 0) return@Runnable
        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        layout(left, top, right, bottom)
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        clipChildren = false
        clipToPadding = false
        addView(recycler)
        applyModePadding()
    }

    private fun scheduleLayoutPass() {
        removeCallbacks(measureAndLayoutRunnable)
        post(measureAndLayoutRunnable)
    }

    private fun applyModePadding() {
        if (isHorizontal) {
            recycler.setPadding(hPadPx, vPadPx, dp(32f), vPadPx)
        } else {
            recycler.setPadding(0, dp(2f), 0, dp(2f))
        }
    }

    // ---- Props -------------------------------------------------------------

    fun setRowsProp(array: ReadableArray?) {
        val parsed = parseRows(array)
        val nextHorizontal = parsed.firstOrNull()?.isEpisode == true
        if (nextHorizontal != isHorizontal) {
            isHorizontal = nextHorizontal
            layoutManager.orientation = if (isHorizontal) RecyclerView.HORIZONTAL else RecyclerView.VERTICAL
            applyModePadding()
        }
        rows = parsed
        reconcileSelection()
        adapter.notifyDataSetChanged()
        if (rows.isNotEmpty()) {
            scrollToIndex(selectedIndex, animated = false)
        }
        scheduleLayoutPass()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (preferredFocusRequested && !didConsumeInitialPreferredFocus) {
            didConsumeInitialPreferredFocus = true
            post { requestFocus() }
        }
    }

    fun setHasTVPreferredFocusProp(preferred: Boolean) {
        preferredFocusRequested = preferred
        if (preferred && isAttachedToWindow && !didConsumeInitialPreferredFocus) {
            didConsumeInitialPreferredFocus = true
            post { requestFocus() }
        }
    }

    fun setTargetKeyProp(key: String?) {
        targetKeyProp = key?.ifEmpty { null }
        if (targetKeyProp != null) {
            val idx = rows.indexOfFirst { it.key == targetKeyProp }
            if (idx >= 0) {
                selectedIndex = idx
                selectedKey = rows[idx].key
                refreshVisibleHighlights()
                scrollToIndex(idx, animated = false)
                scheduleLayoutPass()
            }
            if (focusNonceProp > 0 && lastAppliedFocusNonce != focusNonceProp) {
                lastAppliedFocusNonce = focusNonceProp
                post { requestFocus() }
            }
        }
    }

    fun setFocusNonceProp(nonce: Int) {
        focusNonceProp = nonce
        if (nonce <= 0 || nonce == lastAppliedFocusNonce) return
        if (targetKeyProp != null) {
            lastAppliedFocusNonce = nonce
            post { requestFocus() }
        }
    }

    fun setPausedProp(isPaused: Boolean) {
        paused = isPaused
    }

    // ---- Focus & D-pad -----------------------------------------------------

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        hasListFocus = gainFocus
        refreshVisibleHighlights()
        emitFocusChange(gainFocus)
        if (gainFocus && rows.isNotEmpty()) {
            emitItemEvent("onVegaEpisodeFocused", selectedIndex)
        }
    }

    override fun focusSearch(direction: Int): View? {
        if (isHorizontal) {
            if (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT) {
                return this
            }
            return super.focusSearch(direction)
        }
        if (direction == View.FOCUS_UP && selectedIndex > 0) return this
        if (direction == View.FOCUS_DOWN && selectedIndex < rows.lastIndex) return this
        return super.focusSearch(direction)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (paused || rows.isEmpty()) return super.onKeyDown(keyCode, event)

        if (isHorizontal) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    moveSelection(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    moveSelection(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    emitItemEvent("onVegaEpisodePress", selectedIndex)
                    return true
                }
            }
        } else {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (selectedIndex < rows.lastIndex) {
                        moveSelection(1)
                        return true
                    }
                    return super.onKeyDown(keyCode, event)
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (selectedIndex > 0) {
                        moveSelection(-1)
                        return true
                    }
                    return super.onKeyDown(keyCode, event)
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    emitItemEvent("onVegaEpisodePress", selectedIndex)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun moveSelection(delta: Int) {
        if (rows.isEmpty()) return
        val next = (selectedIndex + delta).coerceIn(0, rows.lastIndex)
        if (next == selectedIndex) return

        val prev = selectedIndex
        selectedIndex = next
        selectedKey = rows[next].key
        refreshIndex(prev)
        refreshIndex(next)
        scrollToIndex(next, animated = true)
        emitItemEvent("onVegaEpisodeFocused", next)
    }

    private fun reconcileSelection() {
        if (rows.isEmpty()) {
            selectedIndex = 0
            selectedKey = null
            return
        }
        val preferred = targetKeyProp ?: selectedKey
        val idx = preferred?.let { k -> rows.indexOfFirst { it.key == k } } ?: -1
        selectedIndex = if (idx >= 0) idx else 0
        selectedKey = rows[selectedIndex].key
    }

    private fun scrollToIndex(index: Int, animated: Boolean) {
        if (!isHorizontal) return
        val clamped = index.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
        if (!animated) {
            val offset = if (clamped == 0) hPadPx else dp(24f)
            layoutManager.scrollToPositionWithOffset(clamped, offset)
            return
        }
        val child = layoutManager.findViewByPosition(clamped)
        if (child != null) {
            val margin = dp(24f)
            val maxRight = recycler.width - margin
            val dx = when {
                child.left < margin -> child.left - margin
                child.right > maxRight -> child.right - maxRight
                else -> 0
            }
            if (dx != 0) recycler.smoothScrollBy(dx, 0)
        } else {
            val scroller = object : LinearSmoothScroller(context) {
                override fun getHorizontalSnapPreference(): Int = SNAP_TO_START
                override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float {
                    return 0.35f / displayMetrics.density
                }
            }
            scroller.targetPosition = clamped
            layoutManager.startSmoothScroll(scroller)
        }
    }

    private fun refreshVisibleHighlights() {
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i))
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                applyHolderSelection(holder, hasListFocus && pos == selectedIndex)
            }
        }
    }

    private fun refreshIndex(index: Int) {
        val holder = recycler.findViewHolderForAdapterPosition(index) ?: return
        applyHolderSelection(holder, hasListFocus && index == selectedIndex)
    }

    private fun applyHolderSelection(holder: RecyclerView.ViewHolder, selected: Boolean) {
        when (holder) {
            is EpisodeCardHolder -> holder.setSelectedState(selected)
            is SourceRowHolder -> holder.setSelectedState(selected)
        }
    }

    // ---- Events ------------------------------------------------------------

    private fun emitItemEvent(eventName: String, index: Int) {
        val row = rows.getOrNull(index) ?: return
        val payload = Arguments.createMap().apply {
            putString("key", row.key)
            putInt("index", index)
            putInt("rowY", if (isHorizontal) 0 else index * verticalRowStepPx)
            putInt("rowHeight", if (isHorizontal) cardHeightPx else verticalRowStepPx)
        }
        dispatchEvent(eventName, payload)
    }

    private fun emitFocusChange(focused: Boolean) {
        dispatchEvent(
            "onVegaEpisodeFocusChange",
            Arguments.createMap().apply { putBoolean("focused", focused) },
        )
    }

    private fun dispatchEvent(eventName: String, payload: WritableMap) {
        val dispatcher = UIManagerHelper.getEventDispatcherForReactTag(reactContext, id) ?: return
        val surfaceId = UIManagerHelper.getSurfaceId(this)
        dispatcher.dispatchEvent(DirectEvent(surfaceId, id, eventName, payload))
    }

    private class DirectEvent(
        surfaceId: Int,
        viewTag: Int,
        private val name: String,
        private val data: WritableMap,
    ) : Event<DirectEvent>(surfaceId, viewTag) {
        override fun getEventName(): String = name
        override fun getEventData(): WritableMap = data
    }

    // ---- Adapter & ViewHolders ---------------------------------------------

    private inner class DetailAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int): Int =
            if (rows[position].isEpisode) TYPE_EPISODE_CARD else TYPE_SOURCE_ROW

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == TYPE_EPISODE_CARD) {
                EpisodeCardHolder(parent.context)
            } else {
                SourceRowHolder(parent.context)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            val selected = hasListFocus && position == selectedIndex
            when (holder) {
                is EpisodeCardHolder -> {
                    holder.bind(row, selected) {
                        val prev = selectedIndex
                        selectedIndex = position
                        selectedKey = row.key
                        refreshIndex(prev)
                        refreshIndex(position)
                        emitItemEvent("onVegaEpisodePress", position)
                    }
                }
                is SourceRowHolder -> {
                    holder.bind(row, selected) {
                        val prev = selectedIndex
                        selectedIndex = position
                        selectedKey = row.key
                        refreshIndex(prev)
                        refreshIndex(position)
                        emitItemEvent("onVegaEpisodePress", position)
                    }
                }
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                applyHolderSelection(holder, hasListFocus && pos == selectedIndex)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is EpisodeCardHolder) holder.recycle()
        }
    }

    private inner class EpisodeCardHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val root = itemView as FrameLayout
        private var boundThumb: String? = null
        private val radiusPx = dpF(12f)
        private val borderPx = dp(2.5f)

        private val bgDrawable = GradientDrawable().apply {
            setColor(Color.parseColor("#16161E"))
            cornerRadius = radiusPx
        }

        private val borderDrawable = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radiusPx
            setStroke(borderPx, Color.argb(20, 255, 255, 255))
        }

        private val borderOverlay = View(ctx).apply {
            background = borderDrawable
        }

        private val thumbView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        private val scrimView = View(ctx).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(26, 10, 10, 14),
                    Color.argb(184, 10, 10, 14),
                    Color.argb(245, 10, 10, 14),
                ),
            )
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        private val resumeBadge = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = GradientDrawable().apply {
                setColor(Color.argb(217, 138, 92, 246))
                cornerRadius = dpF(5f)
            }
            visibility = View.GONE
        }

        private val episodeBadge = TextView(ctx).apply {
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            background = GradientDrawable().apply {
                setColor(Color.argb(115, 0, 0, 0))
                cornerRadius = dpF(5f)
            }
            visibility = View.GONE
        }

        private val titleText = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        private val overviewText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setLineSpacing(dpF(2f), 1f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }

        private val runtimeText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            visibility = View.GONE
        }

        private val ratingTag = TextView(ctx).apply {
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(4f), dp(1f), dp(4f), dp(1f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5C518"))
                cornerRadius = dpF(3f)
            }
            visibility = View.GONE
        }

        private val ratingVal = TextView(ctx).apply {
            setTextColor(Color.parseColor("#F5C518"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            visibility = View.GONE
        }

        private val sizeText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            visibility = View.GONE
        }

        private val dateText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }

        init {
            root.layoutParams = RecyclerView.LayoutParams(cardWidthPx, cardHeightPx).apply {
                rightMargin = cardGapPx
            }
            root.background = bgDrawable
            root.clipToOutline = true
            root.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }

            root.addView(thumbView)
            root.addView(scrimView)
            root.addView(
                resumeBadge,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(8f)
                    rightMargin = dp(8f)
                },
            )

            val metaRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    runtimeText,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(10f) },
                )
                addView(
                    ratingTag,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(4f) },
                )
                addView(
                    ratingVal,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(10f) },
                )
                addView(
                    sizeText,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(10f) },
                )
                addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
                addView(dateText)
            }

            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f), 0, dp(12f), dp(10f))
                addView(
                    episodeBadge,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(4f) },
                )
                addView(
                    titleText,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(3f) },
                )
                addView(
                    overviewText,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6f) },
                )
                addView(
                    metaRow,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

            root.addView(
                body,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
            )
            root.addView(
                borderOverlay,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
            )
        }

        fun bind(row: VegaDetailRow, selected: Boolean, onClick: () -> Unit) {
            if (row.thumb.isNotBlank()) {
                thumbView.visibility = View.VISIBLE
                if (boundThumb != row.thumb) {
                    boundThumb = row.thumb
                    val req = ImageRequest.Builder(root.context)
                        .data(row.thumb)
                        .size(cardWidthPx, cardHeightPx)
                        .target(thumbView)
                        .build()
                    getSharedImageLoader(root.context).enqueue(req)
                }
            } else {
                boundThumb = null
                thumbView.dispose()
                thumbView.setImageDrawable(null)
                thumbView.visibility = View.INVISIBLE
            }

            if (row.resumeLabel.isNotBlank()) {
                resumeBadge.text = row.resumeLabel
                resumeBadge.visibility = View.VISIBLE
            } else {
                resumeBadge.visibility = View.GONE
            }

            if (row.episodeNumber != null) {
                episodeBadge.text = "EPISODE ${row.episodeNumber}"
                episodeBadge.visibility = View.VISIBLE
            } else {
                episodeBadge.visibility = View.GONE
            }

            titleText.text = row.cardTitle.ifBlank { row.title }

            if (row.overview.isNotBlank()) {
                overviewText.text = row.overview
                overviewText.visibility = View.VISIBLE
            } else {
                overviewText.visibility = View.GONE
            }

            if (row.runtimeLabel.isNotBlank()) {
                runtimeText.text = "\u23F1 ${row.runtimeLabel}"
                runtimeText.visibility = View.VISIBLE
            } else {
                runtimeText.visibility = View.GONE
            }

            if (row.ratingLabel.isNotBlank()) {
                ratingTag.text = row.ratingSource.ifBlank { "IMDb" }
                ratingVal.text = row.ratingLabel
                ratingTag.visibility = View.VISIBLE
                ratingVal.visibility = View.VISIBLE
            } else {
                ratingTag.visibility = View.GONE
                ratingVal.visibility = View.GONE
            }

            if (row.sizeLabel.isNotBlank()) {
                sizeText.text = row.sizeLabel
                sizeText.visibility = View.VISIBLE
            } else {
                sizeText.visibility = View.GONE
            }

            if (row.releaseDate.isNotBlank()) {
                dateText.text = row.releaseDate
                dateText.visibility = View.VISIBLE
            } else {
                dateText.visibility = View.GONE
            }

            root.setOnClickListener { onClick() }
            setSelectedState(selected)
        }

        fun setSelectedState(selected: Boolean) {
            borderDrawable.setStroke(
                borderPx,
                if (selected) Color.parseColor("#8A5CF6") else Color.argb(20, 255, 255, 255),
            )
            borderOverlay.invalidate()
            root.scaleX = if (selected) 1.03f else 1.0f
            root.scaleY = if (selected) 1.03f else 1.0f
            root.elevation = if (selected) dpF(10f) else 0f
        }

        fun recycle() {
            boundThumb = null
            thumbView.dispose()
            thumbView.setImageDrawable(null)
        }
    }

    private inner class SourceRowHolder(ctx: Context) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val root = itemView as LinearLayout
        private val borderPx = dp(2f)
        private val bg = GradientDrawable().apply {
            setColor(Color.argb(153, 22, 22, 30))
            cornerRadius = dpF(10f)
            setStroke(borderPx, Color.TRANSPARENT)
        }

        private val playCircleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(26, 255, 255, 255))
        }

        private val playIcon = TextView(ctx).apply {
            text = "\u25B6"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = playCircleBg
        }

        private val titleText = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        private val sizeBadge = TextView(ctx).apply {
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply {
                setColor(Color.argb(31, 255, 255, 255))
                cornerRadius = dpF(4f)
            }
            visibility = View.GONE
        }

        private val resumeBadge = TextView(ctx).apply {
            setTextColor(Color.parseColor("#A78BFA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply {
                setColor(Color.argb(46, 138, 92, 246))
                cornerRadius = dpF(4f)
            }
            visibility = View.GONE
        }

        init {
            root.orientation = LinearLayout.HORIZONTAL
            root.gravity = Gravity.CENTER_VERTICAL
            root.setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            root.background = bg
            root.layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                dp(54f),
            ).apply {
                bottomMargin = dp(10f)
            }

            root.addView(
                playIcon,
                LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginEnd = dp(10f) },
            )
            root.addView(
                titleText,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            root.addView(
                sizeBadge,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8f) },
            )
            root.addView(
                resumeBadge,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8f) },
            )
        }

        fun bind(row: VegaDetailRow, selected: Boolean, onClick: () -> Unit) {
            titleText.text = row.title
            if (row.sizeLabel.isNotBlank()) {
                sizeBadge.text = row.sizeLabel
                sizeBadge.visibility = View.VISIBLE
            } else {
                sizeBadge.visibility = View.GONE
            }
            if (row.resumeLabel.isNotBlank()) {
                resumeBadge.text = row.resumeLabel
                resumeBadge.visibility = View.VISIBLE
            } else {
                resumeBadge.visibility = View.GONE
            }
            root.setOnClickListener { onClick() }
            setSelectedState(selected)
        }

        fun setSelectedState(selected: Boolean) {
            bg.setStroke(borderPx, if (selected) Color.parseColor("#8A5CF6") else Color.TRANSPARENT)
            playCircleBg.setColor(
                if (selected) Color.parseColor("#8A5CF6") else Color.argb(26, 255, 255, 255),
            )
            root.scaleX = if (selected) 1.02f else 1.0f
            root.scaleY = if (selected) 1.02f else 1.0f
            root.invalidate()
        }
    }

    companion object {
        private const val TYPE_EPISODE_CARD = 0
        private const val TYPE_SOURCE_ROW = 1

        @Volatile
        private var sharedImageLoader: ImageLoader? = null

        private fun getSharedImageLoader(context: Context): ImageLoader {
            return sharedImageLoader ?: synchronized(this) {
                sharedImageLoader ?: ImageLoader.Builder(context.applicationContext)
                    .okHttpClient { OkHttpClientProvider.getOkHttpClient() }
                    .crossfade(false)
                    .build()
                    .also { sharedImageLoader = it }
            }
        }

        private fun parseRows(array: ReadableArray?): List<VegaDetailRow> {
            if (array == null) return emptyList()
            val out = ArrayList<VegaDetailRow>(array.size())
            for (i in 0 until array.size()) {
                val map = array.getMap(i) ?: continue
                val key = map.getString("key").orEmpty()
                if (key.isEmpty()) continue
                val epNum = if (map.hasKey("episodeNumber") && !map.isNull("episodeNumber")) {
                    map.getInt("episodeNumber")
                } else {
                    null
                }
                out.add(
                    VegaDetailRow(
                        key = key,
                        index = if (map.hasKey("index")) map.getInt("index") else i,
                        isEpisode = map.hasKey("isEpisode") && map.getBoolean("isEpisode"),
                        title = map.getString("title").orEmpty(),
                        cardTitle = map.getString("cardTitle").orEmpty(),
                        thumb = map.getString("thumb").orEmpty(),
                        overview = map.getString("overview").orEmpty(),
                        releaseDate = map.getString("releaseDate").orEmpty(),
                        sizeLabel = map.getString("sizeLabel").orEmpty(),
                        episodeNumber = epNum,
                        runtimeLabel = map.getString("runtimeLabel").orEmpty(),
                        ratingLabel = map.getString("ratingLabel").orEmpty(),
                        ratingSource = map.getString("ratingSource").orEmpty(),
                        isResumeTarget = map.hasKey("isResumeTarget") && map.getBoolean("isResumeTarget"),
                        resumeLabel = map.getString("resumeLabel").orEmpty(),
                    ),
                )
            }
            return out
        }
    }
}
