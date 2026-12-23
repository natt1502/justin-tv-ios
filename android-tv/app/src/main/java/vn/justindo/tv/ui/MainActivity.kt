package vn.justindo.tv.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vn.justindo.tv.BuildConfig
import vn.justindo.tv.core.AppUpdater
import vn.justindo.tv.core.I18n
import vn.justindo.tv.core.JustinCore
import vn.justindo.tv.core.RemoteCompanionBridge
import vn.justindo.tv.core.UpdateInfo
import vn.justindo.tv.player.Intro

class MainActivity : AppCompatActivity() {

    private enum class Tab { HOME, DISCOVER, LIBRARY, SEARCH }

    private lateinit var rootFrame: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var homeView: HomeView
    private var discoverView: DiscoverView? = null
    private var libraryView: LibraryView? = null
    private var searchView: SearchView? = null
    private var loginView: LoginView? = null

    private val tabButtons = mutableMapOf<Tab, TextView>()
    private var activeTab = Tab.HOME
    private var loggedIn = false
    private var currentEmail: String? = null
    private var intro: Intro? = null
    private var lastBackAt = 0L
    private var homeNeedsRefresh = false
    private var pendingDeepLinkQuery: String? = null
    private lateinit var updateBadgeBtn: TextView
    private var pendingUpdateInfo: UpdateInfo? = null

