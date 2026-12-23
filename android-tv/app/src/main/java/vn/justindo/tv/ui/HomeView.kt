package vn.justindo.tv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vn.justindo.tv.core.GpuProfile
import vn.justindo.tv.core.HomeData
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaCard
import vn.justindo.tv.core.runCatchingCancellable
import vn.justindo.tv.player.TorrentEngine
import vn.justindo.tv.player.TvChannelSync
import vn.justindo.tv.player.WatchNext

class HomeView(
    context: Context,
    private val scope: CoroutineScope
) : FrameLayout(context) {

    var onFocusTopBar: (() -> Unit)? = null
    var onTopBarTranslucentChanged: ((Boolean) -> Unit)? = null

    private sealed class Section {
        data class Spotlight(val items: List<MetaCard>) : Section()
        data class ContinueRow(val title: String, val items: List<MetaCard>) : Section()
        data class Top10Row(val title: String, val items: List<MetaCard>) : Section()
        data class PosterRow(val title: String, val items: List<MetaCard>) : Section()
    }

    private val sharedPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(0, 24)
        setMaxRecycledViews(1, 12)
        setMaxRecycledViews(2, 18)
        setMaxRecycledViews(3, 24)
    }
    private val sectionAdapter = SectionAdapter()
    private var torrentWarmupScheduled = false

    private val layoutMgr = LinearLayoutManager(context, RecyclerView.VERTICAL, false)

    private val recycler = object : RecyclerView(context) {
        override fun requestChildFocus(child: View, focused: View) {
            super.requestChildFocus(child, focused)
            val pos = getChildAdapterPosition(child)
            if (pos == 0) {
                layoutMgr.scrollToPositionWithOffset(0, 0)
            }
        }
    }.apply {
        layoutManager = layoutMgr
        itemAnimator = null
        setHasFixedSize(false)
        clipToPadding = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        setPadding(0, 0, 0, context.dp(36))
    }

    private val loadingBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val errorBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val errorMsg = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(UiColors.TEXT_SECONDARY)
        gravity = Gravity.CENTER
    }

    private var sections: List<Section> = emptyList()
    private val lastCardPosBySection = mutableMapOf<Int, Int>()
    private val prefetcher = DetailPrefetcher(scope)
    private var appliedSignature = ""
    private var loadedOnce = false
    private var isFetching = false
    private var fetchJob: Job? = null
    private var animationsActive = true
    private var lastTranslucent = true

    val isReady: Boolean get() = loadedOnce

    init {
        setBackgroundColor(UiColors.BG_CANVAS)

        val pb = ProgressBar(context)
        val loadTxt = TextView(context).apply {
            text = I18n.loadingHome
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiColors.TEXT_SECONDARY)
        }
        loadingBox.addView(pb)
        loadingBox.addView(loadTxt, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12)
        })

        val retryBtn = UiStyles.createActionButton(context, I18n.retry, primary = true) { load(force = true) }
        errorBox.addView(errorMsg)
        errorBox.addView(retryBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(14)
        })

        addView(recycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        recycler.adapter = sectionAdapter
        addView(loadingBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(errorBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val firstPos = layoutMgr.findFirstVisibleItemPosition()
                val firstView = layoutMgr.findViewByPosition(0)
                val isTopSpot = sections.firstOrNull() is Section.Spotlight &&
                    firstPos == 0 &&
                    (firstView == null || firstView.top > -context.dp(120))
                if (isTopSpot != lastTranslucent) {
                    lastTranslucent = isTopSpot
                    onTopBarTranslucentChanged?.invoke(isTopSpot)
                }
            }
        })
    }

    private fun scheduleTorrentWarmup() {
        if (torrentWarmupScheduled) return
        torrentWarmupScheduled = true
        scope.launch {
            delay(3_000L)
            TorrentEngine.warmup(context.applicationContext)
        }
    }

    fun applyBootstrapAndLoad(cached: Pair<HomeData, Boolean>?) {
        if (cached != null) {
            loadingBox.visibility = View.GONE
            applyHomeData(cached.first, preserveScroll = false)
            scheduleTorrentWarmup()
            if (!cached.second) return
        }
        load(force = cached != null, quiet = cached != null)
    }

    fun refreshFromCacheOrStale() {
        if (!loadedOnce || isFetching) return
        scope.launch {
            val cached = runCatchingCancellable { JustinCore.loadHomeCached() }.getOrNull()
            if (cached != null) {
                applyHomeData(cached.first, preserveScroll = true)
                if (!cached.second) return@launch
            }
            if (!isFetching) {
                load(force = true, quiet = true)
            }
        }
    }

    fun load(force: Boolean = false, quiet: Boolean = false) {
        if (!force && (isFetching || loadedOnce)) return
        if (force && isFetching) {
            fetchJob?.cancel()
            isFetching = false
        }
        isFetching = true
        if (force && !quiet) {
            appliedSignature = ""
            prefetcher.clearSession()
        }
        val tryCacheFirst = !loadedOnce && !force
        if (!loadedOnce) {
            loadingBox.visibility = View.VISIBLE
            errorBox.visibility = View.GONE
        }
        fetchJob = scope.launch {
            val myJob = coroutineContext[Job]
            try {
                if (tryCacheFirst) {
                    val cached = runCatchingCancellable { JustinCore.loadHomeCached() }.getOrNull()
                    if (cached != null && fetchJob == myJob) {
                        loadingBox.visibility = View.GONE
                        applyHomeData(cached.first, preserveScroll = false)
                        scheduleTorrentWarmup()
                        if (!cached.second) return@launch
                    }
                }
                val res = runCatchingCancellable { JustinCore.loadHome() }
                if (fetchJob != myJob) return@launch
                res.onSuccess { data ->
                    applyHomeData(data, preserveScroll = loadedOnce && (!force || quiet))
                    scheduleTorrentWarmup()
                    TvChannelSync.syncTop10(context, data.top10Movies.ifEmpty { data.spotlight })
                }.onFailure { err ->
                    if (!loadedOnce) {
                        errorMsg.text = err.message ?: I18n.homeLoadError
                        errorBox.visibility = View.VISIBLE
                    }
                }
            } finally {
                if (fetchJob == myJob) {
                    isFetching = false
                    loadingBox.visibility = View.GONE
                }
            }
        }
    }

    fun setAnimationsActive(active: Boolean) {
        animationsActive = active
        val spot = recycler.findViewHolderForAdapterPosition(0) as? SpotlightHolder ?: return
        if (active) spot.startAutoRotate() else spot.stopAutoRotate()
    }

    override fun onDetachedFromWindow() {
        setAnimationsActive(false)
        prefetcher.cancel()
        super.onDetachedFromWindow()
    }

    fun refreshQuietly() {
        if (!loadedOnce || isFetching) return
        load(force = true, quiet = true)
    }

    fun focusSpotlight(): Boolean {
        if (sections.isEmpty()) return false
        layoutMgr.scrollToPositionWithOffset(0, 0)
        onTopBarTranslucentChanged?.invoke(sections.firstOrNull() is Section.Spotlight)
        fun tryFocus(retriesLeft: Int) {
            val vh = recycler.findViewHolderForAdapterPosition(0)
            when (vh) {
                is SpotlightHolder -> vh.focusPlay()
                is RowHolder -> vh.focusFirstCard()
                else -> if (retriesLeft > 0) recycler.postDelayed({ tryFocus(retriesLeft - 1) }, 50L)
            }
        }
        recycler.post { tryFocus(3) }
        return true
    }

    private fun focusRowAt(targetPos: Int) {
        if (targetPos < 0 || targetPos >= sections.size) return
        if (targetPos == 0 && sections[0] is Section.Spotlight) {
            focusSpotlight()
            return
        }
        val offsetPx = context.dp(68)
        layoutMgr.scrollToPositionWithOffset(targetPos, offsetPx)
        onTopBarTranslucentChanged?.invoke(false)
        fun tryFocus(retriesLeft: Int) {
            val vh = recycler.findViewHolderForAdapterPosition(targetPos)
            when (vh) {
                is SpotlightHolder -> vh.focusPlay()
                is RowHolder -> vh.focusPreferredCard(lastCardPosBySection[targetPos])
                else -> if (retriesLeft > 0) recycler.postDelayed({ tryFocus(retriesLeft - 1) }, 50L)
            }
        }
        recycler.post { tryFocus(3) }
    }

    private fun computeSignature(data: HomeData): String = buildString {
        append(I18n.current.code).append('|')
        data.spotlight.forEach { append(it.id).append(':').append(it.name).append(':').append(it.description?.take(24)).append(';') }
        append('|')
        data.continueWatching.forEach { append(it.id).append(':').append(it.videoId).append(':').append(it.timeOffsetMs).append(';') }
        append('|')
        data.top10Movies.forEach { append(it.id).append(':').append(it.name).append(';') }
        append('|')
        data.top10Series.forEach { append(it.id).append(':').append(it.name).append(';') }
        append('|')
        data.myList.forEach { append(it.id).append(';') }
        append('|').append(data.rows.size)
        data.rows.forEach { append(':').append(it.title).append('=').append(it.items.size) }
    }

    private fun applyHomeData(data: HomeData, preserveScroll: Boolean = false) {
        val sig = computeSignature(data)
        if (loadedOnce && sig == appliedSignature) return
        appliedSignature = sig

        val hadFocusInHome = hasFocus()
        val curSectionPos = if (preserveScroll) {
            layoutMgr.findFirstVisibleItemPosition().takeIf { it > 0 } ?: 0
        } else 0
        val list = buildList {
            if (data.spotlight.isNotEmpty()) add(Section.Spotlight(data.spotlight))
            if (data.continueWatching.isNotEmpty()) add(Section.ContinueRow(I18n.continueWatching, data.continueWatching))
            if (data.top10Movies.isNotEmpty()) add(Section.Top10Row(I18n.top10Movies, data.top10Movies))
            if (data.top10Series.isNotEmpty()) add(Section.Top10Row(I18n.top10Series, data.top10Series))
            if (data.myList.isNotEmpty()) add(Section.PosterRow(I18n.myList, data.myList))
            for (r in data.rows) {
                if (r.items.isNotEmpty()) add(Section.PosterRow(r.title, r.items))
            }
        }
        if (sections.size != list.size) {
            lastCardPosBySection.clear()
        }
        sections = list
        val firstLoad = !loadedOnce
        loadedOnce = true
        errorBox.visibility = View.GONE
        sectionAdapter.notifyDataSetChanged()
        val curFocus = (context as? android.app.Activity)?.currentFocus
        if (preserveScroll && curSectionPos > 0 && curSectionPos < sections.size) {
            focusRowAt(curSectionPos)
        } else if (hadFocusInHome || (firstLoad && (curFocus == null || hasFocus()))) {
            focusSpotlight()
        }
    }

    private fun openDetail(card: MetaCard, quickPlay: Boolean = false) {
        val intent = Intent(context, DetailActivity::class.java)
            .putExtra("type", card.type)
            .putExtra("id", card.id)
            .putExtra("videoId", card.videoId.orEmpty())
            .putExtra("resumeMs", card.timeOffsetMs ?: 0L)
            .putExtra("autoQuickPlay", quickPlay)
        context.startActivity(intent)
    }

    private inner class SectionAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = sections.size

        override fun getItemViewType(position: Int): Int = when (sections[position]) {
            is Section.Spotlight -> 0
            is Section.ContinueRow -> 1
            is Section.Top10Row -> 2
            is Section.PosterRow -> 3
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                0 -> SpotlightHolder(parent.context)
                else -> RowHolder(parent.context, viewType)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val sec = sections[position]) {
                is Section.Spotlight -> (holder as SpotlightHolder).bind(sec.items)
                is Section.ContinueRow -> (holder as RowHolder).bind(sec.title, sec.items, kind = 1, sectionPos = position)
                is Section.Top10Row -> (holder as RowHolder).bind(sec.title, sec.items, kind = 2, sectionPos = position)
                is Section.PosterRow -> (holder as RowHolder).bind(sec.title, sec.items, kind = 3, sectionPos = position)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is SpotlightHolder) holder.stopAutoRotate()
            super.onViewRecycled(holder)
        }
    }

    private inner class SpotlightHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val root = itemView as FrameLayout
        private val bgImage = TopBiasImageView(ctx, verticalBias = 0.14f)
        private val kicker = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.08f
        }
        private val titleView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.06f)
        }
        private val metaLine = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(UiColors.IMDB_GOLD)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val descView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.25f)
        }
        private val slideHint = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(UiColors.TEXT_SECONDARY)
        }
        private val playBtn = UiStyles.createActionButton(ctx, I18n.quickPlay, primary = true) {
            currentItem()?.let { openDetail(it, quickPlay = true) }
        }
        private val detailBtn = UiStyles.createActionButton(ctx, I18n.details, primary = false) {
            currentItem()?.let { openDetail(it, quickPlay = false) }
        }

        private var items: List<MetaCard> = emptyList()
        private var index = 0
        private val rotateHandler = Handler(Looper.getMainLooper())
        private val rotateTask = object : Runnable {
            override fun run() {
                if (animationsActive && !GpuProfile.lowGpu && items.size > 1 && root.isAttachedToWindow && visibility == View.VISIBLE) {
                    index = (index + 1) % items.size
                    paintSlide()
                    rotateHandler.postDelayed(this, 9000L)
                }
            }
        }

        init {
            val h = (ctx.resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast(ctx.dp(380))
            root.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, h)

            val scrimTop = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.argb(195, 11, 11, 13), Color.argb(80, 11, 11, 13), Color.TRANSPARENT)
                )
            }
            val scrimLeft = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.argb(242, 11, 11, 13), Color.argb(175, 11, 11, 13), Color.TRANSPARENT)
                )
            }
            val scrimBottom = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(UiColors.BG_CANVAS, Color.argb(165, 11, 11, 13), Color.TRANSPARENT)
                )
            }

            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM
                val padH = ctx.dp(48)
                setPadding(padH, ctx.dp(78), padH, ctx.dp(26))
            }

            val btnRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            btnRow.addView(playBtn)
            btnRow.addView(detailBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dp(12)
            })
            btnRow.addView(slideHint, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dp(16)
            })

            val dpadHandler = View.OnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (v === playBtn) {
                            if (items.size > 1) {
                                index = (index - 1 + items.size) % items.size
                                paintSlide()
                            }
                            return@OnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (v === detailBtn) {
                            if (items.size > 1) {
                                index = (index + 1) % items.size
                                paintSlide()
                            }
                            return@OnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            layoutMgr.scrollToPositionWithOffset(0, 0)
                            onFocusTopBar?.invoke()
                            return@OnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (sections.size > 1) {
                            focusRowAt(1)
                            return@OnKeyListener true
                        }
                    }
                }
                false
            }
            playBtn.setOnKeyListener(dpadHandler)
            detailBtn.setOnKeyListener(dpadHandler)

            infoCol.addView(kicker)
            infoCol.addView(titleView, LinearLayout.LayoutParams(ctx.dp(620), LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(6)
            })
            infoCol.addView(metaLine, LinearLayout.LayoutParams(ctx.dp(620), LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(6)
            })
            infoCol.addView(descView, LinearLayout.LayoutParams(ctx.dp(560), LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(8)
                bottomMargin = ctx.dp(16)
            })
            infoCol.addView(btnRow)

            root.addView(bgImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            root.addView(scrimLeft, LayoutParams((ctx.resources.displayMetrics.widthPixels * 0.68f).toInt(), LayoutParams.MATCH_PARENT))
            root.addView(scrimBottom, LayoutParams(LayoutParams.MATCH_PARENT, (h * 0.54f).toInt(), Gravity.BOTTOM))
            root.addView(scrimTop, LayoutParams(LayoutParams.MATCH_PARENT, ctx.dp(116), Gravity.TOP))
            root.addView(infoCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun focusPlay() {
            layoutMgr.scrollToPositionWithOffset(0, 0)
            playBtn.requestFocus()
        }

        private fun currentItem(): MetaCard? = items.getOrNull(index)

        fun bind(list: List<MetaCard>) {
            items = list
            if (index >= items.size) index = 0
            paintSlide()
            startAutoRotate()
        }

        fun startAutoRotate() {
            stopAutoRotate()
            if (animationsActive && !GpuProfile.lowGpu && items.size > 1) {
                rotateHandler.postDelayed(rotateTask, 9000L)
            }
        }

        fun stopAutoRotate() {
            rotateHandler.removeCallbacks(rotateTask)
        }

        private fun paintSlide() {
            val item = currentItem() ?: return
            kicker.text = I18n.spotlightKicker(index + 1)
            titleView.text = item.name
            val parts = buildList {
                item.imdbRating?.let { add("★ $it IMDb") }
                item.releaseInfo?.let { add(it) }
                add(if (item.type == "series") I18n.seriesType else I18n.movieType)
                if (item.genres.isNotEmpty()) add(item.genres.take(3).joinToString(" · "))
            }
            metaLine.text = parts.joinToString("   •   ")
            descView.text = item.description.orEmpty()
            descView.visibility = if (item.description.isNullOrBlank()) View.GONE else View.VISIBLE
            slideHint.text = if (items.size > 1) "◀ ${index + 1}/${items.size} ▶" else ""

            val art = item.background ?: item.poster
            if (!art.isNullOrBlank()) {
                val (w, h) = if (GpuProfile.lowGpu) 854 to 480 else 1280 to 720
                bgImage.load(art) { size(w, h) }
            } else {
                bgImage.setImageDrawable(null)
            }
        }
    }

    private inner class RowHolder(ctx: Context, viewType: Int) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val root = itemView as LinearLayout
        private val titleView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            setPadding(ctx.dp(48), ctx.dp(16), ctx.dp(48), ctx.dp(8))
        }
        private val rowRv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx, RecyclerView.HORIZONTAL, false)
            itemAnimator = null
            clipToPadding = false
            setPadding(ctx.dp(48), ctx.dp(4), ctx.dp(48), ctx.dp(8))
            if (viewType == 2 || viewType == 3) setRecycledViewPool(sharedPool)
        }

        init {
            root.orientation = LinearLayout.VERTICAL
            root.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            root.addView(titleView)
            root.addView(rowRv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        fun bind(title: String, items: List<MetaCard>, kind: Int, sectionPos: Int) {
            titleView.text = title
            rowRv.adapter = CardRowAdapter(items, kind, sectionPos)
        }

        fun focusFirstCard() = focusPreferredCard(null)

        fun focusPreferredCard(preferredPos: Int?) {
            val lm = rowRv.layoutManager as? LinearLayoutManager
            val count = rowRv.adapter?.itemCount ?: 0
            val target = preferredPos?.takeIf { it in 0 until count }
                ?: lm?.findFirstCompletelyVisibleItemPosition()?.takeIf { it >= 0 }
                ?: lm?.findFirstVisibleItemPosition()?.takeIf { it >= 0 }
                ?: 0
            rowRv.post {
                val vh = rowRv.findViewHolderForAdapterPosition(target) as? CardHolder
                if (vh != null) {
                    vh.focusCard()
                } else {
                    rowRv.scrollToPosition(target)
                    rowRv.post {
                        (rowRv.findViewHolderForAdapterPosition(target) as? CardHolder)?.focusCard() ?: rowRv.requestFocus()
                    }
                }
            }
        }
    }

    private inner class CardRowAdapter(
        private val items: List<MetaCard>,
        private val kind: Int,
        private val sectionPos: Int
    ) : RecyclerView.Adapter<CardHolder>() {

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder =
            CardHolder(parent.context, kind)

        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            holder.bind(items[position], position, sectionPos)
        }
    }

    private inner class CardHolder(ctx: Context, private val kind: Int) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val container = itemView as LinearLayout
        private val rankView = TextView(ctx).apply {
            typeface = UiStyles.bebasFont(ctx)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 68f)
            setTextColor(UiColors.TEXT_PRIMARY)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            includeFontPadding = false
        }
        private val frame = FrameLayout(ctx)
        private val img = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        private val badge = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            setBackgroundColor(Color.argb(190, 11, 11, 13))
            setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
            visibility = View.GONE
        }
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

        private var boundCard: MetaCard? = null
        private var boundPos: Int = 0
        private var boundSectionPos: Int = 0
        private var boundRowCount: Int = 0

        init {
            container.orientation = LinearLayout.HORIZONTAL
            container.gravity = Gravity.BOTTOM
            val lp = RecyclerView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(12)
            }
            container.layoutParams = lp

            val cardW = if (kind == 1) ctx.dp(236) else ctx.dp(138)
            val cardH = if (kind == 1) ctx.dp(133) else ctx.dp(207)

            val pad = ctx.dp(3)
            frame.setPadding(pad, pad, pad, pad)
            frame.addView(img, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            frame.addView(badge, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                topMargin = ctx.dp(6)
                marginStart = ctx.dp(6)
            })
            frame.addView(progBar, FrameLayout.LayoutParams(0, ctx.dp(4), Gravity.BOTTOM or Gravity.START))

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            col.addView(frame, LinearLayout.LayoutParams(cardW, cardH))
            col.addView(nameView, LinearLayout.LayoutParams(cardW, LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(6)
            })

            if (kind == 2) {
                container.addView(rankView, LinearLayout.LayoutParams(ctx.dp(46), cardH).apply {
                    marginEnd = ctx.dp(6)
                    bottomMargin = ctx.dp(20)
                })
            }
            container.addView(col)

            UiStyles.attachCardFocus(frame) { hasFocus ->
                nameView.setTextColor(if (hasFocus) UiColors.TEXT_PRIMARY else UiColors.TEXT_SECONDARY)
                if (hasFocus) {
                    lastCardPosBySection[boundSectionPos] = boundPos
                    boundCard?.let { prefetcher.schedule(it) }
                }
            }
            frame.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (boundPos == 0) {
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (boundPos >= boundRowCount - 1) {
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (boundSectionPos <= 0) {
                                onFocusTopBar?.invoke()
                            } else {
                                focusRowAt(boundSectionPos - 1)
                            }
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (boundSectionPos + 1 < sections.size) {
                                focusRowAt(boundSectionPos + 1)
                                return@setOnKeyListener true
                            }
                        }
                        KeyEvent.KEYCODE_MENU -> {
                            boundCard?.let { showCardMenu(it, sections.getOrNull(boundSectionPos) is Section.ContinueRow) }
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            frame.setOnLongClickListener {
                boundCard?.let { showCardMenu(it, sections.getOrNull(boundSectionPos) is Section.ContinueRow) }
                true
            }
            frame.setOnClickListener {
                boundCard?.let { openDetail(it) }
            }
        }

        private fun showCardMenu(card: MetaCard, isContinue: Boolean) {
            val labels = buildList {
                add(I18n.actionMenuPlay)
                add(I18n.actionMenuDetail)
                if (isContinue) add(I18n.actionMenuDismissCw)
                add(I18n.actionMenuMarkWatched)
            }
            UiStyles.showActionMenuDialog(context, card.name, labels) { which ->
                when (labels[which]) {
                    I18n.actionMenuPlay -> openDetail(card, quickPlay = true)
                    I18n.actionMenuDetail -> openDetail(card, quickPlay = false)
                    I18n.actionMenuDismissCw -> scope.launch {
                        runCatching { JustinCore.dismissContinueWatching(card.id) }
                        WatchNext.remove(context, card.id)
                        load(force = true, quiet = true)
                    }
                    I18n.actionMenuMarkWatched -> scope.launch {
                        runCatching { JustinCore.markWatched(card.id, card.type, card.name) }
                        WatchNext.remove(context, card.id)
                        load(force = true, quiet = true)
                    }
                }
            }
        }

        fun focusCard() {
            frame.requestFocus()
        }

        fun bind(card: MetaCard, pos: Int, sectionPos: Int) {
            boundCard = card
            boundPos = pos
            boundSectionPos = sectionPos
            boundRowCount = (sections.getOrNull(sectionPos) as? Section.ContinueRow)?.items?.size
                ?: (sections.getOrNull(sectionPos) as? Section.Top10Row)?.items?.size
                ?: (sections.getOrNull(sectionPos) as? Section.PosterRow)?.items?.size
                ?: 0
            nameView.text = card.name
            if (kind == 2) {
                rankView.text = (card.rank ?: (pos + 1)).toString()
            }
            val url = if (kind == 1) (card.background ?: card.poster) else (card.poster ?: card.background)
            if (!url.isNullOrBlank()) {
                val (w, h) = when {
                    kind == 1 && GpuProfile.lowGpu -> 320 to 180
                    kind == 1 -> 460 to 260
                    GpuProfile.lowGpu -> 220 to 330
                    else -> 300 to 450
                }
                img.load(url) { size(w, h) }
            } else {
                img.dispose()
                img.setImageDrawable(null)
            }
            if (!card.episodeLabel.isNullOrBlank()) {
                badge.text = card.episodeLabel
                badge.visibility = View.VISIBLE
            } else {
                badge.visibility = View.GONE
            }
            val ratio = card.progressRatio
            if (kind == 1 && ratio != null && ratio > 0.01) {
                val totalW = context.dp(230)
                progBar.layoutParams = (progBar.layoutParams as FrameLayout.LayoutParams).apply {
                    width = (totalW * ratio.coerceIn(0.02, 1.0)).toInt()
                }
                progBar.visibility = View.VISIBLE
            } else {
                progBar.visibility = View.GONE
            }
        }
    }
}
