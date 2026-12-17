package vn.justindo.tv.ui

import android.content.Context
import android.content.Intent
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaCard
import vn.justindo.tv.core.runCatchingCancellable
import vn.justindo.tv.player.WatchNext

class LibraryView(
    context: Context,
    private val scope: CoroutineScope
) : FrameLayout(context) {

    var onFocusTopBar: (() -> Unit)? = null

    private val filterRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(context.dp(48), context.dp(8), context.dp(48), context.dp(12))
    }
    private val grid = RecyclerView(context).apply {
        layoutManager = GridLayoutManager(context, 6)
        itemAnimator = null
        clipToPadding = false
        setPadding(context.dp(48), context.dp(8), context.dp(48), context.dp(32))
    }
    private val spinner = ProgressBar(context).apply { visibility = View.GONE }
    private val emptyText = TextView(context).apply {
        text = I18n.libraryEmpty
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(UiColors.TEXT_SECONDARY)
        visibility = View.GONE
    }

    private var currentFilter = ""
    private var items: List<MetaCard> = emptyList()
    private var loadJob: Job? = null
    private val adapter = LibAdapter()

    init {
        setBackgroundColor(UiColors.BG_CANVAS)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, context.dp(62), 0, 0)
        }
        renderFilters()
        grid.adapter = adapter
        val wrap = FrameLayout(context)
        wrap.addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        wrap.addView(spinner, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        wrap.addView(emptyText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        root.addView(filterRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        root.addView(wrap, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun load(filter: String = currentFilter, restoreChipFocus: Boolean = false, restoreGridPos: Int = -1) {
        loadJob?.cancel()
        currentFilter = filter
        renderFilters(restoreChipFocus)
        spinner.visibility = View.VISIBLE
        emptyText.text = I18n.libraryEmpty
        emptyText.visibility = View.GONE
        loadJob = scope.launch {
            val myJob = coroutineContext[Job]
            try {
                val res = runCatchingCancellable { JustinCore.loadLibrary(filter) }
                if (loadJob != myJob) return@launch
                spinner.visibility = View.GONE
                res.onSuccess { list ->
                    items = list
                    adapter.notifyDataSetChanged()
                    emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    if (restoreGridPos >= 0) {
                        if (list.isNotEmpty()) {
                            val targetIdx = restoreGridPos.coerceIn(0, list.lastIndex)
                            grid.post {
                                val vh = grid.findViewHolderForAdapterPosition(targetIdx)
                                if (vh is LibHolder) {
                                    vh.focusCard()
                                } else if (!focusFirstGridItem()) {
                                    focusFirstControl()
                                }
                            }
                        } else {
                            focusFirstControl()
                        }
                    }
                }.onFailure {
                    items = emptyList()
                    adapter.notifyDataSetChanged()
                    emptyText.text = I18n.librarySyncError
                    emptyText.visibility = View.VISIBLE
                }
            } finally {
                if (loadJob == myJob) spinner.visibility = View.GONE
            }
        }
    }

    fun focusFirstControl(): Boolean {
        val target = (0 until filterRow.childCount).map { filterRow.getChildAt(it) }
            .firstOrNull { it.tag as? Boolean == true }
            ?: filterRow.getChildAt(0)
        if (target != null) {
            target.post { target.requestFocus() }
            return true
        }
        return false
    }

    private fun focusFirstGridItem(): Boolean {
        val lm = grid.layoutManager as? GridLayoutManager
        val firstVis = lm?.findFirstVisibleItemPosition()?.takeIf { it >= 0 } ?: 0
        val vh = grid.findViewHolderForAdapterPosition(firstVis)
        if (vh != null) {
            (vh as? LibHolder)?.focusCard() ?: vh.itemView.requestFocus()
            return true
        }
        return false
    }

    private fun renderFilters(restoreFocus: Boolean = false) {
        filterRow.removeAllViews()
        var selectedView: View? = null
        val chipKeyListener = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        onFocusTopBar?.invoke()
                        return@OnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (focusFirstGridItem()) return@OnKeyListener true
                    }
                }
            }
            false
        }
        val tabs = listOf("" to I18n.all, "movie" to I18n.movieType, "series" to I18n.seriesType)
        for ((key, label) in tabs) {
            val isSel = currentFilter == key
            val chip = UiStyles.createChipButton(context, label, isSel) {
                load(key, restoreChipFocus = true)
            }.apply { setOnKeyListener(chipKeyListener) }
            if (isSel) selectedView = chip
            filterRow.addView(chip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(10)
            })
        }
        val syncChip = UiStyles.createChipButton(context, I18n.syncCloud, false) {
            load(currentFilter, restoreChipFocus = true)
        }.apply { setOnKeyListener(chipKeyListener) }
        filterRow.addView(syncChip)
        if (restoreFocus) {
            selectedView?.post { selectedView.requestFocus() }
        }
    }

    private inner class LibAdapter : RecyclerView.Adapter<LibHolder>() {
        override fun getItemCount(): Int = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LibHolder = LibHolder(parent.context)
        override fun onBindViewHolder(holder: LibHolder, position: Int) = holder.bind(items[position], position)
    }

    private inner class LibHolder(ctx: Context) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val col = itemView as LinearLayout
        private val frame = FrameLayout(ctx)
        private val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val progBar = View(ctx).apply {
            setBackgroundColor(UiColors.ACCENT_RED)
            visibility = View.GONE
        }
        private val nameView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private var card: MetaCard? = null
        private var boundPos: Int = 0
        private var progTask: Runnable? = null

        init {
            col.orientation = LinearLayout.VERTICAL
            col.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(10)
                bottomMargin = ctx.dp(14)
            }
            val pad = ctx.dp(3)
            frame.setPadding(pad, pad, pad, pad)
            frame.addView(img, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            frame.addView(progBar, FrameLayout.LayoutParams(0, ctx.dp(4), Gravity.BOTTOM or Gravity.START))
            col.addView(frame, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ctx.dp(205)))
            col.addView(nameView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(5)
            })
            UiStyles.attachCardFocus(frame) { has ->
                nameView.setTextColor(if (has) UiColors.TEXT_PRIMARY else UiColors.TEXT_SECONDARY)
            }
            frame.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (boundPos % 6 == 0) return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_UP -> if (boundPos < 6) {
                            focusFirstControl()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_MENU -> {
                            card?.let { showLibMenu(it) }
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            frame.setOnLongClickListener {
                card?.let { showLibMenu(it) }
                true
            }
            frame.setOnClickListener {
                card?.let { openCard(it, autoPlay = false) }
            }
        }

        private fun openCard(c: MetaCard, autoPlay: Boolean) {
            context.startActivity(
                Intent(context, DetailActivity::class.java)
                    .putExtra("type", c.type)
                    .putExtra("id", c.id)
                    .putExtra("videoId", c.videoId.orEmpty())
                    .putExtra("resumeMs", c.timeOffsetMs ?: 0L)
                    .putExtra("autoQuickPlay", autoPlay)
            )
        }

        private fun showLibMenu(c: MetaCard) {
            val labels = listOf(
                I18n.actionMenuPlay,
                I18n.actionMenuDetail,
                I18n.actionMenuToggleLibrary(true),
                I18n.actionMenuMarkWatched
            )
            UiStyles.showActionMenuDialog(context, c.name, labels) { which ->
                when (which) {
                    0 -> openCard(c, autoPlay = true)
                    1 -> openCard(c, autoPlay = false)
                    2 -> scope.launch {
                        val pos = boundPos
                        runCatching {
                            JustinCore.toggleLibrary(c.id, c.type, c.name, c.poster.orEmpty(), c.releaseInfo.orEmpty())
                        }
                        load(restoreGridPos = pos)
                    }
                    3 -> scope.launch {
                        val pos = boundPos
                        runCatching { JustinCore.markWatched(c.id, c.type, c.name) }
                        WatchNext.remove(context, c.id)
                        load(restoreGridPos = pos)
                    }
                }
            }
        }

        fun focusCard() {
            frame.requestFocus()
        }

        fun bind(c: MetaCard, pos: Int) {
            card = c
            boundPos = pos
            progTask?.let { progBar.removeCallbacks(it) }
            progTask = null
            nameView.text = c.name
            val art = c.poster ?: c.background
            if (!art.isNullOrBlank()) img.load(art) else {
                img.dispose()
                img.setImageDrawable(null)
            }
            val r = c.progressRatio
            if (r != null && r > 0.01) {
                val task = Runnable {
                    if (card !== c) return@Runnable
                    val w = (frame.width - frame.paddingLeft - frame.paddingRight).coerceAtLeast(context.dp(120))
                    progBar.layoutParams = (progBar.layoutParams as FrameLayout.LayoutParams).apply {
                        width = (w * r.coerceIn(0.02, 1.0)).toInt()
                    }
                    progBar.visibility = View.VISIBLE
                }
                progTask = task
                progBar.post(task)
            } else {
                progBar.visibility = View.GONE
            }
        }
    }
}