    private val voiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val query = matches?.firstOrNull()?.trim().orEmpty()
            if (query.isNotEmpty() && loggedIn) {
                switchTab(Tab.SEARCH)
                ensureSearchView().setVoiceQuery(query)
            }
        }
    }

    private fun ensureDiscoverView(): DiscoverView {
        discoverView?.let { return it }
        return DiscoverView(this, lifecycleScope).apply {
            onFocusTopBar = { focusActiveTopTab() }
            visibility = View.GONE
            contentContainer.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }.also { discoverView = it }
    }

    private fun ensureLibraryView(): LibraryView {
        libraryView?.let { return it }
        return LibraryView(this, lifecycleScope).apply {
            onFocusTopBar = { focusActiveTopTab() }
            visibility = View.GONE
            contentContainer.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }.also { libraryView = it }
    }

    private fun ensureSearchView(): SearchView {
        searchView?.let { return it }
        return SearchView(this, lifecycleScope, onVoiceClick = { startVoiceSearch() }, onFocusTopBar = { focusActiveTopTab() }).apply {
            visibility = View.GONE
            contentContainer.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }.also { searchView = it }
    }

    private fun ensureLoginView(): LoginView {
        loginView?.let { return it }
        return LoginView(this, lifecycleScope) { onAuthenticated() }.apply {
            visibility = View.GONE
            contentContainer.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }.also { loginView = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        rootFrame = FrameLayout(this).apply { setBackgroundColor(UiColors.BG_CANVAS) }
        contentContainer = FrameLayout(this)
        topBar = buildTopBar()

        homeView = HomeView(this, lifecycleScope).apply {
            onFocusTopBar = { focusActiveTopTab() }
            onTopBarTranslucentChanged = { translucent -> updateTopBarStyle(translucent) }
        }
        contentContainer.addView(homeView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        rootFrame.addView(contentContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootFrame.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(62)))
        setContentView(rootFrame)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (intro?.showing == true) {
                    intro?.skip()
                    return
                }
                if (loggedIn && activeTab != Tab.HOME) {
                    switchTab(Tab.HOME)
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackAt < 2500L) {
                    finish()
                } else {
                    lastBackAt = now
                    Toast.makeText(this@MainActivity, I18n.pressBackAgainToExit, Toast.LENGTH_SHORT).show()
                }
            }
        })

        var bootstrapDone = false
        val skipIntro = savedInstanceState != null || intent.getBooleanExtra("skipIntro", false)
        if (!skipIntro) {
            intro = Intro(
                activity = this,
                parent = rootFrame,
                isContentReady = { bootstrapDone && (!loggedIn || homeView.isReady) },
                onReveal = { contentContainer.visibility = View.VISIBLE }
            ).also { it.start() }
        } else {
            contentContainer.visibility = View.VISIBLE
        }

        lifecycleScope.launch {
            val boot = runCatching { JustinCore.appBootstrap(I18n.current.code) }.getOrNull()
            loggedIn = boot?.auth?.loggedIn == true
            currentEmail = boot?.auth?.email
            bootstrapDone = true
            if (loggedIn) {
                topBar.visibility = View.VISIBLE
                switchTab(Tab.HOME)
                homeView.applyBootstrapAndLoad(boot?.homeCached)
                pendingDeepLinkQuery?.let { q ->
                    pendingDeepLinkQuery = null
                    openRemoteSearch(q)
                }
                checkOtaQuietly(delayForIntro = true, force = false)
            } else {
                showLogin()
            }
        }
        extractDeepLinkQuery(intent)?.let { pendingDeepLinkQuery = it }
        RemoteCompanionBridge.attachMain { query -> openRemoteSearch(query) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractDeepLinkQuery(intent)?.let { q ->
            if (loggedIn) openRemoteSearch(q) else pendingDeepLinkQuery = q
        }
    }

    private fun extractDeepLinkQuery(i: Intent?): String? {
        val data = i?.data ?: return null
        if (data.scheme == "justintv" && data.host == "search") {
            return data.getQueryParameter("q")?.trim()?.takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun openRemoteSearch(query: String) {
        if (!loggedIn) {
            pendingDeepLinkQuery = query
            return
        }
        switchTab(Tab.SEARCH)
        ensureSearchView().setVoiceQuery(query)
    }

    override fun onPause() {
        super.onPause()
        if (loggedIn) homeNeedsRefresh = true
        homeView.setAnimationsActive(false)
    }

    override fun onResume() {
        super.onResume()
        AppUpdater.resumePendingInstallIfReady(this)
        if (!loggedIn) return
        checkOtaQuietly(delayForIntro = false, force = false)
        when (activeTab) {
            Tab.HOME -> {
                homeView.setAnimationsActive(true)
                homeView.refreshFromCacheOrStale()
                homeNeedsRefresh = false
            }
            Tab.LIBRARY -> libraryView?.load()
            else -> {}
        }
    }

    override fun onDestroy() {
        RemoteCompanionBridge.detachMain()
        intro?.release()
        intro = null
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (intro?.showing == true && event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_BACK
            ) {
                intro?.skip()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(245, 11, 11, 13))
            setPadding(dp(48), dp(6), dp(48), dp(6))
            visibility = View.GONE
        }

        val brand = TextView(this).apply {
            text = "JUSTIN DO"
            typeface = UiStyles.bebasFont(this@MainActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTextColor(UiColors.ACCENT_RED)
            letterSpacing = 0.08f
        }
        bar.addView(brand, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(24)
        })

        val downToContent = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                return@OnKeyListener when (activeTab) {
                    Tab.HOME -> homeView.focusSpotlight()
                    Tab.DISCOVER -> ensureDiscoverView().focusFirstControl()
                    Tab.LIBRARY -> ensureLibraryView().focusFirstControl()
                    Tab.SEARCH -> ensureSearchView().focusDefault()
                }
            }
            false
        }

        val tabs = listOf(
            Tab.HOME to I18n.tabHome,
            Tab.DISCOVER to I18n.tabDiscover,
            Tab.LIBRARY to I18n.tabLibrary,
            Tab.SEARCH to I18n.tabSearch
        )
        for ((tab, title) in tabs) {
            val btn = UiStyles.createChipButton(this, title, tab == activeTab) { switchTab(tab) }
            btn.setOnKeyListener(downToContent)
            tabButtons[tab] = btn
            bar.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }

        val spacer = View(this)
        bar.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        val voiceBtn = UiStyles.createChipButton(this, "🎤", false) { startVoiceSearch() }
        val settingsBtn = UiStyles.createChipButton(this, I18n.tabSettings, false) { openSettings() }
        updateBadgeBtn = UiStyles.createActionButton(this, I18n.otaBadge(""), primary = true) {
            pendingUpdateInfo?.let { AppUpdater.showUpdateDialog(this, lifecycleScope, it) }
        }.apply {
            visibility = View.GONE
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        updateBadgeBtn.setOnKeyListener(downToContent)
        voiceBtn.setOnKeyListener(downToContent)
        settingsBtn.setOnKeyListener(downToContent)

        bar.addView(updateBadgeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        bar.addView(voiceBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        bar.addView(settingsBtn)
        return bar
    }

    private fun showUpdateBadge(info: UpdateInfo) {
        pendingUpdateInfo = info
        updateBadgeBtn.text = I18n.otaBadge(info.version)
        updateBadgeBtn.visibility = View.VISIBLE
    }

    private fun checkOtaQuietly(delayForIntro: Boolean, force: Boolean = false) {
        AppUpdater.latestAvailable?.let { showUpdateBadge(it) }
        if (!force && !AppUpdater.shouldRunSilentCheck(this)) return
        lifecycleScope.launch {
            val res = runCatching { AppUpdater.checkForUpdate(BuildConfig.VERSION_NAME, this@MainActivity) }
            res.onSuccess { info ->
                AppUpdater.markCheckedNow(this@MainActivity)
                if (info != null && !isFinishing && !isDestroyed) {
                    showUpdateBadge(info)
                    if (AppUpdater.shouldAutoPrompt(this@MainActivity, info.version)) {
                        if (delayForIntro) {
                            var waited = 0
                            while (intro?.showing == true && waited < 24) {
                                kotlinx.coroutines.delay(250L)
                                waited++
                            }
                        }
                        if (!isFinishing && !isDestroyed) {
                            AppUpdater.showUpdateDialog(this@MainActivity, lifecycleScope, info)
                        }
                    }
                }
            }
        }
    }

    private fun focusActiveTopTab() {
        val target = tabButtons[activeTab] ?: tabButtons[Tab.HOME]
        target?.requestFocus()
    }

    private fun updateTopBarStyle(translucent: Boolean) {
        if (activeTab == Tab.HOME && translucent) {
            topBar.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(204, 11, 11, 13), Color.argb(85, 11, 11, 13), Color.TRANSPARENT)
            )
        } else {
            topBar.setBackgroundColor(Color.argb(242, 11, 11, 13))
        }
    }

    private fun switchTab(tab: Tab) {
        activeTab = tab
        updateTopBarStyle(tab == Tab.HOME)
        for ((t, btn) in tabButtons) {
            val isSel = t == tab
            btn.tag = isSel
            btn.typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            btn.background = UiStyles.pillDrawable(
                this,
                if (btn.hasFocus()) UiColors.TEXT_PRIMARY else if (isSel) UiColors.ACCENT_RED else UiColors.BG_SURFACE,
                if (btn.hasFocus()) UiColors.TEXT_PRIMARY else if (isSel) UiColors.ACCENT_RED else UiColors.BORDER_SUBTLE,
                1,
                18
            )
            btn.setTextColor(if (btn.hasFocus()) Color.BLACK else UiColors.TEXT_PRIMARY)
        }
        loginView?.visibility = View.GONE
        homeView.visibility = if (tab == Tab.HOME) View.VISIBLE else View.GONE
        if (tab == Tab.DISCOVER) ensureDiscoverView().visibility = View.VISIBLE else discoverView?.visibility = View.GONE
        if (tab == Tab.LIBRARY) ensureLibraryView().visibility = View.VISIBLE else libraryView?.visibility = View.GONE
        if (tab == Tab.SEARCH) ensureSearchView().visibility = View.VISIBLE else searchView?.visibility = View.GONE

        homeView.setAnimationsActive(tab == Tab.HOME)
        when (tab) {
            Tab.HOME -> {
                if (homeNeedsRefresh) {
                    homeNeedsRefresh = false
                    homeView.refreshFromCacheOrStale()
                } else {
                    homeView.load(force = false)
                }
            }
            Tab.DISCOVER -> ensureDiscoverView().ensureLoaded()
            Tab.LIBRARY -> ensureLibraryView().load()
            Tab.SEARCH -> ensureSearchView().focusDefault()
        }
    }

    private fun showLogin() {
        loggedIn = false
        currentEmail = null
        homeNeedsRefresh = false
        homeView.setAnimationsActive(false)
        discoverView?.reset()
        searchView?.reset()
        val lv = ensureLoginView()
        lv.reset()
        topBar.visibility = View.GONE
        homeView.visibility = View.GONE
        discoverView?.visibility = View.GONE
        libraryView?.visibility = View.GONE
        searchView?.visibility = View.GONE
        lv.visibility = View.VISIBLE
        lv.focusDefault()
    }

    private fun onAuthenticated() {
        lifecycleScope.launch {
            val st = runCatching { JustinCore.authStatus() }.getOrNull()
            loggedIn = true
            currentEmail = st?.email
            topBar.visibility = View.VISIBLE
            switchTab(Tab.HOME)
            homeView.load(force = true)
        }
    }

    private fun openSettings() {
        SettingsDialog.show(
            context = this,
            scope = lifecycleScope,
            email = currentEmail,
            onAddonsRefreshed = {
                homeView.load(force = true)
                discoverView?.resetAndReload()
            },
            onLanguageChanged = {
                intent.putExtra("skipIntro", true)
                recreate()
            },
            onLoggedOut = { showLogin() }
        )
    }

    fun startVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, I18n.current.speechLocale)
            putExtra(RecognizerIntent.EXTRA_PROMPT, I18n.voicePrompt)
        }
        try {
            voiceLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, I18n.voiceNotSupported, Toast.LENGTH_SHORT).show()
            if (loggedIn) switchTab(Tab.SEARCH)
        }
    }
}
