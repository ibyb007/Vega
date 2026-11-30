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
import coil.transform.CircleCropTransformation
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.network.OkHttpClientProvider
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.UIManagerHelper
import com.facebook.react.uimanager.events.Event

data class VegaCreditEntry(
    val isDivider: Boolean = false,
    val name: String = "",
    val role: String = "",
    val photo: String = "",
)

/**
 * Native Kotlin horizontal RecyclerView for TVDetailsScreen's cast & directors
 * strip. Replaces the unclipped JS ScrollView + PersonAvatar components with
 * Coil CircleCrop image loading and UI-thread D-pad navigation.
 */
class VegaCreditsRowView(private val reactContext: ThemedReactContext) : FrameLayout(reactContext) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Int = (value * density).toInt()
    private fun dpF(value: Float): Float = value * density

    private val photoSizePx = dp(104f)
    private var entries: List<VegaCreditEntry> = emptyList()
    private var selectedIndex: Int = 0
    private var hasRowFocus: Boolean = false

    private val layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
    private val adapter = CreditsAdapter()
    private val recycler = RecyclerView(context).apply {
        this.layoutManager = this@VegaCreditsRowView.layoutManager
        this.adapter = this@VegaCreditsRowView.adapter
        clipChildren = false
        clipToPadding = false
        isFocusable = false
        isFocusableInTouchMode = false
        itemAnimator = null
        setPadding(dp(4f), dp(8f), dp(24f), dp(8f))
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
    }

    private fun scheduleLayoutPass() {
        removeCallbacks(measureAndLayoutRunnable)
        post(measureAndLayoutRunnable)
    }

    fun setCreditsProp(directors: ReadableArray?, cast: ReadableArray?) {
        val list = mutableListOf<VegaCreditEntry>()
        val dirList = parsePeople(directors)
        val castList = parsePeople(cast)
        list.addAll(dirList)
        if (dirList.isNotEmpty() && castList.isNotEmpty()) {
            list.add(VegaCreditEntry(isDivider = true))
        }
        list.addAll(castList)

        entries = list
        selectedIndex = firstSelectableIndex()
        adapter.notifyDataSetChanged()
        scheduleLayoutPass()
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        hasRowFocus = gainFocus
        refreshVisibleHighlights()
        dispatchEvent(
            "onVegaCreditsFocusChange",
            Arguments.createMap().apply { putBoolean("focused", gainFocus) },
        )
    }

    override fun focusSearch(direction: Int): View? {
        if (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT) {
            return this
        }
        return super.focusSearch(direction)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (entries.isEmpty()) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                moveSelection(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                moveSelection(-1)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun firstSelectableIndex(): Int {
        return entries.indexOfFirst { !it.isDivider }.coerceAtLeast(0)
    }

    private fun moveSelection(delta: Int) {
        var idx = selectedIndex + delta
        while (idx in entries.indices && entries[idx].isDivider) {
            idx += delta
        }
        if (idx !in entries.indices || idx == selectedIndex) return

        val prev = selectedIndex
        selectedIndex = idx
        (recycler.findViewHolderForAdapterPosition(prev) as? CreditHolder)?.setSelectedState(false)
        (recycler.findViewHolderForAdapterPosition(idx) as? CreditHolder)?.setSelectedState(hasRowFocus)
        scrollToIndex(idx)
    }

    private fun scrollToIndex(index: Int) {
        val child = layoutManager.findViewByPosition(index)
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
            scroller.targetPosition = index
            layoutManager.startSmoothScroll(scroller)
        }
    }

    private fun refreshVisibleHighlights() {
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i)) as? CreditHolder ?: continue
            val pos = holder.bindingAdapterPosition
            holder.setSelectedState(hasRowFocus && pos == selectedIndex)
        }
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

    private inner class CreditsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int): Int =
            if (entries[position].isDivider) TYPE_DIVIDER else TYPE_PERSON

        override fun getItemCount(): Int = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == TYPE_DIVIDER) {
                val divider = View(parent.context).apply {
                    setBackgroundColor(Color.argb(64, 255, 255, 255))
                    layoutParams = RecyclerView.LayoutParams(dp(1f), photoSizePx).apply {
                        leftMargin = dp(10f)
                        rightMargin = dp(10f)
                    }
                }
                DividerHolder(divider)
            } else {
                CreditHolder(parent.context)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is CreditHolder) {
                holder.bind(entries[position], hasRowFocus && position == selectedIndex)
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            if (holder is CreditHolder) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    holder.setSelectedState(hasRowFocus && pos == selectedIndex)
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is CreditHolder) holder.recycle()
        }
    }

    private class DividerHolder(view: View) : RecyclerView.ViewHolder(view)

    private inner class CreditHolder(ctx: Context) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val root = itemView as LinearLayout
        private var boundPhoto: String? = null
        private val borderPx = dp(2f)
        private val bg = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dpF(14f)
            setStroke(borderPx, Color.TRANSPARENT)
        }

        private val initialsView = TextView(ctx).apply {
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        private val photoView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(photoSizePx, photoSizePx)
        }

        private val avatarFrame = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1A1A22"))
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            addView(initialsView, FrameLayout.LayoutParams(photoSizePx, photoSizePx))
            addView(photoView)
        }

        private val nameView = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            background = GradientDrawable().apply {
                setColor(Color.argb(158, 0, 0, 0))
                cornerRadius = dpF(6f)
            }
        }

        private val roleView = TextView(ctx).apply {
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(5f), dp(1f), dp(5f), dp(1f))
            background = GradientDrawable().apply {
                setColor(Color.argb(128, 0, 0, 0))
                cornerRadius = dpF(5f)
            }
            visibility = View.GONE
        }

        init {
            root.orientation = LinearLayout.VERTICAL
            root.gravity = Gravity.CENTER_HORIZONTAL
            root.setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            root.background = bg
            root.layoutParams = RecyclerView.LayoutParams(dp(128f), RecyclerView.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4f)
            }

            root.addView(avatarFrame, LinearLayout.LayoutParams(photoSizePx, photoSizePx))
            root.addView(
                nameView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6f) },
            )
            root.addView(
                roleView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3f) },
            )
        }

        fun bind(entry: VegaCreditEntry, selected: Boolean) {
            val initials = entry.name
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .take(2)
                .mapNotNull { it.firstOrNull()?.uppercaseChar() }
                .joinToString("")
            initialsView.text = initials

            if (entry.photo.isNotBlank()) {
                photoView.visibility = View.VISIBLE
                if (boundPhoto != entry.photo) {
                    boundPhoto = entry.photo
                    val req = ImageRequest.Builder(root.context)
                        .data(entry.photo)
                        .size(photoSizePx, photoSizePx)
                        .transformations(CircleCropTransformation())
                        .target(photoView)
                        .build()
                    getSharedImageLoader(root.context).enqueue(req)
                }
            } else {
                boundPhoto = null
                photoView.dispose()
                photoView.setImageDrawable(null)
                photoView.visibility = View.GONE
            }

            nameView.text = entry.name
            if (entry.role.isNotBlank()) {
                roleView.text = entry.role
                roleView.visibility = View.VISIBLE
            } else {
                roleView.visibility = View.GONE
            }

            setSelectedState(selected)
        }

        fun setSelectedState(selected: Boolean) {
            bg.setStroke(borderPx, if (selected) Color.parseColor("#8A5CF6") else Color.TRANSPARENT)
            root.scaleX = if (selected) 1.06f else 1.0f
            root.scaleY = if (selected) 1.06f else 1.0f
            root.invalidate()
        }

        fun recycle() {
            boundPhoto = null
            photoView.dispose()
            photoView.setImageDrawable(null)
        }
    }

    companion object {
        private const val TYPE_PERSON = 0
        private const val TYPE_DIVIDER = 1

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

        private fun parsePeople(array: ReadableArray?): List<VegaCreditEntry> {
            if (array == null) return emptyList()
            val out = ArrayList<VegaCreditEntry>(array.size())
            for (i in 0 until array.size()) {
                val map = array.getMap(i) ?: continue
                val name = map.getString("name").orEmpty()
                if (name.isBlank()) continue
                out.add(
                    VegaCreditEntry(
                        isDivider = false,
                        name = name,
                        role = if (map.hasKey("role")) map.getString("role").orEmpty() else "",
                        photo = if (map.hasKey("photo")) map.getString("photo").orEmpty() else "",
                    ),
                )
            }
            return out
        }
    }
}
