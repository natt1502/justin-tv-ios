package vn.justindo.tv.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import vn.justindo.tv.core.EpisodeInfo
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaCard
import vn.justindo.tv.core.MetaDetail
import vn.justindo.tv.core.StreamItem
import vn.justindo.tv.core.runCatchingCancellable
import vn.justindo.tv.player.PlaybackBus
import vn.justindo.tv.player.PlayerLauncher
import vn.justindo.tv.player.TvChannelSync
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DetailActivity : AppCompatActivity() {

    private var metaType = "movie"
    private var metaId = ""
    private var selectedVideoId = ""
    private var resumeMs = 0L
    private var autoQuickPlay = false
    private var shouldRefreshOnResume = false
    private var isLaunchingPlayer = false

    private var detail: MetaDetail? = null
    private var selectedSeason = 1
    private var selectedProvider: String? = null
    private var streams: List<StreamItem> = emptyList()
    private var filteredStreams: List<StreamItem> = emptyList()
    private var quickPick: StreamItem? = null

    private lateinit var bgImage: ImageView
    private lateinit var posterImage: ImageView
    private lateinit var titleView: TextView
    private lateinit var metaLine: TextView
    private lateinit var genreLine: TextView
    private lateinit var castLine: TextView
    private lateinit var descView: TextView
    private lateinit var playBtn: TextView
    private lateinit var listBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var trailerBtn: TextView
    private lateinit var backBtn: TextView
    private lateinit var leftScroll: ScrollView
    private lateinit var similarHeader: TextView
    private lateinit var similarList: RecyclerView
    private var inLibrary = false

    private lateinit var seasonScroll: HorizontalScrollView
    private lateinit var seasonRow: LinearLayout
    private lateinit var epHeader: TextView
    private lateinit var epList: RecyclerView
    private lateinit var streamHeader: TextView
    private lateinit var providerScroll: HorizontalScrollView
    private lateinit var providerRow: LinearLayout
    private lateinit var streamSpinner: ProgressBar
    private lateinit var streamEmpty: TextView
    private lateinit var streamList: RecyclerView
    private lateinit var mainSpinner: ProgressBar
    private var streamJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        metaType = intent.getStringExtra("type")?.ifBlank { null } ?: "movie"
        metaId = intent.getStringExtra("id").orEmpty()
        selectedVideoId = intent.getStringExtra("videoId").orEmpty()
        resumeMs = intent.getLongExtra("resumeMs", 0L)
        autoQuickPlay = intent.getBooleanExtra("autoQuickPlay", false)

        if (metaId.isBlank()) {
            val target = TvChannelSync.parseDeepLink(intent.data)
            if (target != null) {
                metaType = target.type
                metaId = target.id
                if (target.videoId.isNotBlank()) selectedVideoId = target.videoId
            }
        }

        if (metaId.isBlank()) {
            Toast.makeText(this, I18n.missingMovieInfo, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        buildLayout()
        loadDetail()
    }

    override fun onResume() {
        super.onResume()
        if (shouldRefreshOnResume) {
            shouldRefreshOnResume = false
            loadDetail(refreshOnly = true)
        }
    }

    private fun buildLayout() {
        val root = FrameLayout(this).apply { setBackgroundColor(UiColors.BG_CANVAS) }

        bgImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.28f
        }
        val overlay = View(this).apply { setBackgroundColor(Color.argb(175, 11, 11, 13)) }

        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(48), dp(28), dp(48), dp(24))
        }

        leftScroll = ScrollView(this)
        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        posterImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = UiStyles.pillDrawable(this@DetailActivity, UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, 1, 8)
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        titleView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        metaLine = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(UiColors.IMDB_GOLD)
            typeface = Typeface.DEFAULT_BOLD
        }
        genreLine = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
        }

        titleCol.addView(titleView)
        titleCol.addView(metaLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        titleCol.addView(genreLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })

        topHeader.addView(posterImage, LinearLayout.LayoutParams(dp(120), dp(180)))
        topHeader.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        castLine = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(UiColors.TEXT_SECONDARY)
        }
        descView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiColors.TEXT_SECONDARY)
            setLineSpacing(0f, 1.3f)
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }

        val actionRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val actionRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        playBtn = UiStyles.createActionButton(this, I18n.quickPlay, primary = true) { triggerQuickPlay() }
        listBtn = UiStyles.createActionButton(this, I18n.addToList, primary = false) { toggleMyList() }
        reloadBtn = UiStyles.createActionButton(this, I18n.reloadStreams, primary = false) { loadStreamsForSelected(forceRefresh = true) }
        trailerBtn = UiStyles.createActionButton(this, I18n.trailerButton, primary = false) { openTrailer() }.apply {
            visibility = View.GONE
        }
        backBtn = UiStyles.createActionButton(this, I18n.back, primary = false) { finish() }

        val rightBridge = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                when {
                    seasonScroll.visibility == View.VISIBLE && seasonRow.childCount > 0 -> seasonRow.getChildAt(0).requestFocus()
                    epList.visibility == View.VISIBLE && (epList.adapter?.itemCount ?: 0) > 0 -> epList.requestFocus()
                    providerScroll.visibility == View.VISIBLE && providerRow.childCount > 0 -> providerRow.getChildAt(0).requestFocus()
                    (streamList.adapter?.itemCount ?: 0) > 0 -> streamList.requestFocus()
                }
                return@OnKeyListener true
            }
            false
        }
        listBtn.setOnKeyListener(rightBridge)
        trailerBtn.setOnKeyListener(rightBridge)
        backBtn.setOnKeyListener(rightBridge)

        actionRow1.addView(playBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actionRow1.addView(listBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })
        actionRow2.addView(reloadBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actionRow2.addView(backBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })

        leftCol.addView(topHeader)
        leftCol.addView(actionRow1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
            bottomMargin = dp(8)
        })
        leftCol.addView(actionRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        leftCol.addView(trailerBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })
        leftCol.addView(castLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        leftCol.addView(descView)
        similarHeader = TextView(this).apply {
            text = I18n.similarHeading
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            visibility = View.GONE
        }
        similarList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity, RecyclerView.HORIZONTAL, false)
            itemAnimator = null
            isNestedScrollingEnabled = false
            visibility = View.GONE
        }
        leftCol.addView(similarHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
            bottomMargin = dp(8)
        })
        leftCol.addView(similarList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)))
        leftScroll.addView(leftCol)

        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), 0, 0, 0)
        }
        seasonRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        seasonScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(seasonRow)
        }
        epHeader = TextView(this).apply {
            text = I18n.episodesHeader
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            visibility = View.GONE
        }
        epList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity, RecyclerView.HORIZONTAL, false)
            itemAnimator = null
            visibility = View.GONE
        }
        streamHeader = TextView(this).apply {
            text = I18n.streamsHeader
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
        }
        providerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        providerScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(providerRow)
        }
        streamSpinner = ProgressBar(this).apply { visibility = View.GONE }
        streamEmpty = TextView(this).apply {
            text = I18n.streamsEmpty
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(UiColors.TEXT_SECONDARY)
            visibility = View.GONE
        }
        streamList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity, RecyclerView.VERTICAL, false)
            itemAnimator = null
        }

        rightCol.addView(seasonScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        rightCol.addView(epHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        rightCol.addView(epList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88)).apply {
            bottomMargin = dp(12)
        })
        rightCol.addView(streamHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        rightCol.addView(providerScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        val streamBox = FrameLayout(this)
        streamBox.addView(streamList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        streamBox.addView(streamSpinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        streamBox.addView(streamEmpty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        rightCol.addView(streamBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        columns.addView(leftScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.42f))
        columns.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.58f))

        mainSpinner = ProgressBar(this)
        root.addView(bgImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(columns, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(mainSpinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)
    }

    private fun loadDetail(refreshOnly: Boolean = false) {
        if (!refreshOnly) mainSpinner.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = runCatchingCancellable { JustinCore.loadDetail(metaType, metaId) }
            if (isFinishing || isDestroyed) return@launch
            mainSpinner.visibility = View.GONE
            res.onSuccess { d ->
                detail = d
                bindDetail(d, refreshOnly)
            }.onFailure { err ->
                Toast.makeText(this@DetailActivity, err.message ?: I18n.detailLoadError, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindDetail(d: MetaDetail, refreshOnly: Boolean) {
        titleView.text = d.name
        val endClock = d.runtimeMinutes?.takeIf { it > 0 }?.let { mins ->
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            I18n.endsAt(fmt.format(Date(System.currentTimeMillis() + mins * 60_000L)))
        }
        val lineParts = buildList {
            d.imdbRating?.let { add("★ $it IMDb") }
            d.releaseInfo?.let { add(it) }
            d.runtime?.let { add(it) }
            endClock?.let { add(it) }
        }
        metaLine.text = lineParts.joinToString("  •  ")
        genreLine.text = d.genres.joinToString(" · ")
        castLine.text = if (d.cast.isNotEmpty()) "${I18n.castPrefix}${d.cast.joinToString(", ")}" else ""
        castLine.visibility = if (d.cast.isEmpty()) View.GONE else View.VISIBLE
        descView.text = d.description

        val (pw, ph) = if (vn.justindo.tv.core.GpuProfile.lowGpu) 220 to 330 else 320 to 480
        val (bw, bh) = if (vn.justindo.tv.core.GpuProfile.lowGpu) 854 to 480 else 1280 to 720
        d.poster?.let { posterImage.load(it) { size(pw, ph) } }
        (d.background ?: d.poster)?.let { bgImage.load(it) { size(bw, bh) } }

        inLibrary = d.inLibrary
        listBtn.text = if (inLibrary) I18n.savedInList else I18n.addToList
        trailerBtn.visibility = if (d.trailerYtId.isNullOrBlank()) View.GONE else View.VISIBLE

        if (refreshOnly) {
            if (d.resume == null) {
                resumeMs = 0L
            } else if (d.resume.videoId == selectedVideoId) {
                val finished90 = d.resume.duration > 0 && d.resume.timeOffset * 10 >= d.resume.duration * 9
                if (finished90 && d.episodes.isNotEmpty()) {
                    val idx = d.episodes.indexOfFirst { it.id == selectedVideoId }
                    if (idx >= 0 && idx + 1 < d.episodes.size) {
                        selectedVideoId = d.episodes[idx + 1].id
                        resumeMs = 0L
                        loadStreamsForSelected()
                    } else {
                        resumeMs = 0L
                    }
                } else {
                    resumeMs = if (finished90) 0L else d.resume.timeOffset
                }
            } else if (d.episodes.isNotEmpty() && d.resume.videoId.isNotBlank()) {
                selectedVideoId = d.resume.videoId
                resumeMs = if (d.resume.duration > 0 && d.resume.timeOffset * 10 >= d.resume.duration * 9) {
                    val idx = d.episodes.indexOfFirst { it.id == selectedVideoId }
                    if (idx >= 0 && idx + 1 < d.episodes.size) {
                        selectedVideoId = d.episodes[idx + 1].id
                        0L
                    } else 0L
                } else d.resume.timeOffset
                loadStreamsForSelected()
            }
        } else {
            if (selectedVideoId.isBlank() && d.resume != null) {
                selectedVideoId = d.resume.videoId
                if (d.resume.duration > 0 && d.resume.timeOffset * 10 >= d.resume.duration * 9 && d.episodes.isNotEmpty()) {
                    val idx = d.episodes.indexOfFirst { it.id == selectedVideoId }
                    if (idx >= 0 && idx + 1 < d.episodes.size) {
                        selectedVideoId = d.episodes[idx + 1].id
                        resumeMs = 0L
                    }
                } else {
                    resumeMs = d.resume.timeOffset
                }
            } else if (d.resume != null && d.resume.videoId == selectedVideoId) {
                val finished90 = d.resume.duration > 0 && d.resume.timeOffset * 10 >= d.resume.duration * 9
                if (finished90 && d.episodes.isNotEmpty()) {
                    val idx = d.episodes.indexOfFirst { it.id == selectedVideoId }
                    if (idx >= 0 && idx + 1 < d.episodes.size) {
                        selectedVideoId = d.episodes[idx + 1].id
                        resumeMs = 0L
                    }
                } else if (resumeMs == 0L) {
                    resumeMs = d.resume.timeOffset
                }
            }
        }

        if (d.episodes.isNotEmpty()) {
            if (selectedVideoId.isBlank()) {
                selectedVideoId = d.episodes.first().id
            }
            val currentEp = d.episodes.find { it.id == selectedVideoId } ?: d.episodes.first()
            selectedVideoId = currentEp.id
            selectedSeason = currentEp.season
            val curFocus = currentFocus
            val hadEpFocus = curFocus != null && isDescendantOf(curFocus, epList)
            val hadSeasonFocus = curFocus != null && isDescendantOf(curFocus, seasonRow)
            renderSeasonsAndEpisodes(d.episodes, restoreSeasonFocus = hadSeasonFocus, restoreEpFocus = hadEpFocus)
        } else {
            selectedVideoId = d.id
            seasonScroll.visibility = View.GONE
            epHeader.visibility = View.GONE
            epList.visibility = View.GONE
        }

        if (!refreshOnly) {
            playBtn.requestFocus()
            loadStreamsForSelected()
            loadSimilar(d)
        }
    }

    private fun openTrailer() {
        val ytId = detail?.trailerYtId?.takeIf { it.isNotBlank() } ?: return
        val uri = Uri.parse("https://www.youtube.com/watch?v=$ytId")
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(this, I18n.trailerUnavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadSimilar(d: MetaDetail) {
        lifecycleScope.launch {
            val items = runCatching { JustinCore.loadSimilar(d.type, d.genres, d.id) }.getOrDefault(emptyList())
            if (items.isEmpty()) {
                similarHeader.visibility = View.GONE
                similarList.visibility = View.GONE
                return@launch
            }
            similarHeader.visibility = View.VISIBLE
            similarList.visibility = View.VISIBLE
            similarList.adapter = SimilarAdapter(items)
        }
    }

    private inner class SimilarAdapter(private val list: List<MetaCard>) : RecyclerView.Adapter<SimilarHolder>() {
        override fun getItemCount(): Int = list.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SimilarHolder = SimilarHolder()
        override fun onBindViewHolder(holder: SimilarHolder, position: Int) = holder.bind(list[position], position, list.size)
    }

    private inner class SimilarHolder : RecyclerView.ViewHolder(LinearLayout(this@DetailActivity)) {
        private val col = itemView as LinearLayout
        private val frame = FrameLayout(this@DetailActivity)
        private val img = ImageView(this@DetailActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val nameView = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private var bound: MetaCard? = null
        private var boundPos = 0
        private var boundTotal = 0

        init {
            col.orientation = LinearLayout.VERTICAL
            col.layoutParams = RecyclerView.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
            frame.setPadding(dp(2), dp(2), dp(2), dp(2))
            frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            col.addView(frame, LinearLayout.LayoutParams(dp(96), dp(136)))
            col.addView(nameView, LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            })
            UiStyles.attachCardFocus(frame, radiusDp = 6) { has ->
                nameView.setTextColor(if (has) UiColors.TEXT_PRIMARY else UiColors.TEXT_SECONDARY)
            }
            frame.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (boundPos == 0) return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (boundPos >= boundTotal - 1) {
                            when {
                                providerScroll.visibility == View.VISIBLE && providerRow.childCount > 0 -> providerRow.getChildAt(0).requestFocus()
                                (streamList.adapter?.itemCount ?: 0) > 0 -> streamList.requestFocus()
                            }
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            leftScroll.smoothScrollTo(0, 0)
                            if (trailerBtn.visibility == View.VISIBLE) trailerBtn.requestFocus() else reloadBtn.requestFocus()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            frame.setOnClickListener {
                bound?.let { c ->
                    startActivity(
                        Intent(this@DetailActivity, DetailActivity::class.java)
                            .putExtra("type", c.type)
                            .putExtra("id", c.id)
                    )
                }
            }
        }

        fun bind(c: MetaCard, pos: Int, total: Int) {
            bound = c
            boundPos = pos
            boundTotal = total
            nameView.text = c.name
            val art = c.poster ?: c.background
            if (!art.isNullOrBlank()) img.load(art) else {
                img.dispose()
                img.setImageDrawable(null)
            }
        }
    }

    private fun renderSeasonsAndEpisodes(
        episodes: List<EpisodeInfo>,
        restoreSeasonFocus: Boolean = false,
        restoreEpFocus: Boolean = false
    ) {
        val seasons = episodes.map { it.season }.distinct().sorted()
        seasonScroll.visibility = if (seasons.size > 1) View.VISIBLE else View.GONE
        seasonRow.removeAllViews()
        var selectedSeasonChip: View? = null
        for (s in seasons) {
            val isSel = s == selectedSeason
            val chip = UiStyles.createChipButton(this, I18n.seasonLabel(s), isSel) {
                if (selectedSeason != s) {
                    selectedSeason = s
                    val firstEp = episodes.firstOrNull { it.season == s }
                    if (firstEp != null) {
                        selectedVideoId = firstEp.id
                        resumeMs = 0L
                    }
                    renderSeasonsAndEpisodes(episodes, restoreSeasonFocus = true)
                    loadStreamsForSelected()
                }
            }
            if (isSel) selectedSeasonChip = chip
            seasonRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        if (restoreSeasonFocus) selectedSeasonChip?.post { selectedSeasonChip.requestFocus() }

        val seasonEps = episodes.filter { it.season == selectedSeason }.sortedBy { it.episode }
        epHeader.visibility = View.VISIBLE
        epHeader.text = I18n.seasonEpisodesHeader(selectedSeason, seasonEps.size)
        epList.visibility = View.VISIBLE
        epList.adapter = EpisodeAdapter(seasonEps)
        val activeIdx = seasonEps.indexOfFirst { it.id == selectedVideoId }
        if (activeIdx > 0) epList.scrollToPosition(activeIdx)
        if (restoreEpFocus) {
            val targetIdx = activeIdx.coerceAtLeast(0)
            epList.post { epList.findViewHolderForAdapterPosition(targetIdx)?.itemView?.requestFocus() }
        }
    }

    private fun renderProviderChips(restoreFocus: Boolean = false) {
        val providers = streams.map { it.provider }.distinct()
        if (providers.size <= 1) {
            providerScroll.visibility = View.GONE
            selectedProvider = null
            filteredStreams = streams
            streamList.adapter = StreamAdapter(filteredStreams)
            return
        }
        providerScroll.visibility = View.VISIBLE
        providerRow.removeAllViews()
        var selectedView: View? = null

        val allSel = selectedProvider == null
        val allChip = UiStyles.createChipButton(this, "${I18n.allProviders} (${streams.size})", allSel) {
            selectedProvider = null
            renderProviderChips(restoreFocus = true)
        }
        if (allSel) selectedView = allChip
        providerRow.addView(allChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        for (prov in providers) {
            val cnt = streams.count { it.provider == prov }
            val isSel = selectedProvider == prov
            val chip = UiStyles.createChipButton(this, "$prov ($cnt)", isSel) {
                selectedProvider = prov
                renderProviderChips(restoreFocus = true)
            }
            if (isSel) selectedView = chip
            providerRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        filteredStreams = if (selectedProvider == null) streams else streams.filter { it.provider == selectedProvider }
        streamList.adapter = StreamAdapter(filteredStreams)
        if (restoreFocus) selectedView?.post { selectedView.requestFocus() }
    }

    private fun isDescendantOf(v: View, parent: ViewGroup): Boolean {
        var cur: Any? = v
        while (cur is View) {
            if (cur === parent) return true
            cur = cur.parent
        }
        return false
    }

    private fun loadStreamsForSelected(forceRefresh: Boolean = false) {
        val d = detail ?: return
        val vid = selectedVideoId.ifBlank { d.id }
        streamJob?.cancel()
        streamSpinner.visibility = View.VISIBLE
        streamEmpty.visibility = View.GONE
        streams = emptyList()
        filteredStreams = emptyList()
        selectedProvider = null
        providerScroll.visibility = View.GONE
        quickPick = null
        streamList.adapter = StreamAdapter(emptyList())

        streamJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            val res = runCatchingCancellable {
                JustinCore.loadStreams(
                    type = d.type,
                    id = d.id,
                    videoId = vid,
                    title = d.name,
                    tmdbId = d.tmdbId,
                    imdbId = d.imdbId,
                    forceRefresh = forceRefresh
                )
            }
            if (isFinishing || isDestroyed || streamJob != myJob) return@launch
            streamSpinner.visibility = View.GONE
            res.onSuccess { sr ->
                quickPick = sr.quickPick
                streams = sr.streams
                val topHashes = (listOfNotNull(sr.quickPick?.takeIf { it.isTorrent }?.infoHash) +
                    sr.streams.filter { it.isTorrent }.mapNotNull { it.infoHash })
                    .distinct()
                    .take(2)
                if (topHashes.isNotEmpty()) {
                    vn.justindo.tv.player.TorrentEngine.prefetchMetadata(this@DetailActivity, topHashes)
                }
                renderProviderChips()
                streamEmpty.text = I18n.streamsEmpty
                streamEmpty.visibility = if (streams.isEmpty()) View.VISIBLE else View.GONE
                if (autoQuickPlay) {
                    autoQuickPlay = false
                    triggerQuickPlay()
                }
            }.onFailure { err ->
                streamEmpty.text = err.message ?: I18n.streamsEmpty
                streamEmpty.visibility = View.VISIBLE
            }
        }
    }

    private fun toggleMyList() {
        val d = detail ?: return
        listBtn.isEnabled = false
        lifecycleScope.launch {
            val res = runCatchingCancellable {
                JustinCore.toggleLibrary(
                    itemId = d.id,
                    type = d.type,
                    name = d.name,
                    poster = d.poster.orEmpty(),
                    year = d.releaseInfo.orEmpty()
                )
            }
            if (isFinishing || isDestroyed) return@launch
            listBtn.isEnabled = true
            res.onSuccess { saved ->
                inLibrary = saved
                listBtn.text = if (saved) I18n.savedInList else I18n.addToList
                Toast.makeText(
                    this@DetailActivity,
                    if (saved) I18n.addedToListToast else I18n.removedFromListToast,
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                Toast.makeText(this@DetailActivity, err.message ?: I18n.detailLoadError, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun triggerQuickPlay() {
        val pick = quickPick ?: streams.firstOrNull()
        if (pick == null) {
            Toast.makeText(this, I18n.loadingStreamsToast, Toast.LENGTH_SHORT).show()
            return
        }
        launchStream(pick)
    }

    private fun launchStream(stream: StreamItem) {
        if (isLaunchingPlayer || isFinishing || isDestroyed) return
        val d = detail ?: return
        isLaunchingPlayer = true
        val vid = selectedVideoId.ifBlank { d.id }
        val ep = d.episodes.find { it.id == vid }
        val subText = if (ep != null) I18n.seasonEpFull(ep.season, ep.episode, ep.title) else ""
        val startAt = if (d.resume?.videoId == vid) resumeMs else 0L
        playBtn.isEnabled = false
        playBtn.text = I18n.opening
        mainSpinner.visibility = View.VISIBLE
        shouldRefreshOnResume = true

        lifecycleScope.launch {
            val res = PlayerLauncher.launch(
                context = this@DetailActivity,
                detail = d,
                stream = stream,
                videoId = vid,
                subtitleText = subText,
                resumeMs = startAt,
                episodes = d.episodes
            )
            isLaunchingPlayer = false
            if (isFinishing || isDestroyed) return@launch
            mainSpinner.visibility = View.GONE
            playBtn.isEnabled = true
            playBtn.text = I18n.quickPlay
            res.onFailure { err ->
                Toast.makeText(this@DetailActivity, err.message ?: I18n.playerOpenError, Toast.LENGTH_LONG).show()
            }
        }
    }

    private inner class EpisodeAdapter(private val list: List<EpisodeInfo>) : RecyclerView.Adapter<EpHolder>() {
        override fun getItemCount(): Int = list.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpHolder = EpHolder()
        override fun onBindViewHolder(holder: EpHolder, position: Int) = holder.bind(list[position], position)
    }

    private inner class EpHolder : RecyclerView.ViewHolder(LinearLayout(this@DetailActivity)) {
        private val box = itemView as LinearLayout
        private val title = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val sub = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 1
        }
        private var bound: EpisodeInfo? = null
        private var boundPos: Int = 0

        init {
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(dp(12), dp(8), dp(12), dp(8))
            box.minimumHeight = dp(76)
            box.layoutParams = RecyclerView.LayoutParams(dp(170), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
            box.addView(title)
            box.addView(sub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            })
            UiStyles.attachCardFocus(box, radiusDp = 8)
            box.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (boundPos == 0) {
                            playBtn.requestFocus()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (seasonScroll.visibility == View.VISIBLE && seasonRow.childCount > 0) {
                                seasonRow.getChildAt(0).requestFocus()
                            } else {
                                playBtn.requestFocus()
                            }
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (providerScroll.visibility == View.VISIBLE && providerRow.childCount > 0) {
                                providerRow.getChildAt(0).requestFocus()
                            } else {
                                streamList.getChildAt(0)?.requestFocus()
                            }
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            box.setOnClickListener {
                bound?.let { ep ->
                    if (selectedVideoId != ep.id) {
                        selectedVideoId = ep.id
                        resumeMs = 0L
                        renderSeasonsAndEpisodes(detail?.episodes.orEmpty(), restoreEpFocus = true)
                        loadStreamsForSelected()
                    }
                }
            }
        }

        fun bind(ep: EpisodeInfo, position: Int) {
            bound = ep
            boundPos = position
            val active = ep.id == selectedVideoId
            val prefix = if (active) "▶ " else if (ep.watched) "✓ " else ""
            val cleanLabel = PlaybackBus.formatEpisodeLabel(
                PlaybackBus.EpisodeItem(ep.id, ep.season, ep.episode, ep.title)
            )
            title.text = "$prefix$cleanLabel"
            sub.text = if (ep.watched) I18n.watched else if (ep.progressRatio > 0.02) I18n.watchingPct((ep.progressRatio * 100).toInt()) else ep.released.orEmpty()
        }
    }

    private inner class StreamAdapter(private val list: List<StreamItem>) : RecyclerView.Adapter<StreamHolder>() {
        override fun getItemCount(): Int = list.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StreamHolder = StreamHolder()
        override fun onBindViewHolder(holder: StreamHolder, position: Int) = holder.bind(list[position], position)
    }

    private inner class StreamHolder : RecyclerView.ViewHolder(LinearLayout(this@DetailActivity)) {
        private val box = itemView as LinearLayout
        private val leftCol = LinearLayout(this@DetailActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val rightCol = LinearLayout(this@DetailActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val providerView = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val qualityView = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val badgeView = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            background = UiStyles.pillDrawable(this@DetailActivity, UiColors.ACCENT_RED, Color.TRANSPARENT, 0, 4)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            visibility = View.GONE
        }
        private val titleView = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiColors.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val metaView = TextView(this@DetailActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(UiColors.TEXT_SECONDARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val subReadyBadge = TextView(this@DetailActivity).apply {
            text = I18n.streamSubReadyTag
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#6EE7B7"))
            visibility = View.GONE
        }
        private var bound: StreamItem? = null
        private var boundPos: Int = 0

        init {
            box.orientation = LinearLayout.HORIZONTAL
            box.gravity = Gravity.CENTER_VERTICAL
            box.setPadding(dp(14), dp(10), dp(14), dp(10))
            box.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }

            leftCol.addView(providerView)
            leftCol.addView(qualityView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })

            val topBadges = LinearLayout(this@DetailActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topBadges.addView(badgeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            topBadges.addView(subReadyBadge)

            rightCol.addView(topBadges)
            rightCol.addView(titleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
            rightCol.addView(metaView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })

            box.addView(leftCol, LinearLayout.LayoutParams(dp(118), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(12)
            })
            box.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            UiStyles.attachCardFocus(box, radiusDp = 8)
            box.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            playBtn.requestFocus()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> if (boundPos == 0) {
                            when {
                                providerScroll.visibility == View.VISIBLE -> providerRow.getChildAt(0)?.requestFocus()
                                epList.visibility == View.VISIBLE -> epList.requestFocus()
                                seasonScroll.visibility == View.VISIBLE -> seasonRow.getChildAt(0)?.requestFocus()
                                else -> playBtn.requestFocus()
                            }
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
            box.setOnClickListener {
                bound?.let { launchStream(it) }
            }
        }

        fun bind(st: StreamItem, pos: Int) {
            bound = st
            boundPos = pos
            providerView.text = st.provider
            qualityView.text = st.hdrTags?.takeIf { it.isNotBlank() } ?: st.quality
            if (!st.badge.isNullOrBlank()) {
                badgeView.text = "★ ${st.badge}"
                badgeView.visibility = View.VISIBLE
            } else {
                badgeView.visibility = View.GONE
            }
            subReadyBadge.visibility = if (st.hasEmbeddedSubHint) View.VISIBLE else View.GONE
            titleView.text = st.title
            metaView.text = st.detailLine?.takeIf { it.isNotBlank() } ?: st.subtitle
        }
    }
}
