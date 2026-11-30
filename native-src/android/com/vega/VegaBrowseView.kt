package com.vega

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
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
import kotlin.math.abs

data class VegaBrowseItem(
    val id: String,
    val title: String,
    val poster: String,
    val cardType: String, // "poster" | "compact" | "live"
    val progressPercent: Int,
    val badge: String,
)

data class VegaBrowseRow(
    val key: String,
    val title: String,
    val sourceLabel: String?,
    val loading: Boolean,
    val isHistory: Boolean,
    val items: List<VegaBrowseItem>,
)

/**
 * Native Android TV browse grid (vertical RecyclerView of horizontal
 * RecyclerView rows) backed by Coil image loading & recycling.
 *
 * Holds Android focus on the single host ViewGroup and drives selection via
 * hardware D-pad keys so held-key scrolling across hundreds of posters never
 * drops focus or triggers RN ScrollView bridge chatter.
 */
class VegaBrowseView(private val reactContext: ThemedReactContext) : FrameLayout(reactContext) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Int = (value * density).toInt()
    private fun dpF(value: Float): Float = value * density

    private val rowHeightPx = dp(235f)
    private val cardGapPx = dp(14f)
    private val rowPaddingLeftPx = dp(20f)
    private val rowPaddingRightPx = dp(60f)
    private val rowPaddingVerticalPx = dp(10f)
    private val revealMarginPx = dp(36f)

    private val sharedCardPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(VIEW_TYPE_POSTER, 48)
        setMaxRecycledViews(VIEW_TYPE_LIVE, 24)
        setMaxRecycledViews(VIEW_TYPE_SKELETON, 20)
    }

    private val verticalLayoutManager = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
    private val verticalRecycler = RecyclerView(context).apply {
        layoutManager = verticalLayoutManager
        clipChildren = true
        clipToPadding = false
        isFocusable = false
        isFocusableInTouchMode = false
        itemAnimator = null
        setPadding(0, 0, 0, dp(300f))
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private val rowsAdapter = RowsAdapter()

    private var rows: List<VegaBrowseRow> = emptyList()
    private var selectedRowKey: String? = null
    private var selectedRowIndex: Int = 0
    private var selectedColIndex: Int = 0
    private var pendingRestoreRowKey: String? = null
    private var pendingRestoreCol: Int? = null
    private var hasBrowseFocus: Boolean = false
    private var allowExitUp: Boolean = false
    private var nextFocusUpTag: Int? = null
    private var preferredFocusRequested: Boolean = false
    private var didConsumeInitialPreferredFocus: Boolean = false
    private var longPressTriggeredForKey: Boolean = false
    private val lastNeedMoreCountByRow = mutableMapOf<String, Int>()
    private val scrollXByRowKey = mutableMapOf<String, Int>()
    private val lastColByRowKey = mutableMapOf<String, Int>()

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
        clipChildren = true
        clipToPadding = true
        clipToOutline = true
        verticalRecycler.adapter = rowsAdapter
        addView(verticalRecycler)
    }

    private fun scheduleLayoutPass() {
        removeCallbacks(measureAndLayoutRunnable)
        post(measureAndLayoutRunnable)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val bottomPad = (h - rowHeightPx).coerceAtLeast(dp(60f))
        verticalRecycler.setPadding(0, 0, 0, bottomPad)
        scheduleLayoutPass()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (preferredFocusRequested && !didConsumeInitialPreferredFocus) {
            didConsumeInitialPreferredFocus = true
            post { requestFocus() }
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        hasBrowseFocus = gainFocus
        refreshVisibleRowHighlights()
        emitBrowseFocusChange(gainFocus)
        if (gainFocus) {
            emitCurrentItemFocused()
        }
    }

    // ---- Props -------------------------------------------------------------

    fun currentCol(): Int = selectedColIndex

    fun setRowsProp(array: ReadableArray?) {
        val parsed = parseRows(array)
        val prevRowKey = pendingRestoreRowKey ?: selectedRowKey
        val prevCol = pendingRestoreCol ?: selectedColIndex
        rows = parsed

        if (rows.isNotEmpty()) {
            pendingRestoreRowKey = null
            pendingRestoreCol = null
        }

        reconcileSelectionAfterRowsUpdate(prevRowKey, prevCol)
        rowsAdapter.notifyDataSetChanged()
        scrollToSelectedPosition(animated = false)
        scheduleLayoutPass()
    }

    fun setSelectedPositionProp(rowKey: String?, col: Int?) {
        if (rowKey != null) {
            selectedRowKey = rowKey.ifEmpty { null }
            pendingRestoreRowKey = selectedRowKey
        }
        if (col != null) {
            selectedColIndex = col.coerceAtLeast(0)
            pendingRestoreCol = selectedColIndex
        }
        if (rows.isNotEmpty()) {
            val targetKey = pendingRestoreRowKey ?: selectedRowKey
            val targetCol = pendingRestoreCol ?: selectedColIndex
            pendingRestoreRowKey = null
            pendingRestoreCol = null
            reconcileSelectionAfterRowsUpdate(targetKey, targetCol)
            refreshVisibleRowHighlights()
            scrollToSelectedPosition(animated = false)
        }
    }

    fun setAllowExitUpProp(allow: Boolean) {
        allowExitUp = allow
    }

    fun setNextFocusUpTagProp(tag: Int?) {
        nextFocusUpTag = tag
    }

    fun setHasTVPreferredFocusProp(preferred: Boolean) {
        preferredFocusRequested = preferred
        if (preferred && isAttachedToWindow && !didConsumeInitialPreferredFocus) {
            didConsumeInitialPreferredFocus = true
            post { requestFocus() }
        }
    }

    fun focusBrowse() {
        post { requestFocus() }
    }

    fun selectPosition(rowKey: String, col: Int) {
        val idx = rows.indexOfFirst { it.key == rowKey }
        if (idx < 0) return
        selectAt(idx, col, animated = true, emitEvent = true)
    }

    // ---- Focus & D-Pad Navigation ------------------------------------------

    /**
     * Cooperates with `NavRailManager.handleDpadLeft`:
     * - When col > 0, return `this` so MainActivity lets DPAD_LEFT reach `onKeyDown`.
     * - When col == 0, return `null` so `NavRailManager` focuses the active rail item.
     */
    override fun focusSearch(direction: Int): View? {
        return when (direction) {
            View.FOCUS_LEFT -> if (selectedColIndex > 0) this else null
            View.FOCUS_UP -> {
                if (selectedRowIndex == 0 && allowExitUp) {
                    resolveNextFocusUpView() ?: super.focusSearch(direction)
                } else {
                    this
                }
            }
            View.FOCUS_DOWN, View.FOCUS_RIGHT -> this
            else -> super.focusSearch(direction)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (rows.isEmpty()) return super.onKeyDown(keyCode, event)

        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                moveHorizontal(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (selectedColIndex > 0) {
                    moveHorizontal(-1)
                    return true
                }
                return false
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                moveVertical(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (selectedRowIndex > 0) {
                    moveVertical(-1)
                    return true
                }
                if (allowExitUp) {
                    resolveNextFocusUpView()?.requestFocus()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.repeatCount == 0) {
                    longPressTriggeredForKey = false
                } else if (event.repeatCount >= 3 && !longPressTriggeredForKey) {
                    longPressTriggeredForKey = true
                    emitCurrentItemAction("onVegaItemLongPress")
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            val wasLongPress = longPressTriggeredForKey
            longPressTriggeredForKey = false
            if (!wasLongPress && rows.isNotEmpty()) {
                emitCurrentItemAction("onVegaItemPress")
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun moveHorizontal(delta: Int) {
        val row = rows.getOrNull(selectedRowIndex) ?: return
        if (row.items.isEmpty()) return
        val nextCol = (selectedColIndex + delta).coerceIn(0, row.items.lastIndex)
        if (nextCol == selectedColIndex) return
        selectAt(selectedRowIndex, nextCol, animated = true, emitEvent = true)
    }

    private fun moveVertical(delta: Int) {
        val nextRowIdx = (selectedRowIndex + delta).coerceIn(0, rows.lastIndex)
        if (nextRowIdx == selectedRowIndex) return

        val visualX = getVisualX(selectedRowIndex, selectedColIndex)
        val targetRow = rows[nextRowIdx]
        val nextCol = findColNearVisualX(nextRowIdx, visualX, targetRow)
        selectAt(nextRowIdx, nextCol, animated = true, emitEvent = true)
    }

    private fun selectAt(rowIndex: Int, colIndex: Int, animated: Boolean, emitEvent: Boolean) {
        val clampedRow = rowIndex.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
        val row = rows.getOrNull(clampedRow) ?: return
        val clampedCol = if (row.items.isEmpty()) 0 else colIndex.coerceIn(0, row.items.lastIndex)

        val prevRow = selectedRowIndex
        val prevCol = selectedColIndex
        selectedRowIndex = clampedRow
        selectedRowKey = row.key
        selectedColIndex = clampedCol
        lastColByRowKey[row.key] = clampedCol

        if (prevRow != clampedRow) {
            updateRowSelectionVisuals(prevRow)
            scrollVerticalToRow(clampedRow, animated)
            updateRowSelectionVisuals(clampedRow)
        } else {
            updateRowSelectionVisuals(clampedRow, prevCol)
        }
        scrollHorizontalToCol(clampedRow, clampedCol, animated)

        if (row.items.isNotEmpty() && clampedCol >= row.items.size - LOAD_MORE_LOOKAHEAD) {
            val lastCount = lastNeedMoreCountByRow[row.key]
            if (lastCount != row.items.size) {
                lastNeedMoreCountByRow[row.key] = row.items.size
                emitNeedMore(row.key, clampedRow)
            }
        }

        if (emitEvent) {
            emitCurrentItemFocused()
        }
    }

    private fun reconcileSelectionAfterRowsUpdate(prevRowKey: String?, prevCol: Int) {
        if (rows.isEmpty()) {
            selectedRowIndex = 0
            selectedRowKey = null
            selectedColIndex = 0
            return
        }

        val foundIdx = prevRowKey?.let { key -> rows.indexOfFirst { it.key == key } } ?: -1
        val nextRowIdx = if (foundIdx >= 0) foundIdx else 0
        val row = rows[nextRowIdx]
        val nextCol = if (row.items.isEmpty()) 0 else prevCol.coerceIn(0, row.items.lastIndex)

        val changed = foundIdx < 0 || nextCol != prevCol
        selectedRowIndex = nextRowIdx
        selectedRowKey = row.key
        selectedColIndex = nextCol

        if (changed && hasBrowseFocus) {
            emitCurrentItemFocused()
        }
    }

    private fun scrollToSelectedPosition(animated: Boolean) {
        if (rows.isEmpty()) return
        scrollVerticalToRow(selectedRowIndex, animated)
        scrollHorizontalToCol(selectedRowIndex, selectedColIndex, animated)
    }

    private fun scrollVerticalToRow(rowIndex: Int, animated: Boolean) {
        if (!animated) {
            verticalLayoutManager.scrollToPositionWithOffset(rowIndex, 0)
            return
        }
        val scroller = object : LinearSmoothScroller(context) {
            override fun getVerticalSnapPreference(): Int = SNAP_TO_START
            override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float {
                return 0.45f / displayMetrics.density
            }
        }
        scroller.targetPosition = rowIndex
        verticalLayoutManager.startSmoothScroll(scroller)
    }

    private fun scrollHorizontalToCol(rowIndex: Int, colIndex: Int, animated: Boolean) {
        val rowHolder = verticalRecycler.findViewHolderForAdapterPosition(rowIndex) as? RowViewHolder
        if (rowHolder == null) {
            verticalRecycler.post {
                val attached = verticalRecycler.findViewHolderForAdapterPosition(rowIndex) as? RowViewHolder
                    ?: return@post
                attached.refreshFocusStates()
                if (rowIndex == selectedRowIndex) {
                    attached.ensureColVisible(colIndex)
                }
            }
            return
        }
        rowHolder.scrollToCol(colIndex, animated)
    }

    private fun getVisualX(rowIndex: Int, colIndex: Int): Int {
        val row = rows.getOrNull(rowIndex) ?: return rowPaddingLeftPx
        val rowHolder = verticalRecycler.findViewHolderForAdapterPosition(rowIndex) as? RowViewHolder
        rowHolder?.getVisualXForCol(colIndex)?.let { return it }

        val step = cardWidthPx(row, colIndex) + cardGapPx
        val scrollX = scrollXByRowKey[row.key] ?: 0
        return rowPaddingLeftPx + colIndex * step - scrollX
    }

    private fun findColNearVisualX(rowIndex: Int, visualX: Int, targetRow: VegaBrowseRow): Int {
        if (targetRow.items.isEmpty()) return 0
        val rowHolder = verticalRecycler.findViewHolderForAdapterPosition(rowIndex) as? RowViewHolder
        rowHolder?.findColNearVisualX(visualX)?.let { return it }

        val scrollX = scrollXByRowKey[targetRow.key] ?: 0
        var bestCol = 0
        var bestDist = Int.MAX_VALUE
        var x = rowPaddingLeftPx - scrollX
        for (i in targetRow.items.indices) {
            val dist = abs(x - visualX)
            if (dist < bestDist) {
                bestDist = dist
                bestCol = i
            }
            x += cardWidthPx(targetRow, i) + cardGapPx
        }
        return bestCol
    }

    private fun refreshVisibleRowHighlights() {
        for (i in 0 until verticalRecycler.childCount) {
            val holder = verticalRecycler.getChildViewHolder(verticalRecycler.getChildAt(i)) as? RowViewHolder
            holder?.refreshFocusStates()
        }
    }

    private fun updateRowSelectionVisuals(rowIndex: Int, onlyOldCol: Int? = null) {
        val rowHolder = verticalRecycler.findViewHolderForAdapterPosition(rowIndex) as? RowViewHolder ?: return
        if (onlyOldCol != null) {
            rowHolder.refreshCol(onlyOldCol)
            rowHolder.refreshCol(selectedColIndex)
        } else {
            rowHolder.refreshFocusStates()
        }
    }

    private fun cardWidthPx(row: VegaBrowseRow, col: Int): Int {
        val item = row.items.getOrNull(col)
        return when {
            item?.cardType == "live" -> dp(210f)
            item?.cardType == "compact" || row.isHistory -> dp(126f)
            else -> dp(132f)
        }
    }

    private fun resolveNextFocusUpView(): View? {
        val tag = nextFocusUpTag ?: return null
        return try {
            UIManagerHelper.getUIManagerForReactTag(reactContext, tag)?.resolveView(tag)
        } catch (_: Exception) {
            null
        }
    }

    // ---- Events ------------------------------------------------------------

    private fun emitCurrentItemFocused() {
        emitCurrentItemAction("onVegaItemFocused")
    }

    private fun emitCurrentItemAction(eventName: String) {
        val row = rows.getOrNull(selectedRowIndex) ?: return
        val item = row.items.getOrNull(selectedColIndex) ?: return
        val payload = Arguments.createMap().apply {
            putString("rowKey", row.key)
            putInt("rowIndex", selectedRowIndex)
            putInt("colIndex", selectedColIndex)
            putString("itemId", item.id)
        }
        dispatchEvent(eventName, payload)
    }

    private fun emitNeedMore(rowKey: String, rowIndex: Int) {
        dispatchEvent(
            "onVegaNeedMore",
            Arguments.createMap().apply {
                putString("rowKey", rowKey)
                putInt("rowIndex", rowIndex)
            },
        )
    }

    private fun emitBrowseFocusChange(focused: Boolean) {
        dispatchEvent(
            "onVegaBrowseFocusChange",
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

    // ---- Vertical Rows Adapter -------------------------------------------

    private inner class RowsAdapter : RecyclerView.Adapter<RowViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowViewHolder {
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    rowHeightPx,
                )
            }
            return RowViewHolder(container)
        }

        override fun onBindViewHolder(holder: RowViewHolder, position: Int) {
            holder.bind(rows[position], position)
        }

        override fun onViewAttachedToWindow(holder: RowViewHolder) {
            super.onViewAttachedToWindow(holder)
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                holder.syncRowIndex(pos)
            }
            holder.refreshFocusStates()
            if (holder.isRowIndex(selectedRowIndex)) {
                holder.ensureColVisible(selectedColIndex)
            }
        }

        override fun getItemCount(): Int = rows.size
    }

    private inner class RowViewHolder(container: LinearLayout) : RecyclerView.ViewHolder(container) {
        private val titleText = TextView(container.context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.01f
            maxLines = 1
            maxWidth = dp(520f)
            ellipsize = TextUtils.TruncateAt.END
        }

        private val sourcePill = TextView(container.context).apply {
            setTextColor(Color.parseColor("#8A5CF6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.04f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = GradientDrawable().apply {
                setColor(Color.argb(31, 138, 92, 246))
                cornerRadius = dpF(6f)
            }
            setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            visibility = View.GONE
        }

        private val headerRow = LinearLayout(container.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = rowPaddingLeftPx
                rightMargin = dp(24f)
                bottomMargin = dp(6f)
            }
            addView(
                titleText,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                },
            )
            addView(
                sourcePill,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        private val hLayoutManager = LinearLayoutManager(container.context, RecyclerView.HORIZONTAL, false)
        private val hAdapter = CardsAdapter()
        private val hRecycler = RecyclerView(container.context).apply {
            layoutManager = hLayoutManager
            adapter = hAdapter
            setRecycledViewPool(sharedCardPool)
            clipChildren = false
            clipToPadding = false
            isFocusable = false
            isFocusableInTouchMode = false
            itemAnimator = null
            setPadding(rowPaddingLeftPx, rowPaddingVerticalPx, rowPaddingRightPx, rowPaddingVerticalPx)
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: android.graphics.Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State,
                ) {
                    outRect.right = cardGapPx
                }
            })
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    boundRow?.let { r ->
                        scrollXByRowKey[r.key] = recyclerView.computeHorizontalScrollOffset()
                    }
                }
            })
        }

        private var boundRow: VegaBrowseRow? = null
        private var boundRowIndex: Int = 0

        init {
            container.addView(headerRow)
            val recyclerLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = -rowPaddingVerticalPx
                bottomMargin = -rowPaddingVerticalPx
            }
            container.addView(hRecycler, recyclerLp)
        }

        fun bind(row: VegaBrowseRow, rowIndex: Int) {
            val sameRow = boundRow?.key == row.key
            boundRow = row
            boundRowIndex = rowIndex

            titleText.text = row.title
            if (!row.sourceLabel.isNullOrBlank()) {
                sourcePill.text = row.sourceLabel
                sourcePill.visibility = View.VISIBLE
            } else {
                sourcePill.visibility = View.GONE
            }

            // Recompute width weighting so title truncates only if needed and pill hugs it.
            (titleText.layoutParams as LinearLayout.LayoutParams).apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                weight = 0f
            }

            hAdapter.setRowData(row, rowIndex)
            if (!sameRow) {
                val restoreCol = if (rowIndex == selectedRowIndex) {
                    selectedColIndex
                } else {
                    lastColByRowKey[row.key] ?: 0
                }
                if (restoreCol > 0) {
                    scrollToCol(restoreCol, animated = false)
                } else {
                    hLayoutManager.scrollToPositionWithOffset(0, rowPaddingLeftPx)
                }
            } else if (rowIndex == selectedRowIndex) {
                scrollToCol(selectedColIndex, animated = false)
            }
        }

        fun syncRowIndex(rowIndex: Int) {
            boundRowIndex = rowIndex
            hAdapter.syncRowIndex(rowIndex)
        }

        fun isRowIndex(rowIndex: Int): Boolean = boundRowIndex == rowIndex

        fun ensureColVisible(col: Int) {
            if (hRecycler.width <= 0) {
                hRecycler.post {
                    if (isRowIndex(selectedRowIndex)) {
                        scrollToCol(selectedColIndex, animated = true)
                    }
                }
                return
            }
            scrollToCol(col, animated = true)
        }

        fun refreshFocusStates() {
            val currentRowIdx = bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: boundRowIndex
            for (i in 0 until hRecycler.childCount) {
                val child = hRecycler.getChildAt(i)
                val holder = hRecycler.getChildViewHolder(child)
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    updateCardSelection(holder, currentRowIdx == selectedRowIndex && pos == selectedColIndex)
                }
            }
        }

        fun refreshCol(col: Int) {
            val currentRowIdx = bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: boundRowIndex
            val holder = hRecycler.findViewHolderForAdapterPosition(col) ?: return
            updateCardSelection(holder, currentRowIdx == selectedRowIndex && col == selectedColIndex)
        }

        fun scrollToCol(col: Int, animated: Boolean) {
            val row = boundRow ?: return
            if (row.items.isEmpty()) return
            val target = col.coerceIn(0, row.items.lastIndex)
            if (!animated) {
                val offset = if (target == 0) rowPaddingLeftPx else revealMarginPx
                hLayoutManager.scrollToPositionWithOffset(target, offset)
                return
            }

            val child = hLayoutManager.findViewByPosition(target)
            if (child != null) {
                val desiredLeft = if (target == 0) rowPaddingLeftPx else revealMarginPx
                val maxRight = hRecycler.width - rowPaddingRightPx
                val dx = when {
                    child.left < desiredLeft -> child.left - desiredLeft
                    child.right > maxRight -> child.right - maxRight
                    else -> 0
                }
                if (dx != 0) hRecycler.smoothScrollBy(dx, 0)
            } else {
                val scroller = object : LinearSmoothScroller(hRecycler.context) {
                    override fun getHorizontalSnapPreference(): Int = SNAP_TO_START
                    override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float {
                        return 0.35f / displayMetrics.density
                    }
                }
                scroller.targetPosition = target
                hLayoutManager.startSmoothScroll(scroller)
            }
        }

        fun getVisualXForCol(col: Int): Int? {
            val child = hLayoutManager.findViewByPosition(col) ?: return null
            return child.left
        }

        fun findColNearVisualX(visualX: Int): Int? {
            if (hRecycler.childCount == 0) return null
            var bestCol: Int? = null
            var bestDist = Int.MAX_VALUE
            for (i in 0 until hRecycler.childCount) {
                val child = hRecycler.getChildAt(i)
                val pos = hRecycler.getChildAdapterPosition(child)
                if (pos == RecyclerView.NO_POSITION) continue
                val dist = abs(child.left - visualX)
                if (dist < bestDist) {
                    bestDist = dist
                    bestCol = pos
                }
            }
            return bestCol
        }

        private fun updateCardSelection(holder: RecyclerView.ViewHolder, selected: Boolean) {
            val active = selected && hasBrowseFocus
            when (holder) {
                is PosterCardHolder -> holder.setSelectedState(active)
                is LiveCardHolder -> holder.setSelectedState(active)
            }
        }
    }

    // ---- Horizontal Cards Adapter ----------------------------------------

    private inner class CardsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var row: VegaBrowseRow? = null
        private var rowIndex: Int = 0

        fun setRowData(nextRow: VegaBrowseRow, nextRowIndex: Int) {
            row = nextRow
            rowIndex = nextRowIndex
            notifyDataSetChanged()
        }

        fun syncRowIndex(nextRowIndex: Int) {
            rowIndex = nextRowIndex
        }

        override fun getItemViewType(position: Int): Int {
            val r = row ?: return VIEW_TYPE_SKELETON
            if (r.items.isEmpty() && r.loading) return VIEW_TYPE_SKELETON
            return if (r.items[position].cardType == "live") VIEW_TYPE_LIVE else VIEW_TYPE_POSTER
        }

        override fun getItemCount(): Int {
            val r = row ?: return 0
            return if (r.items.isEmpty() && r.loading) SKELETON_COUNT else r.items.size
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                VIEW_TYPE_SKELETON -> SkeletonHolder(createSkeletonView(parent.context))
                VIEW_TYPE_LIVE -> LiveCardHolder(parent.context)
                else -> PosterCardHolder(parent.context)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val r = row ?: return
            val isSelected = hasBrowseFocus && rowIndex == selectedRowIndex && position == selectedColIndex
            when (holder) {
                is PosterCardHolder -> {
                    val item = r.items[position]
                    holder.bind(item, r.isHistory, isSelected) {
                        selectAt(rowIndex, position, animated = true, emitEvent = true)
                        emitCurrentItemAction("onVegaItemPress")
                    }
                    if (r.isHistory) {
                        holder.itemView.setOnLongClickListener {
                            selectAt(rowIndex, position, animated = true, emitEvent = true)
                            emitCurrentItemAction("onVegaItemLongPress")
                            true
                        }
                    } else {
                        holder.itemView.setOnLongClickListener(null)
                    }
                }
                is LiveCardHolder -> {
                    val item = r.items[position]
                    holder.bind(item, isSelected) {
                        selectAt(rowIndex, position, animated = true, emitEvent = true)
                        emitCurrentItemAction("onVegaItemPress")
                    }
                }
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            val active = hasBrowseFocus && rowIndex == selectedRowIndex && pos == selectedColIndex
            when (holder) {
                is PosterCardHolder -> holder.setSelectedState(active)
                is LiveCardHolder -> holder.setSelectedState(active)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            when (holder) {
                is PosterCardHolder -> holder.recycle()
                is LiveCardHolder -> holder.recycle()
            }
        }
    }

    private class SkeletonHolder(view: View) : RecyclerView.ViewHolder(view)

    private fun createSkeletonView(ctx: Context): View = View(ctx).apply {
        layoutParams = RecyclerView.LayoutParams(dp(132f), dp(198f))
        background = GradientDrawable().apply {
            setColor(Color.argb(15, 255, 255, 255))
            cornerRadius = dpF(12f)
        }
    }

    private inner class PosterCardHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val root = itemView as FrameLayout
        private var boundUrl: String? = null
        private val borderStrokePx = dp(3f)
        private val cornerRadiusPx = dpF(12f)
        private val innerRadiusPx = dpF(9f)

        private val innerBox = FrameLayout(ctx).apply {
            setBackgroundColor(Color.parseColor("#16161E"))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, innerRadiusPx)
                }
            }
        }

        private val fallbackTitle = TextView(ctx).apply {
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
        }

        private val imageView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }

        private val percentText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#D1D5DB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }

        private val progressFill = View(ctx).apply {
            setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(Color.parseColor("#8A5CF6"))
                    cornerRadius = dpF(1.5f)
                },
            )
        }

        private val progressTrack = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(64, 255, 255, 255))
                cornerRadius = dpF(1.5f)
            }
            clipToOutline = true
            addView(progressFill, LayoutParams(0, LayoutParams.MATCH_PARENT))
        }

        private val historyOverlay = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(217, 5, 5, 8))
            setPadding(dp(6f), dp(3f), dp(6f), dp(3f))
            visibility = View.GONE
            addView(
                percentText,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(2f) },
            )
            addView(
                progressTrack,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3f)),
            )
        }

        private val ringForeground = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = cornerRadiusPx
            setStroke(borderStrokePx, Color.TRANSPARENT)
        }

        init {
            root.layoutParams = RecyclerView.LayoutParams(dp(132f), dp(198f))
            root.setPadding(borderStrokePx, borderStrokePx, borderStrokePx, borderStrokePx)
            root.background = ringForeground

            innerBox.addView(
                fallbackTitle,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
            )
            innerBox.addView(imageView)
            innerBox.addView(
                historyOverlay,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
            )
            root.addView(innerBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun bind(
            item: VegaBrowseItem,
            isHistoryRow: Boolean,
            selected: Boolean,
            onClick: () -> Unit,
        ) {
            val isCompact = item.cardType == "compact" || isHistoryRow
            val targetW = if (isCompact) dp(126f) else dp(132f)
            val targetH = if (isCompact) dp(189f) else dp(198f)
            if (root.layoutParams.width != targetW || root.layoutParams.height != targetH) {
                root.layoutParams = RecyclerView.LayoutParams(targetW, targetH)
            }

            fallbackTitle.text = item.title
            if (item.poster.isNotBlank()) {
                fallbackTitle.visibility = View.GONE
                imageView.visibility = View.VISIBLE
                if (boundUrl != item.poster) {
                    boundUrl = item.poster
                    val loader = getSharedImageLoader(root.context)
                    val req = ImageRequest.Builder(root.context)
                        .data(item.poster)
                        .size(targetW, targetH)
                        .target(imageView)
                        .build()
                    loader.enqueue(req)
                }
            } else {
                boundUrl = null
                imageView.dispose()
                imageView.setImageDrawable(null)
                imageView.visibility = View.GONE
                fallbackTitle.visibility = View.VISIBLE
            }

            if (isHistoryRow && item.progressPercent > 0) {
                val pct = item.progressPercent.coerceIn(1, 100)
                percentText.text = "$pct%"
                historyOverlay.visibility = View.VISIBLE
                progressTrack.post {
                    val fillW = ((progressTrack.width * pct) / 100f).toInt().coerceAtLeast(dp(2f))
                    progressFill.layoutParams = LayoutParams(fillW, LayoutParams.MATCH_PARENT)
                }
            } else {
                historyOverlay.visibility = View.GONE
            }

            root.setOnClickListener { onClick() }
            setSelectedState(selected)
        }

        fun setSelectedState(selected: Boolean) {
            ringForeground.setStroke(borderStrokePx, if (selected) Color.WHITE else Color.TRANSPARENT)
            root.scaleX = if (selected) 1.05f else 1.0f
            root.scaleY = if (selected) 1.05f else 1.0f
            root.elevation = if (selected) dpF(12f) else 0f
            root.invalidate()
        }

        fun recycle() {
            boundUrl = null
            imageView.dispose()
            imageView.setImageDrawable(null)
        }
    }

    private inner class LiveCardHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val root = itemView as FrameLayout
        private var boundUrl: String? = null
        private val borderStrokePx = dp(2f)
        private val outerRadiusPx = dpF(18f)
        private val innerRadiusPx = dpF(16f)

        private val glassBg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.argb(61, 255, 255, 255),
                Color.argb(10, 255, 255, 255),
                Color.argb(26, 255, 255, 255),
            ),
        ).apply {
            cornerRadius = innerRadiusPx
            setStroke(dp(1f), Color.argb(56, 255, 255, 255))
        }

        private val innerBox = FrameLayout(ctx).apply {
            background = glassBg
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, innerRadiusPx)
                }
            }
        }

        private val logoView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        private val fallbackTitle = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        private val labelText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#F3F4F6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setBackgroundColor(Color.argb(97, 8, 8, 14))
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
        }

        private val badgeText = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.05f
        }

        private val badgePill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            background = GradientDrawable().apply {
                setColor(Color.argb(90, 0, 0, 0))
                cornerRadius = dpF(8f)
                setStroke(dp(1f), Color.argb(46, 255, 255, 255))
            }
            visibility = View.GONE
            val dot = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#FF4D4F"))
                }
            }
            addView(
                dot,
                LinearLayout.LayoutParams(dp(5f), dp(5f)).apply { marginEnd = dp(4f) },
            )
            addView(badgeText)
        }

        private val ringBg = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = outerRadiusPx
            setStroke(borderStrokePx, Color.TRANSPARENT)
        }

        init {
            root.layoutParams = RecyclerView.LayoutParams(dp(210f), dp(120f))
            root.setPadding(borderStrokePx, borderStrokePx, borderStrokePx, borderStrokePx)
            root.background = ringBg

            val logoArea = FrameLayout(ctx).apply {
                setPadding(dp(18f), dp(12f), dp(18f), dp(34f))
                addView(logoView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                addView(fallbackTitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            innerBox.addView(logoArea, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            innerBox.addView(
                labelText,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
            )
            innerBox.addView(
                badgePill,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(8f)
                    topMargin = dp(7f)
                },
            )
            root.addView(innerBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun bind(item: VegaBrowseItem, selected: Boolean, onClick: () -> Unit) {
            labelText.text = item.title
            fallbackTitle.text = item.title

            if (item.badge.isNotBlank()) {
                badgeText.text = item.badge
                badgePill.visibility = View.VISIBLE
            } else {
                badgePill.visibility = View.GONE
            }

            if (item.poster.isNotBlank()) {
                fallbackTitle.visibility = View.GONE
                logoView.visibility = View.VISIBLE
                if (boundUrl != item.poster) {
                    boundUrl = item.poster
                    val loader = getSharedImageLoader(root.context)
                    val req = ImageRequest.Builder(root.context)
                        .data(item.poster)
                        .size(dp(210f), dp(120f))
                        .target(logoView)
                        .build()
                    loader.enqueue(req)
                }
            } else {
                boundUrl = null
                logoView.dispose()
                logoView.setImageDrawable(null)
                logoView.visibility = View.GONE
                fallbackTitle.visibility = View.VISIBLE
            }

            root.setOnClickListener { onClick() }
            setSelectedState(selected)
        }

        fun setSelectedState(selected: Boolean) {
            ringBg.setStroke(borderStrokePx, if (selected) Color.WHITE else Color.TRANSPARENT)
            glassBg.setStroke(
                dp(1f),
                if (selected) Color.argb(140, 255, 255, 255) else Color.argb(56, 255, 255, 255),
            )
            root.scaleX = if (selected) 1.05f else 1.0f
            root.scaleY = if (selected) 1.05f else 1.0f
            root.elevation = if (selected) dpF(12f) else 0f
            root.invalidate()
        }

        fun recycle() {
            boundUrl = null
            logoView.dispose()
            logoView.setImageDrawable(null)
        }
    }

    companion object {
        private const val VIEW_TYPE_SKELETON = 0
        private const val VIEW_TYPE_POSTER = 1
        private const val VIEW_TYPE_LIVE = 2
        private const val SKELETON_COUNT = 8
        private const val LOAD_MORE_LOOKAHEAD = 10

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

        private fun parseRows(array: ReadableArray?): List<VegaBrowseRow> {
            if (array == null) return emptyList()
            val out = ArrayList<VegaBrowseRow>(array.size())
            for (i in 0 until array.size()) {
                val map = array.getMap(i) ?: continue
                val key = map.getString("key").orEmpty()
                if (key.isEmpty()) continue
                val title = map.getString("title").orEmpty()
                val sourceLabel = if (map.hasKey("sourceLabel")) map.getString("sourceLabel") else null
                val loading = map.hasKey("loading") && map.getBoolean("loading")
                val isHistory = map.hasKey("isHistory") && map.getBoolean("isHistory")

                val itemsArray = if (map.hasKey("items")) map.getArray("items") else null
                val items = if (itemsArray == null) {
                    emptyList()
                } else {
                    ArrayList<VegaBrowseItem>(itemsArray.size()).apply {
                        for (j in 0 until itemsArray.size()) {
                            val itemMap = itemsArray.getMap(j) ?: continue
                            add(
                                VegaBrowseItem(
                                    id = itemMap.getString("id") ?: j.toString(),
                                    title = itemMap.getString("title").orEmpty(),
                                    poster = itemMap.getString("poster").orEmpty(),
                                    cardType = itemMap.getString("cardType") ?: if (isHistory) "compact" else "poster",
                                    progressPercent = if (itemMap.hasKey("progressPercent")) {
                                        itemMap.getInt("progressPercent")
                                    } else {
                                        0
                                    },
                                    badge = itemMap.getString("badge").orEmpty(),
                                ),
                            )
                        }
                    }
                }

                out.add(
                    VegaBrowseRow(
                        key = key,
                        title = title,
                        sourceLabel = sourceLabel,
                        loading = loading,
                        isHistory = isHistory,
                        items = items,
                    ),
                )
            }
            return out
        }
    }
}
