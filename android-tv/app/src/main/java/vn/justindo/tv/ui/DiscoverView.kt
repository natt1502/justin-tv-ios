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
import android.widget.HorizontalScrollView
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
import vn.justindo.tv.core.DiscoverCatalog
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaCard
import vn.justindo.tv.core.runCatchingCancellable

class DiscoverView(
    context: Context,
    private val scope: CoroutineScope
) : FrameLayout(context) {

    var onFocusTopBar: (() -> Unit)? = null

    private val prefetcher = DetailPrefetcher(scope)

    override fun onDetachedFromWindow() {
        prefetcher.cancel()
        super.onDetachedFromWindow()
    }

    private val catRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(context.dp(48), context.dp(6), context.dp(48), context.dp(6))
    }
    private val genreRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(context.dp(48), context.dp(4), context.dp(48), context.dp(10))
    }
    private val grid = RecyclerView(context).apply {
        layoutManager = GridLayoutManager(context, 6)
        itemAnimator = null
        clipToPadding = false
        setPadding(context.dp(48), context.dp(8), context.dp(48), context.dp(32))
    }
    private val spinner = ProgressBar(context).apply { visibility = View.GONE }
    private val emptyText = TextView(context).apply {
        text = I18n.discoverEmpty
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(UiColors.TEXT_SECONDARY)
        visibility = View.GONE
    }

    private var catalogs: List<DiscoverCatalog> = emptyList()
    private val items = mutableListOf<MetaCard>()
    private var selectedCatIdx = 0
    private var selectedGenre: String? = null
    private var loading = false
    private var canLoadMore = true
    private var initialized = false
    private var fetchJob: Job? = null
    private val adapter = GridAdapter()

    init {
        setBackgroundColor(UiColors.BG_CANVAS)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, context.dp(62), 0, 0)
        }
        val catScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(catRow)
        }
        val genreScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(genreRow)
        }
        grid.adapter = adapter
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || loading || !canLoadMore) return
                val lm = rv.layoutManager as GridLayoutManager
                if (lm.findLastVisibleItemPosition() >= items.size - 12) {
                    fetch(reset = false)
                }
            }
        })

        root.addView(catScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        root.addView(genreScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val gridWrap = FrameLayout(context)
        gridWrap.addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        gridWrap.addView(spinner, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        gridWrap.addView(emptyText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(gridWrap, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun ensureLoaded() {
        if (!initialized) {
            initialized = true
            fetch(reset = true)
        }
    }

    fun reset() {
        fetchJob?.cancel()
        fetchJob = null
        loading = false
        initialized = false
        catalogs = emptyList()
        selectedCatIdx = 0
        selectedGenre = null
        canLoadMore = true
        items.clear()
        adapter.notifyDataSetChanged()
        catRow.removeAllViews()
        genreRow.removeAllViews()
        spinner.visibility = View.GONE
        emptyText.visibility = View.GONE
        prefetcher.clearSession()
    }

    fun resetAndReload() {
        val wasInit = initialized
        reset()
        if (wasInit || visibility == View.VISIBLE) {
            initialized = true
            fetch(reset = true)
        }
    }

    fun focusFirstControl(): Boolean {
        val target = (0 until catRow.childCount).map { catRow.getChildAt(it) }
            .firstOrNull { it.tag as? Boolean == true }
            ?: catRow.getChildAt(0)
        if (target != null) {
            target.post { target.requestFocus() }
            return true
        }
        return false
    }

    private fun focusGenreChip(): Boolean {
        val target = (0 until genreRow.childCount).map { genreRow.getChildAt(it) }
            .firstOrNull { it.tag as? Boolean == true }
            ?: genreRow.getChildAt(0)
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
            (vh as? GridHolder)?.focusCard() ?: vh.itemView.requestFocus()
            return true
        }
        return false
    }

    private fun fetch(reset: Boolean) {
        if (!reset && loading) return
        if (reset) fetchJob?.cancel()
        loading = true
        if (reset) {
            items.clear()
            adapter.notifyDataSetChanged()
            canLoadMore = true
            spinner.visibility = View.VISIBLE
            emptyText.visibility = View.GONE
        }
        val skip = if (reset) 0 else items.size
        fetchJob = scope.launch {
            val myJob = coroutineContext[Job]
            try {
                val res = runCatchingCancellable { JustinCore.loadDiscover(selectedCatIdx, selectedGenre, skip) }
                if (fetchJob != myJob) return@launch
                res.onSuccess { d ->
                    if (catalogs.isEmpty() && d.catalogs.isNotEmpty()) {
                        catalogs = d.catalogs
                        renderCatalogChips()
                        renderGenreChips()
                    }
                    if (d.items.isEmpty()) {
                        canLoadMore = false
                        if (items.isEmpty()) emptyText.visibility = View.VISIBLE
                    } else {
                        val start = items.size
                        items.addAll(d.items)
                        adapter.notifyItemRangeInserted(start, d.items.size)
                    }
                }.onFailure {
                    if (items.isEmpty()) emptyText.visibility = View.VISIBLE
                }
            } finally {
                if (fetchJob == myJob) {
                    loading = false
                    spinner.visibility = View.GONE
                }
            }
        }
    }

    private fun renderCatalogChips(restoreFocus: Boolean = false) {
        catRow.removeAllViews()
        var selectedView: View? = null
        for (cat in catalogs) {
            val isSel = cat.index == selectedCatIdx
            val chip = UiStyles.createChipButton(context, cat.title, isSel) {
                if (selectedCatIdx != cat.index) {
                    selectedCatIdx = cat.index
                    selectedGenre = null
                    renderCatalogChips(restoreFocus = true)
                    renderGenreChips()
                    fetch(reset = true)
                }
            }
            chip.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            onFocusTopBar?.invoke()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (focusGenreChip() || focusFirstGridItem()) return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            if (isSel) selectedView = chip
            catRow.addView(chip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
        }
        if (restoreFocus) {
            selectedView?.post { selectedView.requestFocus() }
        }
    }

    private fun renderGenreChips(restoreFocus: Boolean = false) {
        genreRow.removeAllViews()
        val cat = catalogs.getOrNull(selectedCatIdx) ?: return
        val genres = cat.genres
        if (genres.isEmpty()) return
        val labels = cat.genreLabels
        val allLabel = I18n.all
        var selectedView: View? = null
        val genreKeyListener = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        focusFirstControl()
                        return@OnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (focusFirstGridItem()) return@OnKeyListener true
                    }
                }
            }
            false
        }
        val allChip = UiStyles.createChipButton(context, allLabel, selectedGenre == null) {
            selectedGenre = null
            renderGenreChips(restoreFocus = true)
            fetch(reset = true)
        }.apply { setOnKeyListener(genreKeyListener) }
        if (selectedGenre == null) selectedView = allChip
        genreRow.addView(allChip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = context.dp(8)
        })
        genres.forEachIndexed { idx, rawGenre ->
            val disp = labels.getOrElse(idx) { rawGenre }
            val active = selectedGenre == rawGenre
            val chip = UiStyles.createChipButton(context, disp, active) {
                selectedGenre = rawGenre
                renderGenreChips(restoreFocus = true)
                fetch(reset = true)
            }.apply { setOnKeyListener(genreKeyListener) }
            if (active) selectedView = chip
            genreRow.addView(chip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
        }
        if (restoreFocus) {
            selectedView?.post { selectedView.requestFocus() }
        }
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridHolder>() {
        override fun getItemCount(): Int = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GridHolder = GridHolder(parent.context)
        override fun onBindViewHolder(holder: GridHolder, position: Int) = holder.bind(items[position], position)
    }

    private inner class GridHolder(ctx: Context) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val col = itemView as LinearLayout
        private val frame = FrameLayout(ctx)
        private val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val nameView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private var card: MetaCard? = null
        private var boundPos: Int = 0

        init {
            col.orientation = LinearLayout.VERTICAL
            col.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(10)
                bottomMargin = ctx.dp(14)
            }
            val pad = ctx.dp(3)
            frame.setPadding(pad, pad, pad, pad)
            frame.addView(img, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            col.addView(frame, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ctx.dp(205)))
            col.addView(nameView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(5)
            })
            UiStyles.attachCardFocus(frame) { has ->
                nameView.setTextColor(if (has) UiColors.TEXT_PRIMARY else UiColors.TEXT_SECONDARY)
                if (has) card?.let { prefetcher.schedule(it) }
            }
            frame.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (boundPos % 6 == 0) return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_UP -> if (boundPos < 6) {
                            if (!focusGenreChip()) focusFirstControl()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            frame.setOnClickListener {
                card?.let {
                    context.startActivity(
                        Intent(context, DetailActivity::class.java)
                            .putExtra("type", it.type)
                            .putExtra("id", it.id)
                    )
                }
            }
        }

        fun focusCard() {
            frame.requestFocus()
        }

        fun bind(c: MetaCard, pos: Int) {
            card = c
            boundPos = pos
            nameView.text = c.name
            val art = c.poster ?: c.background
            if (!art.isNullOrBlank()) img.load(art) else {
                img.dispose()
                img.setImageDrawable(null)
            }
        }
    }
}
