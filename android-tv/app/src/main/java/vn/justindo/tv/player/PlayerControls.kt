package vn.justindo.tv.player

import vn.justindo.tv.R
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.SubtitleStylePrefs

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/** What the player needs from its controls: the remote's ([PlayerControls]) or a phone's ([PhoneControls]) */
interface Controls {
    val visible: Boolean
    val panelOpen: Boolean
    fun show()
    fun hide()
    /** Pressing anything keeps them up a while longer */
    fun poke()
    fun release()
    /** Closes an open menu (true if one was open) */
    fun closePanel(): Boolean
    /** The remote inside an open menu (true if it took the key) */
    fun panelKey(code: Int): Boolean
    fun party(on: Boolean, code: String, people: List<String>)
    fun fit(widthDp: Int, upright: Boolean)
}

/**
 * dx.bi's player controls: the same layout as on a computer (back at the top, then the times and
 * seek bar, playback on the left, the title in the middle, options on the right), worked by remote.
 */
@OptIn(UnstableApi::class)
class PlayerControls(
    private val activity: PlayerActivity,
    private val playerView: PlayerView,
    private val exo: ExoPlayer,
    private val sound: SoundMode,
    private val zoom: PictureZoom,
    private val subtitleDelay: (Long) -> Long,
    accent: Int,
    private val clock: View?,
    hasNext: Boolean,
    private val episodes: List<PlaybackBus.EpisodeItem>,
    private val currentVideoId: String,
    private val sourceLabel: String,
    private val seek: (Int) -> Unit,
    private val leaveParty: () -> Unit,
    private val pickEpisode: (String) -> Unit,
    private val onManualSubtitlePicked: (androidx.media3.common.Format?) -> Unit = {},
    private val aiTranslateSubLabel: (() -> String?) = { null },
    private val aiTranslateSubActive: (() -> Boolean) = { false },
    private val onAiTranslateSub: (() -> Unit)? = null,
    private val bilingualSubActive: (() -> Boolean) = { false },
    private val onToggleBilingualSub: (() -> Unit)? = null,
    private val aiDubVoice: (() -> String) = { LiveVoiceDubber.DEFAULT_VOICE },
    private val aiDubActive: (() -> Boolean) = { false },
    private val onToggleAiDub: (() -> Unit)? = null,
    private val onPickAiDubVoice: ((String) -> Unit)? = null,
    private val aiDubStyle: (() -> String) = { DubVoiceCatalog.DEFAULT_STYLE_ID },
    private val onPickAiDubStyle: ((String) -> Unit)? = null,
    private val subStyleProvider: (() -> SubtitleStylePrefs) = { SubtitleStylePrefs.DEFAULT },
    private val onUpdateSubStyle: ((SubtitleStylePrefs) -> Unit)? = null,
    private val onSubStylePreviewMode: ((Boolean) -> Unit)? = null,
    private val onOpenSources: (((List<vn.justindo.tv.core.StreamItem>, String?) -> Unit) -> Unit)? = null,
    private val onRefreshSources: (((List<vn.justindo.tv.core.StreamItem>, String?) -> Unit) -> Unit)? = null,
    private val onSwitchSource: ((vn.justindo.tv.core.StreamItem) -> Unit)? = null,
    private val currentSourceLabel: (() -> String) = { sourceLabel },
    private val onAutoSyncSub: (() -> Unit)? = null,
    private val leave: (Boolean) -> Unit,
) : Controls {
    private val root: View = activity.findViewById(R.id.controls)
    private val panel: View = activity.findViewById(R.id.panel)
    private val panelTitle: TextView = activity.findViewById(R.id.panel_title)
    private val panelRows: LinearLayout = activity.findViewById(R.id.panel_rows)
    private val line: SeekLine = activity.findViewById(R.id.seek_line)
    private val play: ImageButton = activity.findViewById(R.id.ctl_play)
    private val timeNow: TextView = activity.findViewById(R.id.time_now)
    private val timeLeft: TextView = activity.findViewById(R.id.time_left)
    private val leftGroup: ViewGroup = activity.findViewById(R.id.controls_left)
    private val rightGroup: ViewGroup = activity.findViewById(R.id.controls_right)
    private val titleView: TextView = activity.findViewById(R.id.title)
    private val subtitleView: TextView = activity.findViewById(R.id.subtitle)
    private val handler = Handler(Looper.getMainLooper())
    private var opener: View? = null
    private var panelOnLeft = false
    private var lastFocus: View = play
    private var stats: TextView? = null
    private var showing = false
    private var subStylePreviewActive = false
    private val rowSteppers = HashMap<View, Pair<() -> Unit, () -> Unit>>()

    private val hide = Runnable { if (!panelOpen) hide() }
    private val tick = object : Runnable {
        override fun run() {
            paint()
            handler.postDelayed(this, 500)
        }
    }

    private val buttons = listOf(R.id.ctl_play, R.id.ctl_rewind, R.id.ctl_forward, R.id.ctl_next, R.id.ctl_episodes, R.id.ctl_sources, R.id.ctl_stats, R.id.ctl_picture, R.id.ctl_speed, R.id.ctl_subtitles, R.id.ctl_audio, R.id.ctl_party)
        .map { activity.findViewById<View>(it) }

    override val visible get() = showing
    override val panelOpen get() = panel.visibility == View.VISIBLE

    init {
        line.accent = accent
        click(R.id.ctl_back) { leave(false) }
        click(R.id.ctl_play) { exo.playWhenReady = !exo.playWhenReady; paint() }
        click(R.id.ctl_rewind) { seek(-1); paint() }
        click(R.id.ctl_forward) { seek(+1); paint() }
        click(R.id.ctl_next) { leave(true) }
        activity.findViewById<View>(R.id.ctl_next).visibility = if (hasNext) View.VISIBLE else View.GONE
        click(R.id.ctl_episodes) { showEpisodes(it) }
        activity.findViewById<View>(R.id.ctl_episodes).visibility = if (episodes.size > 1) View.VISIBLE else View.GONE
        click(R.id.ctl_sources) { showSources(it) }
        click(R.id.ctl_stats) { showStats(it) }
        click(R.id.ctl_picture) { showPicture(it) }
        click(R.id.ctl_speed) { showSpeed(it) }
        click(R.id.ctl_subtitles) { showTracks(it, C.TRACK_TYPE_TEXT, I18n.panelSubtitles) }
        click(R.id.ctl_audio) { showTracks(it, C.TRACK_TYPE_AUDIO, I18n.panelAudio) }
        click(R.id.ctl_party) { showParty(it) }
        // Phones: a tap shows or hides them, and the bar can be touched
        playerView.setOnClickListener { if (visible) hide() else show() }
        root.setOnClickListener { hide() }
        line.setOnTouchListener { view, event ->
            val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return@setOnTouchListener false
            exo.seekTo((duration * (event.x / view.width).coerceIn(0f, 1f)).toLong())
            paint()
            poke()
            true
        }
        line.setOnKeyListener { _, code, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { seek(-1); paint(); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { seek(+1); paint(); true }
                else -> false
            }
        }
    }

    /** Upright on a phone: the title moves above the buttons, and they share the width */
    override fun fit(widthDp: Int, upright: Boolean) {
        val shown = buttons.count { it.visibility != View.GONE }
        val maxBtn = if (!upright && shown >= 9) 48 else 52
        val size = dp(minOf(maxBtn, (widthDp - 16) / shown - 2))
        val gap = dp(if (upright) 2 else 4)
        for (button in buttons) {
            button.layoutParams = (button.layoutParams as ViewGroup.MarginLayoutParams).apply { width = size; height = size; marginEnd = gap }
            button.setPadding(size / 4, size / 4, size / 4, size / 4)
        }
        val row = activity.findViewById<ViewGroup>(R.id.controls_row)
        val titles = activity.findViewById<View>(R.id.controls_title)
        row.setPadding(0, if (upright) dp(46) else 0, 0, 0)
        val side = dp(if (upright) 12 else 52)
        val rowWidth = (dp(widthDp) - side * 2).coerceAtLeast(dp(120))
        if (upright) {
            titles.layoutParams = (titles.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dp(-44)
                marginStart = 0
                marginEnd = 0
            }
            titleView.maxWidth = rowWidth
            subtitleView.maxWidth = rowWidth
        } else {
            val leftShown = (0 until leftGroup.childCount).count { leftGroup.getChildAt(it).visibility != View.GONE }
            val rightShown = (0 until rightGroup.childCount).count { rightGroup.getChildAt(it).visibility != View.GONE }
            val slot = size + gap
            val leftUsed = if (leftShown > 0) leftShown * slot + dp(16) else 0
            val rightUsed = if (rightShown > 0) rightShown * slot + dp(16) else 0
            val symMargin = maxOf(leftUsed, rightUsed)
            val availCenter = (rowWidth - symMargin * 2).coerceAtLeast(dp(140))
            titles.layoutParams = (titles.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                gravity = Gravity.CENTER
                topMargin = 0
                marginStart = symMargin
                marginEnd = symMargin
            }
            titleView.maxWidth = availCenter
            subtitleView.maxWidth = availCenter
        }
        // (the seek bar gets the room when it's narrow)
        for (id in listOf(R.id.time_now, R.id.time_left)) activity.findViewById<TextView>(id).minWidth = dp(if (upright) 44 else 72)
        activity.findViewById<View>(R.id.controls_bottom).setPadding(side, 0, side, dp(26))
        panel.layoutParams = (panel.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
            width = minOf(dp(380), dp(widthDp - 24))
            gravity = (if (panelOnLeft) Gravity.START else Gravity.END) or Gravity.BOTTOM
            marginStart = if (panelOnLeft) (if (upright) dp(12) else dp(56)) else 0
            marginEnd = if (panelOnLeft) 0 else (if (upright) dp(12) else dp(56))
            bottomMargin = dp(if (upright) 170 else 104)
        }
    }

    private fun click(id: Int, action: (View) -> Unit) {
        activity.findViewById<View>(id).apply {
            setOnClickListener { action(it) }
            setOnFocusChangeListener { view, has -> if (has) lastFocus = view }
        }
    }

    override fun show() {
        if (!showing) {
            showing = true
            root.animate().cancel()
            if (root.visibility != View.VISIBLE) {
                root.alpha = 0f
                root.visibility = View.VISIBLE
            }
            root.animate().alpha(1f).setDuration(150).start()
            if (clock != null) {
                clock.animate().cancel()
                if (clock.visibility != View.VISIBLE) {
                    clock.alpha = 0f
                    clock.visibility = View.VISIBLE
                }
                clock.animate().alpha(1f).setDuration(150).start()
            }
            // Subtitles sit above the controls while they're up
            playerView.subtitleView?.translationY = -dp(if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) 0 else 110).toFloat()
            handler.post(tick)
            (if (lastFocus.isShown) lastFocus else play).requestFocus()
        }
        poke()
    }

    /** Pressing anything keeps them up a while longer */
    override fun poke() {
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, if (subStylePreviewActive) 22_000L else HIDE_AFTER_MS)
    }

    override fun hide() {
        showing = false
        closePanel()
        playerView.subtitleView?.translationY = 0f
        handler.removeCallbacks(tick)
        handler.removeCallbacks(hide)
        root.animate().cancel()
        root.animate().alpha(0f).setDuration(150).withEndAction {
            if (!showing) root.visibility = View.GONE
        }.start()
        clock?.let { c ->
            c.animate().cancel()
            c.animate().alpha(0f).setDuration(150).withEndAction {
                if (!showing) c.visibility = View.GONE
            }.start()
        }
        playerView.requestFocus()
    }

    override fun release() = handler.removeCallbacksAndMessages(null)

    fun paint() {
        play.setImageResource(if (exo.playWhenReady) R.drawable.ic_pause else R.drawable.ic_play)
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        timeNow.text = time(exo.currentPosition)
        timeLeft.text = if (duration > 0) "-" + time(duration - exo.currentPosition) else "--:--"
        line.played = if (duration > 0) exo.currentPosition.toFloat() / duration else 0f
        line.loaded = if (duration > 0) exo.bufferedPosition.toFloat() / duration else 0f
        stats?.let { it.text = statsText() }
    }

    private fun time(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000).toInt()
        val h = total / 3600
        val m = total / 60 % 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** The remote stays inside an open menu: up and down move through it, sideways does nothing */
    override fun panelKey(code: Int): Boolean {
        if (!panelOpen) return false
        val focused = panelRows.findFocus()
        val rows = (0 until panelRows.childCount).map { panelRows.getChildAt(it) }.filter { it.isFocusable }
        val at = rows.indexOf(focused)
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                val target = if (at < 0) rows.lastOrNull() else rows.getOrNull(at - 1)
                target?.requestFocus()
                poke()
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                val target = if (at < 0) rows.firstOrNull() else rows.getOrNull(at + 1)
                target?.requestFocus()
                poke()
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                focused?.let { rowSteppers[it]?.first?.invoke() }
                poke()
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                focused?.let { rowSteppers[it]?.second?.invoke() }
                poke()
            }
            else -> return false
        }
        return true
    }

    private fun exitSubStylePreviewMode() {
        if (!subStylePreviewActive) return
        subStylePreviewActive = false
        activity.findViewById<View>(R.id.controls_bottom)?.animate()?.alpha(1f)?.setDuration(120)?.start()
        if (showing) {
            val upright = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
            playerView.subtitleView?.translationY = -dp(if (upright) 0 else 110).toFloat()
        }
        onSubStylePreviewMode?.invoke(false)
    }

    override fun closePanel(): Boolean {
        if (!panelOpen) return false
        exitSubStylePreviewMode()
        rowSteppers.clear()
        panel.visibility = View.GONE
        stats = null
        panelRows.removeAllViews()
        val target = opener?.takeIf { it.isShown } ?: play
        target.requestFocus()
        poke()
        return true
    }

    private fun openPanel(from: View, title: String, keepStylePreview: Boolean = false) {
        if (!keepStylePreview) exitSubStylePreviewMode()
        rowSteppers.clear()
        opener = from
        panelOnLeft = from.id == R.id.ctl_episodes
        (panel.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            val upright = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
            val side = if (upright) dp(12) else dp(56)
            lp.gravity = (if (panelOnLeft) Gravity.START else Gravity.END) or Gravity.BOTTOM
            lp.marginStart = if (panelOnLeft) side else 0
            lp.marginEnd = if (panelOnLeft) 0 else side
            panel.layoutParams = lp
        }
        panelTitle.text = title
        panelRows.removeAllViews()
        panel.visibility = View.VISIBLE
    }

    private fun heading(text: String) = TextView(activity).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.argb(153, 255, 255, 255))
        setPadding(dp(12), dp(12), dp(12), dp(4))
        panelRows.addView(this)
    }

    private fun row(text: String, on: Boolean, keepOpen: Boolean = false, action: () -> Unit): TextView = TextView(activity).apply {
        if (on) {
            val s = android.text.SpannableString("✓  $text")
            s.setSpan(android.text.style.ForegroundColorSpan(Color.parseColor("#E50914")), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            this.text = s
        } else {
            this.text = text
        }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(42)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setBackgroundResource(R.drawable.panel_row)
        setTextColor(if (on) Color.WHITE else Color.argb(204, 255, 255, 255))
        isFocusable = true
        setOnFocusChangeListener { view, has ->
            (view as TextView).setTextColor(if (has) Color.BLACK else if (on) Color.WHITE else Color.argb(204, 255, 255, 255))
        }
        setOnClickListener { action(); if (!keepOpen) closePanel() }
        panelRows.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        tag = if (on) "on" else null
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun focusFirst() {
        val rows = (0 until panelRows.childCount).map { panelRows.getChildAt(it) }.filter { it.isFocusable }
        (rows.firstOrNull { it.tag == "on" } ?: rows.firstOrNull())?.requestFocus()
    }

    private var partyCode = ""
    private var partyPeople = emptyList<String>()

    /** The Party button shows while this viewer is in a watch party */
    override fun party(on: Boolean, code: String, people: List<String>) {
        partyCode = code
        partyPeople = people
        val button = activity.findViewById<View>(R.id.ctl_party)
        val shown = if (on) View.VISIBLE else View.GONE
        if (button.visibility != shown) {
            button.visibility = shown
            activity.refit()
        }
    }

    private fun showParty(from: View) {
        openPanel(from, "Xem chung · $partyCode")
        heading(if (partyPeople.isEmpty()) "Đang chờ bạn bè" else "Đang xem cùng")
        for (name in partyPeople) row(name, false, keepOpen = true) {}
        row("Rời phòng xem chung", false) { leaveParty() }
        focusFirst()
    }

    private fun showEpisodes(from: View, forcedSeason: Int? = null) {
        val header = if (sourceLabel.isNotBlank()) I18n.panelEpisodesWithSource(sourceLabel) else I18n.panelEpisodes
        openPanel(from, header)
        val seasons = episodes.map { it.season }.distinct()
        val currentSeason = forcedSeason
            ?: episodes.firstOrNull { it.id == currentVideoId }?.season
            ?: seasons.firstOrNull()
            ?: 1
        if (seasons.size > 1) {
            val seasonText = if (currentSeason == 0) I18n.seasonSpecial else I18n.seasonLabel(currentSeason)
            row(I18n.changeSeasonRow(seasonText, seasons.size), false, keepOpen = true) {
                showSeasons(from, currentSeason)
            }
        }
        val list = episodes.filter { it.season == currentSeason }
        heading(I18n.seasonCountLabel(currentSeason, list.size))
        for (ep in list) {
            val active = ep.id == currentVideoId
            row(PlaybackBus.formatEpisodeLabel(ep), active) {
                if (!active) pickEpisode(ep.id)
            }
        }
        panelRows.post {
            focusFirst()
            val scroller = panelRows.parent as? android.widget.ScrollView ?: return@post
            val activeView = (0 until panelRows.childCount).map { panelRows.getChildAt(it) }.firstOrNull { it.tag == "on" } ?: return@post
            val targetY = (activeView.top - scroller.height / 2 + activeView.height / 2).coerceAtLeast(0)
            scroller.scrollTo(0, targetY)
        }
    }

    private fun showSeasons(from: View, selectedSeason: Int) {
        openPanel(from, I18n.panelSelectSeason)
        for (s in episodes.map { it.season }.distinct()) {
            val count = episodes.count { it.season == s }
            row(I18n.seasonCountLabel(s, count), s == selectedSeason, keepOpen = true) { showEpisodes(from, s) }
        }
        panelRows.post { focusFirst() }
    }

    private fun showSpeed(from: View) {
        openPanel(from, I18n.panelSpeed)
        for (speed in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)) {
            row(if (speed == 1f) I18n.speedNormal else "${speed}x", exo.playbackParameters.speed == speed) { exo.setPlaybackSpeed(speed) }
        }
        focusFirst()
    }

    private fun showPicture(from: View) {
        openPanel(from, I18n.panelPictureSound)
        heading(I18n.aspectHeading)
        val modes = listOf(
            I18n.aspectFit to AspectRatioFrameLayout.RESIZE_MODE_FIT,
            I18n.aspectZoom to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            I18n.aspectFill to AspectRatioFrameLayout.RESIZE_MODE_FILL,
        )
        for ((name, mode) in modes) row(name, playerView.resizeMode == mode) { playerView.resizeMode = mode }
        heading(I18n.zoomHeading)
        val zooms = listOfNotNull("off" to I18n.zoomOff, ("auto" to I18n.zoomRemoveBars).takeIf { zoom.canMeasure }, "1.1" to "110%", "1.25" to "125%", "1.33" to "133%")
        for ((value, name) in zooms) row(name, zoom.mode == value) { zoom.set(value) }
        heading(I18n.audioHeading)
        for (mode in SoundMode.MODES) row(SoundMode.displayLabel(mode), sound.mode === mode) { sound.mode = mode }
        focusFirst()
    }

    private fun showTracks(from: View, type: Int, title: String) {
        openPanel(from, title)
        val groups = exo.currentTracks.groups.filter { it.type == type }
        val anySelected = groups.any { it.isSelected }
        if (type == C.TRACK_TYPE_TEXT && anySelected) {
            heading(I18n.subDelayHeading)
            val shown = { ms: Long -> panelTitle.text = if (ms == 0L) I18n.panelSubtitles else "${I18n.panelSubtitles} · %+.2f s".format(ms / 1000f) }
            shown(subtitleDelay(0))
            if (onAutoSyncSub != null) {
                row(I18n.subAutoSyncBtn, false) { onAutoSyncSub.invoke() }
            }
            row(I18n.subShiftEarly1s, false, keepOpen = true) { shown(subtitleDelay(-1000)) }
            row(I18n.subShiftEarly25, false, keepOpen = true) { shown(subtitleDelay(-250)) }
            row(I18n.subShiftReset, false, keepOpen = true) { shown(subtitleDelay(-subtitleDelay(0))) }
            row(I18n.subShiftLate25, false, keepOpen = true) { shown(subtitleDelay(+250)) }
            row(I18n.subShiftLate1s, false, keepOpen = true) { shown(subtitleDelay(+1000)) }
        }
        if (type == C.TRACK_TYPE_TEXT) {
            if (onUpdateSubStyle != null) {
                row(I18n.subLiveStyleMenuRow, false, keepOpen = true) {
                    showSubtitleStylePanel(from)
                }
            }
            if (anySelected) heading(I18n.subListHeading)
            aiTranslateSubLabel()?.let { aiLabel ->
                row(aiLabel, aiTranslateSubActive()) {
                    onAiTranslateSub?.invoke()
                }
            }
            if (onToggleBilingualSub != null) {
                row(I18n.bilingualSubPlayerToggle(bilingualSubActive()), bilingualSubActive()) {
                    onToggleBilingualSub.invoke()
                }
            }
            if (onToggleAiDub != null) {
                val curVoice = DubVoiceCatalog.resolveVoice(aiDubVoice())
                row(I18n.aiDubPlayerToggle(curVoice.shortName, aiDubActive()), aiDubActive()) {
                    onToggleAiDub.invoke()
                }
                row(I18n.aiDubPanelVoiceRow(curVoice.shortName), false, keepOpen = true) {
                    showDubVoices(from)
                }
                row(I18n.aiDubPanelStyleRow(I18n.dubStyleLabel(aiDubStyle())), false, keepOpen = true) {
                    showDubStyles(from)
                }
            }
            row(I18n.subOff, !anySelected) {
                onManualSubtitlePicked(null)
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(type).setTrackTypeDisabled(type, true).build()
            }
            val textItems = mutableListOf<Triple<androidx.media3.common.Tracks.Group, Int, Boolean>>()
            for (group in groups) for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                val isExternal = PlayerActivity.isExternalFormat(fmt)
                textItems.add(Triple(group, i, isExternal))
            }
            textItems.sortBy { if (it.third) 1 else 0 }
            textItems.forEachIndexed { idx, (group, i, isExternal) ->
                val fmt = group.getTrackFormat(i)
                val baseName = formatTrackBaseName(fmt, "${I18n.panelSubtitles} ${idx + 1}")
                val finalLabel = if (baseName.contains("·")) {
                    baseName
                } else {
                    baseName + if (isExternal) I18n.subExternalTag else I18n.subEmbeddedTag
                }
                row(finalLabel, group.isTrackSelected(i)) {
                    onManualSubtitlePicked(fmt)
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                }
            }
            focusFirst()
            return
        }
        if (type == C.TRACK_TYPE_AUDIO && onToggleAiDub != null) {
            val curVoice = DubVoiceCatalog.resolveVoice(aiDubVoice())
            row(I18n.aiDubPlayerToggle(curVoice.shortName, aiDubActive()), aiDubActive()) {
                onToggleAiDub.invoke()
            }
            row(I18n.aiDubPanelVoiceRow(curVoice.shortName), false, keepOpen = true) {
                showDubVoices(from)
            }
            row(I18n.aiDubPanelStyleRow(I18n.dubStyleLabel(aiDubStyle())), false, keepOpen = true) {
                showDubStyles(from)
            }
        }
        var number = 0
        for (group in groups) for (i in 0 until group.length) {
            val supported = group.isTrackSupported(i)
            // (a sound track that can't play stays listed, so it's clear why there's no sound)
            if (!supported && type != C.TRACK_TYPE_AUDIO) continue
            number++
            val format = group.getTrackFormat(i)
            val name = formatTrackBaseName(format, "Track $number")
            val channels = if (type == C.TRACK_TYPE_AUDIO && format.channelCount > 0) " · ${channelName(format.channelCount)}" else ""
            val kind = if (type == C.TRACK_TYPE_AUDIO) audioKind(format.sampleMimeType) else ""
            if (!supported) {
                row("$name$channels$kind${I18n.unsupportedTag}", false) {}
                continue
            }
            row(name + channels + kind, group.isTrackSelected(i)) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(type, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    .build()
            }
        }
        if (number == 0 && type == C.TRACK_TYPE_AUDIO) row(I18n.noOtherAudio, false) {}
        focusFirst()
    }

    private fun showDubVoices(from: View) {
        openPanel(from, I18n.aiDubVoicePickerTitle)
        val currentId = DubVoiceCatalog.resolveVoice(aiDubVoice()).id
        for (v in DubVoiceCatalog.VOICES) {
            row(v.displayLabel(), v.id == currentId) {
                onPickAiDubVoice?.invoke(v.id)
            }
        }
        focusFirst()
    }

    private fun showDubStyles(from: View) {
        openPanel(from, I18n.aiDubStylePickerTitle)
        val currentId = DubVoiceCatalog.resolveStyle(aiDubStyle()).id
        for (s in DubVoiceCatalog.STYLES) {
            row(I18n.dubStyleLabel(s.id), s.id == currentId) {
                onPickAiDubStyle?.invoke(s.id)
            }
        }
        focusFirst()
    }

    private fun showSubtitleStylePanel(from: View) {
        openPanel(from, I18n.subLiveStylePanelTitle, keepStylePreview = true)
        if (!subStylePreviewActive) {
            subStylePreviewActive = true
            activity.findViewById<View>(R.id.controls_bottom)?.animate()?.alpha(0.15f)?.setDuration(120)?.start()
            playerView.subtitleView?.translationY = 0f
            onSubStylePreviewMode?.invoke(true)
        }
        poke()

        val refreshers = ArrayList<() -> Unit>()
        fun refreshAllLabels() {
            for (fn in refreshers) fn()
        }

        fun stepper(labelFn: () -> String, onStep: (Int) -> Unit): TextView {
            lateinit var tv: TextView
            fun updateText() {
                tv.text = "◀  ${labelFn()}  ▶"
            }
            tv = row("◀  ${labelFn()}  ▶", on = false, keepOpen = true) {
                onStep(+1)
                refreshAllLabels()
            }
            rowSteppers[tv] = ({ onStep(-1); refreshAllLabels() }) to ({ onStep(+1); refreshAllLabels() })
            refreshers.add(::updateText)
            return tv
        }

        fun mutate(transform: (SubtitleStylePrefs) -> SubtitleStylePrefs) {
            val next = transform(subStyleProvider())
            onUpdateSubStyle?.invoke(next)
        }

        stepper({ I18n.subAnchorRow(subStyleProvider().positionAnchor) }) { dir ->
            mutate { SubtitleStyleController.stepAnchor(it, dir) }
        }
        stepper({ I18n.subOffsetRow(subStyleProvider().offsetPercent) }) { dir ->
            mutate { SubtitleStyleController.stepOffset(it, dir, step = 2) }
        }
        stepper({ I18n.subSizeRow(subStyleProvider().sizePercent) }) { dir ->
            mutate { SubtitleStyleController.stepSize(it, dir) }
        }
        stepper({ I18n.subColorRow(subStyleProvider().textColorHex) }) { dir ->
            mutate { SubtitleStyleController.stepColor(it, dir) }
        }
        stepper({ I18n.subTextOpacityRow(subStyleProvider().textOpacityPercent) }) { dir ->
            mutate { SubtitleStyleController.stepTextOpacity(it, dir) }
        }
        stepper({ I18n.subModeRow(subStyleProvider().styleMode) }) { dir ->
            mutate { SubtitleStyleController.stepMode(it, dir) }
        }
        stepper({ I18n.subBoxOpacityRow(subStyleProvider().boxOpacityPercent) }) { dir ->
            mutate { SubtitleStyleController.stepBoxOpacity(it, dir) }
        }
        stepper({ I18n.subBoldRow(subStyleProvider().bold) }) { _ ->
            mutate { SubtitleStyleController.toggleBold(it) }
        }

        if (onToggleBilingualSub != null) {
            heading("SONG NGỮ / BILINGUAL")
            stepper({ I18n.bilingualSubPlayerToggle(bilingualSubActive()) }) { _ ->
                onToggleBilingualSub.invoke()
            }
            stepper({ I18n.bilingualOrderRow(subStyleProvider().bilingualOrder) }) { dir ->
                mutate { SubtitleStyleController.stepBilingualOrder(it, dir) }
            }
            stepper({ I18n.bilingualScaleRow(subStyleProvider().bilingualScalePercent) }) { dir ->
                mutate { SubtitleStyleController.stepBilingualScale(it, dir) }
            }
            stepper({ I18n.bilingualColorRow(subStyleProvider().bilingualColorHex) }) { dir ->
                mutate { SubtitleStyleController.stepBilingualColor(it, dir) }
            }
        }

        row(I18n.subResetDefaultRow, on = false, keepOpen = true) {
            onUpdateSubStyle?.invoke(SubtitleStylePrefs.DEFAULT)
            refreshAllLabels()
        }
        row(I18n.subBackToTrackList, on = false, keepOpen = true) {
            exitSubStylePreviewMode()
            showTracks(from, C.TRACK_TYPE_TEXT, I18n.panelSubtitles)
        }
        focusFirst()
    }

    private fun audioKind(mime: String?) = when (mime) {
        MimeTypes.AUDIO_AC3 -> " · Dolby Digital"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> " · Dolby Digital+"
        MimeTypes.AUDIO_TRUEHD -> " · TrueHD"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> " · DTS"
        else -> ""
    }

    private fun formatTrackBaseName(fmt: androidx.media3.common.Format, fallback: String): String {
        val displayLocale = java.util.Locale.forLanguageTag(I18n.current.code)
        val langCode = fmt.language?.trim()?.lowercase().orEmpty()
        val langName = if (langCode.isNotEmpty() && langCode != "und" && langCode != "unknown") {
            java.util.Locale.forLanguageTag(langCode).getDisplayLanguage(displayLocale)
                .takeIf { it.isNotBlank() && !it.equals(langCode, ignoreCase = true) && !it.equals("und", ignoreCase = true) }
                ?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(displayLocale) else it.toString() }
        } else {
            null
        }
        val cleanLabel = fmt.label?.trim()?.trimStart('-', '_', ' ', '•', '·')?.trim().orEmpty()
        val isWatermark = cleanLabel.matches(Regex("^(?:www\\.)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+$", RegexOption.IGNORE_CASE))
        return when {
            langName != null && cleanLabel.isNotEmpty() && !isWatermark && !cleanLabel.contains(langName, ignoreCase = true) ->
                "$langName ($cleanLabel)"
            langName != null -> langName
            cleanLabel.isNotEmpty() && !isWatermark -> cleanLabel
            else -> fallback
        }
    }

    private fun channelName(count: Int) = when (count) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$count channels"
    }

    private fun showSources(from: View) {
        val loader = onOpenSources ?: return
        openPanel(from, "Nguồn phát")
        val render: (List<vn.justindo.tv.core.StreamItem>, String?) -> Unit = { items, err ->
            if (panelOpen && opener === from) {
                renderSourcesList(from, items, err)
            }
        }
        row("Đang tìm nguồn phát…", false, keepOpen = true) {}
        loader(render)
    }

    private fun renderSourcesList(from: View, items: List<vn.justindo.tv.core.StreamItem>, err: String?) {
        if (!panelOpen || opener !== from) return
        panelRows.removeAllViews()
        if (onRefreshSources != null) {
            row("🔄 Làm mới danh sách nguồn", false, keepOpen = true) {
                panelRows.removeAllViews()
                row("Đang tải lại nguồn…", false, keepOpen = true) {}
                onRefreshSources.invoke { refreshed, rErr ->
                    renderSourcesList(from, refreshed, rErr)
                }
            }
        }
        renderSourcesRows(items, err)
        focusFirst()
    }

    private fun renderSourcesRows(items: List<vn.justindo.tv.core.StreamItem>, err: String?) {
        if (!err.isNullOrBlank()) {
            heading(err)
            return
        }
        if (items.isEmpty()) {
            heading("Không tìm thấy nguồn phát khác")
            return
        }
        val activeLabel = currentSourceLabel()
        items.take(18).forEach { st ->
            val label = buildString {
                append(st.provider).append(" · ").append(st.quality)
                if (st.isTorrent && (st.seeds ?: 0) > 0) append(" · ").append(st.seeds).append(" peer")
                else if (!st.url.isNullOrBlank()) append(" · Direct")
            }
            val isCur = activeLabel == "${st.provider} · ${st.quality}"
            row(label, isCur) {
                onSwitchSource?.invoke(st)
            }
        }
    }

    private fun showStats(from: View) {
        openPanel(from, I18n.panelStats)
        val text = TextView(activity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(0f, 1.35f)
            setPadding(dp(12), 0, dp(12), dp(10))
            isFocusable = true
        }
        panelRows.addView(text)
        stats = text
        text.requestFocus()
        paint()
    }

    private fun statsText(): String {
        val video = exo.videoFormat
        val audio = exo.audioFormat
        fun codec(mime: String?) = mime?.substringAfter('/')?.removePrefix("x-")?.uppercase() ?: "—"
        val lines = mutableListOf<String>()
        lines += "${I18n.statsFrame}  " + (if (video != null) "${video.width} × ${video.height}" else "—")
        lines += "${I18n.statsVideo}  " + codec(video?.sampleMimeType) + (video?.frameRate?.takeIf { it > 0 }?.let { " · %.0f fps".format(it) } ?: "")
        lines += "${I18n.statsAudio}  " + codec(audio?.sampleMimeType) + (audio?.channelCount?.takeIf { it > 0 }?.let { " · " + channelName(it) } ?: "")
        (video?.bitrate?.takeIf { it > 0 })?.let { lines += "${I18n.statsBitrate}  %.1f Mbps".format(it / 1_000_000f) }
        lines += I18n.statsBuffered(exo.totalBufferedDuration / 1000f)
        return lines.joinToString("\n")
    }

    private companion object {
        const val HIDE_AFTER_MS = 6000L
    }
}
