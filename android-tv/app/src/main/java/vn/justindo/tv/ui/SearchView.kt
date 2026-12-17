package vn.justindo.tv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.MetaCard

class SearchView(
    context: Context,
    private val scope: CoroutineScope,
    private val onVoiceClick: () -> Unit,
    private val onFocusTopBar: (() -> Unit)? = null
) : FrameLayout(context) {

    private val input = UiStyles.createTvInput(context, I18n.searchHint) { runSearchNow() }
    private val spinner = ProgressBar(context).apply { visibility = View.GONE }
    private val statusText = TextView(context).apply {
        text = I18n.searchIdlePrompt
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(UiColors.TEXT_SECONDARY)
    }
    private val movieHeader = TextView(context).apply {
        text = I18n.searchMovies
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(UiColors.TEXT_PRIMARY)
        visibility = View.GONE
    }
    private val seriesHeader = TextView(context).apply {
        text = I18n.searchSeries
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(UiColors.TEXT_PRIMARY)
        visibility = View.GONE
    }
    private val movieRow = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        itemAnimator = null
    }
    private val seriesRow = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        itemAnimator = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null

    init {
        setBackgroundColor(UiColors.BG_CANVAS)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(48), context.dp(72), context.dp(48), context.dp(24))
        }

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val voiceBtn = UiStyles.createActionButton(context, I18n.voiceButton, primary = false) { onVoiceClick() }
        val searchBtn = UiStyles.createActionButton(context, I18n.searchButton, primary = true) { runSearchNow() }
        val barKeyListener = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        onFocusTopBar?.invoke()
                        return@OnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (movieRow.visibility == View.VISIBLE && (movieRow.adapter?.itemCount ?: 0) > 0) {
                            movieRow.requestFocus()
                            return@OnKeyListener true
                        }
                        if (seriesRow.visibility == View.VISIBLE && (seriesRow.adapter?.itemCount ?: 0) > 0) {
                            seriesRow.requestFocus()
                            return@OnKeyListener true
                        }
                    }
                }
            }
            false
        }
        voiceBtn.setOnKeyListener(barKeyListener)
        searchBtn.setOnKeyListener(barKeyListener)
        val origInputKey = input.onFocusChangeListener
        val prevKeyListener = View.OnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                onFocusTopBar?.invoke()
                return@OnKeyListener true
            }
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                v.performClick()
                return@OnKeyListener true
            }
            false
        }
        input.setOnKeyListener(prevKeyListener)
        origInputKey?.let { input.onFocusChangeListener = it }

        bar.addView(voiceBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = context.dp(10)
        })
        bar.addView(input, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = context.dp(10)
        })
        bar.addView(searchBtn)

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                pendingSearch?.let { handler.removeCallbacks(it) }
                val q = s?.toString()?.trim().orEmpty()
                if (q.length < 2) return
                val task = Runnable { executeQuery(q) }
                pendingSearch = task
                handler.postDelayed(task, 350L)
            }
        })

        val scroll = ScrollView(context)
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        content.addView(spinner, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(16)
        })
        content.addView(statusText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(16)
        })
        content.addView(movieHeader, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(18)
            bottomMargin = context.dp(8)
        })
        content.addView(movieRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(seriesHeader, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(18)
            bottomMargin = context.dp(8)
        })
        content.addView(seriesRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        scroll.addView(content)
        root.addView(bar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setVoiceQuery(query: String) {
        input.setText(query)
        input.setSelection(query.length)
        executeQuery(query)
    }

    fun focusDefault(): Boolean {
        input.post { input.requestFocus() }
        return true
    }

    private fun runSearchNow() {
        val q = input.text?.toString()?.trim().orEmpty()
        if (q.isNotEmpty()) executeQuery(q)
    }

    private fun executeQuery(query: String) {
        spinner.visibility = View.VISIBLE
        statusText.visibility = View.GONE
        scope.launch {
            val res = runCatching { JustinCore.search(query) }
            spinner.visibility = View.GONE
            res.onSuccess { r ->
                movieHeader.visibility = if (r.movies.isNotEmpty()) View.VISIBLE else View.GONE
                seriesHeader.visibility = if (r.series.isNotEmpty()) View.VISIBLE else View.GONE
                movieRow.adapter = SearchRowAdapter(r.movies, isSeriesRow = false)
                seriesRow.adapter = SearchRowAdapter(r.series, isSeriesRow = true)
                if (r.movies.isEmpty() && r.series.isEmpty()) {
                    statusText.text = I18n.searchEmpty(query)
                    statusText.visibility = View.VISIBLE
                }
            }.onFailure { err ->
                statusText.text = err.message ?: I18n.searchError
                statusText.visibility = View.VISIBLE
            }
        }
    }

    private inner class SearchRowAdapter(
        private val items: List<MetaCard>,
        private val isSeriesRow: Boolean
    ) : RecyclerView.Adapter<SearchHolder>() {
        override fun getItemCount(): Int = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SearchHolder = SearchHolder(parent.context, isSeriesRow)
        override fun onBindViewHolder(holder: SearchHolder, position: Int) = holder.bind(items[position], position)
    }

    private inner class SearchHolder(ctx: Context, private val isSeriesRow: Boolean) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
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
            col.layoutParams = RecyclerView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(12)
            }
            val pad = ctx.dp(3)
            frame.setPadding(pad, pad, pad, pad)
            frame.addView(img, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            col.addView(frame, LinearLayout.LayoutParams(ctx.dp(138), ctx.dp(207)))
            col.addView(nameView, LinearLayout.LayoutParams(ctx.dp(138), LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(5)
            })
            UiStyles.attachCardFocus(frame) { has ->
                nameView.setTextColor(if (has) UiColors.TEXT_PRIMARY else UiColors.TEXT_SECONDARY)
            }
            frame.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (boundPos == 0) return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_UP -> if (!isSeriesRow || movieRow.visibility != View.VISIBLE) {
                            input.requestFocus()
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

        fun bind(c: MetaCard, pos: Int) {
            card = c
            boundPos = pos
            nameView.text = c.name
            val art = c.poster ?: c.background
            if (!art.isNullOrBlank()) img.load(art) else img.setImageDrawable(null)
        }
    }
}
