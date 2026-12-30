package vn.justindo.tv.core

import android.content.Context

enum class AppLang(
    val code: String,
    val nativeName: String,
    val speechLocale: String,
    val subIso: String
) {
    VI("vi", "Tiếng Việt", "vi-VN", "vie"),
    EN("en", "English", "en-US", "eng"),
    KO("ko", "한국어", "ko-KR", "kor"),
    JA("ja", "日本語", "ja-JP", "jpn"),
    ZH("zh", "中文", "zh-CN", "zho");

    companion object {
        fun fromCode(raw: String?): AppLang {
            val low = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { low.startsWith(it.code) } ?: VI
        }
    }
}

object I18n {
    private const val PREF_FILE = "justin_prefs"
    private const val PREF_KEY = "app_lang"
    private const val PREF_SUB_KEY = "pref_sub_lang"

    @Volatile
    var current: AppLang = AppLang.VI

    fun init(context: Context): AppLang {
        val code = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getString(PREF_KEY, AppLang.VI.code)
        current = AppLang.fromCode(code)
        return current
    }

    fun set(context: Context, lang: AppLang) {
        current = lang
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEY, lang.code)
            .apply()
    }

    fun getPreferredSubSetting(context: Context): String =
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getString(PREF_SUB_KEY, "auto") ?: "auto"

    fun setPreferredSubSetting(context: Context, code: String) {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_SUB_KEY, code)
            .apply()
    }

    fun effectiveSubIso(context: Context): String {
        val raw = getPreferredSubSetting(context)
        if (raw == "off") return "off"
        if (raw == "auto") return current.subIso
        return AppLang.fromCode(raw).subIso
    }

    fun effectiveSubDisplay(context: Context): String {
        return when (val raw = getPreferredSubSetting(context)) {
            "auto" -> subAutoAppLang(current.nativeName)
            "off" -> subDefaultOff
            else -> AppLang.fromCode(raw).nativeName
        }
    }

    fun nextLanguage(): AppLang {
        val list = AppLang.entries
        return list[(list.indexOf(current) + 1) % list.size]
    }

    private fun pick(vi: String, en: String, ko: String, ja: String, zh: String): String =
        when (current) {
            AppLang.VI -> vi
            AppLang.EN -> en
            AppLang.KO -> ko
            AppLang.JA -> ja
            AppLang.ZH -> zh
        }

    // Navigation & Global
    val tabHome get() = pick("Trang Chủ", "Home", "홈", "ホーム", "首页")
    val tabDiscover get() = pick("Khám Phá", "Discover", "탐색", "見つける", "发现")
    val tabLibrary get() = pick("Thư Viện", "Library", "보관함", "ライブラリ", "媒体库")
    val tabSearch get() = pick("Tìm Kiếm", "Search", "검색", "検索", "搜索")
    val tabSettings get() = pick("⚙ Cài Đặt", "⚙ Settings", "⚙ 설정", "⚙ 設定", "⚙ 设置")
    val pressBackAgainToExit get() = pick("Bấm Quay lại lần nữa để thoát", "Press Back again to exit", "종료하려면 뒤로 버튼을 한 번 더 누르세요", "もう一度戻るを押すと終了します", "再按一次返回键退出")
    val voicePrompt get() = pick("Nói tên phim bạn muốn tìm…", "Speak a movie or series title…", "찾고 싶은 작품 제목을 말하세요…", "検索したい作品名を話してください…", "请说出您想查找的影视名称…")
    val voiceNotSupported get() = pick("Thiết bị không có dịch vụ tìm kiếm giọng nói.", "Voice search is unavailable on this device.", "이 기기에서는 음성 검색을 지원하지 않습니다.", "この端末では音声検索を利用できません。", "此设备不支持语音搜索。")

    // Login
    val loginSubtitle get() = pick(
        "Đăng nhập tài khoản Stremio để đồng bộ Add-on & phút xem trên mọi TV",
        "Sign in with your Stremio account to sync Add-ons & watch progress across TVs",
        "Stremio 계정으로 로그인하여 모든 TV에서 애드온과 시청 기록을 동기화하세요",
        "Stremioアカウントでログインし、すべてのTVでアドオンと視聴履歴を同期します",
        "登录您的 Stremio 账号，在所有电视间同步插件与观看进度"
    )
    val loginEmailHint get() = pick("Email tài khoản Stremio", "Stremio email", "Stremio 이메일", "Stremioメールアドレス", "Stremio 邮箱")
    val loginPassHint get() = pick("Mật khẩu", "Password", "비밀번호", "パスワード", "密码")
    val loginSubmit get() = pick("Đăng nhập Stremio", "Sign in to Stremio", "Stremio 로그인", "Stremioにログイン", "登录 Stremio")
    val loginTip get() = pick(
        "Mẹo TV: Dùng phím OK để mở bàn phím ảo trên từng ô nhập liệu",
        "TV Tip: Press OK to open the on-screen keyboard on any input field",
        "TV 팁: 입력 칸에서 확인(OK)을 누르면 화상 키보드가 열립니다",
        "TVヒント：入力欄で決定(OK)を押すとキーボードが開きます",
        "电视提示：在输入框按确定(OK)键即可打开屏幕键盘"
    )
    val loginEmptyError get() = pick("Vui lòng nhập đầy đủ Email và Mật khẩu.", "Please enter both email and password.", "이메일과 비밀번호를 모두 입력하세요.", "メールアドレスとパスワードを入力してください。", "请输入完整的邮箱和密码。")
    val loginSessionError get() = pick("Không xác thực được phiên đăng nhập.", "Could not verify login session.", "로그인 세션을 확인할 수 없습니다.", "ログインセッションを確認できませんでした。", "无法验证登录会话。")
    val loginFailedError get() = pick("Đăng nhập thất bại. Vui lòng thử lại.", "Sign in failed. Please try again.", "로그인에 실패했습니다. 다시 시도하세요.", "ログインに失敗しました。もう一度お試しください。", "登录失败，请重试。")

    // Home
    val loadingHome get() = pick("Đang tải phim từ Stremio & KKPhim…", "Loading movies & series…", "작품 목록을 불러오는 중…", "作品を読み込み中…", "正在加载影视内容…")
    val retry get() = pick("↻ Thử lại", "↻ Retry", "↻ 다시 시도", "↻ 再試行", "↻ 重试")
    val homeLoadError get() = pick("Không tải được danh sách phim.", "Failed to load home catalog.", "목록을 불러올 수 없습니다.", "ホームを読み込めませんでした。", "无法加载首页片单。")
    fun spotlightKicker(rank: Int) = pick(
        "JUSTIN DO · TOP #$rank THỊNH HÀNH HÔM NAY",
        "JUSTIN DO · TOP #$rank TRENDING TODAY",
        "JUSTIN DO · 오늘의 인기 #$rank",
        "JUSTIN DO · 今日の人気 #$rank",
        "JUSTIN DO · 今日热门 #$rank"
    )
    val quickPlay get() = pick("▶  Phát nhanh", "▶  Quick Play", "▶  빠른 재생", "▶  すぐ再生", "▶  快速播放")
    val details get() = pick("ⓘ  Chi tiết", "ⓘ  Details", "ⓘ  상세 정보", "ⓘ  詳細", "ⓘ  详情")
    val movieType get() = pick("Phim lẻ", "Movie", "영화", "映画", "电影")
    val seriesType get() = pick("Phim bộ", "Series", "시리즈", "シリーズ", "剧集")
    val continueWatching get() = pick("Tiếp tục xem", "Continue Watching", "이어서 시청", "視聴を続ける", "继续观看")
    val top10Movies get() = pick("TOP 10 Phim lẻ tại Việt Nam hôm nay", "TOP 10 Movies Today", "오늘의 TOP 10 영화", "今日のTOP 10 映画", "今日 TOP 10 电影")
    val top10Series get() = pick("TOP 10 Phim bộ tại Việt Nam hôm nay", "TOP 10 Series Today", "오늘의 TOP 10 시리즈", "今日のTOP 10 シリーズ", "今日 TOP 10 剧集")
    val myList get() = pick("Danh sách của tôi", "My List", "내가 찜한 콘텐츠", "マイリスト", "我的片单")

    // Detail
    val addToList get() = pick("+ Danh sách", "+ My List", "+ 찜하기", "+ マイリスト", "+ 加入片单")
    val savedInList get() = pick("✓ Đã lưu", "✓ In My List", "✓ 찜 완료", "✓ 追加済み", "✓ 已收藏")
    val addedToListToast get() = pick("Đã thêm vào Danh sách của tôi", "Added to My List", "내 목록에 추가되었습니다", "マイリストに追加しました", "已添加到我的片单")
    val removedFromListToast get() = pick("Đã xóa khỏi Danh sách của tôi", "Removed from My List", "내 목록에서 삭제되었습니다", "マイリストから削除しました", "已从我的片单移除")
    val reloadStreams get() = pick("↻ Tải lại nguồn", "↻ Reload", "↻ 소스 새로고침", "↻ 再読み込み", "↻ 刷新片源")
    val back get() = pick("← Trở về", "← Back", "← 뒤로", "← 戻る", "← 返回")
    val castPrefix get() = pick("Diễn viên: ", "Cast: ", "출연: ", "出演: ", "主演：")
    fun endsAt(hhmm: String) = pick("Kết thúc lúc $hhmm", "Ends at $hhmm", "$hhmm 종료", "$hhmm 終了", "预计 $hhmm 结束")
    fun seasonLabel(n: Int) = if (n == 0) seasonSpecial else pick("Mùa $n", "Season $n", "시즌 $n", "シーズン$n", "第${n}季")
    fun seasonEpisodesHeader(s: Int, count: Int) = if (s == 0) {
        pick("$seasonSpecial · $count tập", "$seasonSpecial · $count episodes", "$seasonSpecial · ${count}화", "$seasonSpecial・全${count}話", "$seasonSpecial · 共${count}集")
    } else {
        pick("Mùa $s · $count tập", "Season $s · $count episodes", "시즌 $s · ${count}화", "シーズン$s・全${count}話", "第${s}季 · 共${count}集")
    }
    val episodesHeader get() = pick("Danh sách tập", "Episodes", "에피소드", "エピソード", "剧集列表")
    val streamsHeader get() = pick("Nguồn phát", "Streams", "재생 소스", "ストリーム", "播放源")
    val streamsEmpty get() = pick("Chưa có nguồn phát cho tập này.", "No streams found for this title.", "재생 가능한 소스가 없습니다.", "再生ソースが見つかりません。", "暂无可用播放源。")
    val loadingStreamsToast get() = pick("Đang tải nguồn phát, vui lòng đợi giây lát…", "Loading streams, please wait…", "소스를 불러오는 중입니다…", "ソースを読み込み中です…", "正在加载播放源，请稍候…")
    val opening get() = pick("Đang mở…", "Opening…", "여는 중…", "開いています…", "正在打开…")
    val watched get() = pick("Đã xem", "Watched", "시청 완료", "視聴済み", "已观看")
    fun watchingPct(pct: Int) = pick("Đang xem $pct%", "Watching $pct%", "${pct}% 시청 중", "${pct}% 視聴中", "已看 $pct%")
    val missingMovieInfo get() = pick("Thiếu thông tin phim.", "Missing title information.", "작품 정보가 없습니다.", "作品情報が不足しています。", "缺少影视信息。")
    val detailLoadError get() = pick("Không tải được chi tiết phim.", "Failed to load details.", "상세 정보를 불러올 수 없습니다.", "詳細を読み込めませんでした。", "无法加载详情。")
    val playerOpenError get() = pick("Không mở được trình phát.", "Could not open player.", "플레이어를 열 수 없습니다.", "プレーヤーを開けません。", "无法打开播放器。")
    fun episodeShort(ep: Int) = pick("Tập $ep", "Ep $ep", "${ep}화", "第${ep}話", "第${ep}集")
    fun isRedundantEpisodeTitle(ep: Int, title: String, season: Int? = null): Boolean {
        val clean = title.trim()
        if (clean.isEmpty()) return true
        if (clean.equals(episodeShort(ep), ignoreCase = true)) return true
        if (Regex("^0*$ep$").matches(clean)) return true
        if (Regex("^(?:tập|tap)\\s*0*$ep$", RegexOption.IGNORE_CASE).matches(clean)) return true
        if (Regex("^(?:episode|ep\\.?|e)\\s*0*$ep$", RegexOption.IGNORE_CASE).matches(clean)) return true
        if (Regex("^(?:제\\s*)?0*$ep\\s*화$").matches(clean)) return true
        if (Regex("^第?\\s*0*$ep\\s*[話集]$").matches(clean)) return true
        if (season != null) {
            if (Regex(
                    "^(?:s0*$season\\s*[·.\\-:\\s]*e(?:p(?:isode)?)?\\s*0*$ep|season\\s*0*$season\\s*[·.\\-:\\s]*(?:episode|ep\\.?|e)\\s*0*$ep|(?:phần|mùa)\\s*0*$season\\s*[·.\\-:\\s]*(?:tập|tap)\\s*0*$ep)$",
                    RegexOption.IGNORE_CASE
                ).matches(clean)
            ) {
                return true
            }
            if (Regex("^시즌\\s*0*$season\\s*[·.\\-\\s]*0*$ep\\s*화$").matches(clean)) return true
            if (Regex("^S0*$season\\s*[・·.\\-\\s]*第?0*$ep\\s*話$").matches(clean)) return true
            if (Regex("^第0*$season\\s*季\\s*[·.\\-\\s]*第?0*$ep\\s*集$").matches(clean)) return true
        }
        return false
    }

    fun seasonEpFull(s: Int, e: Int, title: String): String {
        val base = pick("Phần $s · Tập $e", "S$s · E$e", "시즌 $s · ${e}화", "S$s・第${e}話", "第${s}季 · 第${e}集")
        val clean = title.trim()
        return if (isRedundantEpisodeTitle(e, clean, s)) base else "$base · $clean"
    }

    // Discover, Library, Search
    val all get() = pick("Tất cả", "All", "전체", "すべて", "全部")
    val discoverEmpty get() = pick("Chưa có phim trong danh mục này.", "No titles in this catalog.", "이 목록에 작품이 없습니다.", "このカタログに作品がありません。", "该分类下暂无内容。")
    val syncCloud get() = pick("↻ Đồng bộ Cloud", "↻ Sync Cloud", "↻ 클라우드 동기화", "↻ クラウド同期", "↻ 同步云端")
    val libraryEmpty get() = pick("Thư viện Stremio của bạn đang trống.", "Your Stremio library is empty.", "Stremio 보관함이 비어 있습니다.", "ライブラリは空です。", "您的 Stremio 媒体库为空。")
    val librarySyncError get() = pick("Không đồng bộ được thư viện từ Cloud.", "Could not sync library from Cloud.", "클라우드 보관함 동기화에 실패했습니다.", "クラウドと同期できませんでした。", "无法从云端同步媒体库。")
    val searchHint get() = pick("Nhập tên phim, diễn viên…", "Search movies, series, cast…", "작품, 배우 검색…", "作品名・俳優を検索…", "输入片名、演员…")
    val searchButton get() = pick("Tìm", "Search", "검색", "検索", "搜索")
    val voiceButton get() = pick("🎤 Giọng nói", "🎤 Voice", "🎤 음성", "🎤 音声", "🎤 语音")
    val searchIdlePrompt get() = pick("Nhập từ khóa hoặc bấm 🎤 Tìm giọng nói", "Type a keyword or press 🎤 Voice Search", "검색어를 입력하거나 🎤 음성 검색을 누르세요", "キーワード入力または 🎤 音声検索を押してください", "输入关键词或按 🎤 语音搜索")
    val searchMovies get() = pick("Phim lẻ", "Movies", "영화", "映画", "电影")
    val searchSeries get() = pick("Phim bộ", "Series", "시리즈", "シリーズ", "剧集")
    fun searchEmpty(q: String) = pick("Không tìm thấy kết quả phù hợp cho \"$q\".", "No results found for \"$q\".", "\"$q\"에 대한 검색 결과가 없습니다.", "「$q」の結果が見つかりません。", "未找到“$q”的相关结果。")
    val searchError get() = pick("Lỗi tìm kiếm.", "Search failed.", "검색 오류.", "検索エラー。", "搜索出错。")

    // Settings & Add-ons
    val settingsTitle get() = pick("Cài đặt Justin TV", "Justin TV Settings", "Justin TV 설정", "Justin TV 設定", "Justin TV 设置")
    fun settingsVersionLine(ver: String) = pick("Phiên bản v$ver · Lõi Rust JNI (0% WebView)", "Version v$ver · Rust JNI Core (0% WebView)", "버전 v$ver · Rust JNI 코어 (WebView 0%)", "バージョン v$ver · Rust JNIコア (WebView 0%)", "版本 v$ver · Rust JNI 内核 (0% WebView)")
    val notLoggedIn get() = pick("Chưa đăng nhập", "Not signed in", "로그인 안 됨", "未ログイン", "未登录")
    fun settingsAccount(email: String?) = pick("Tài khoản: ${email ?: notLoggedIn}", "Account: ${email ?: notLoggedIn}", "계정: ${email ?: notLoggedIn}", "アカウント: ${email ?: notLoggedIn}", "账号：${email ?: notLoggedIn}")
    fun settingsHardware(lowGpu: Boolean) = if (lowGpu) {
        pick(
            "Phần cứng: Ultra-Lite OpenGL ES 2.0 (RGB_565 · Tiết kiệm RAM TV)",
            "Hardware: Ultra-Lite OpenGL ES 2.0 (RGB_565 · TV RAM Saver)",
            "하드웨어: Ultra-Lite OpenGL ES 2.0 (RGB_565 · RAM 절약)",
            "ハードウェア: Ultra-Lite OpenGL ES 2.0 (RGB_565 · 省メモリ)",
            "硬件配置：Ultra-Lite OpenGL ES 2.0 (RGB_565 · 省内存)"
        )
    } else {
        pick(
            "Phần cứng: Full HD OpenGL ES 3.2 (ARGB_8888 · Hiệu ứng mượt)",
            "Hardware: Full HD OpenGL ES 3.2 (ARGB_8888 · Smooth Effects)",
            "하드웨어: Full HD OpenGL ES 3.2 (ARGB_8888 · 부드러운 효과)",
            "ハードウェア: Full HD OpenGL ES 3.2 (ARGB_8888 · 高画質)",
            "硬件配置：Full HD OpenGL ES 3.2 (ARGB_8888 · 流畅特效)"
        )
    }
    val settingsLangSection get() = pick("NGÔN NGỮ GIAO DIỆN", "APP LANGUAGE", "앱 언어", "アプリ言語", "界面语言")
    fun settingsLangRow(name: String) = pick("🌐 Ngôn ngữ: $name  ▸", "🌐 Language: $name  ▸", "🌐 언어: $name  ▸", "🌐 言語: $name  ▸", "🌐 语言：$name  ▸")
    val langPickerTitle get() = pick("Chọn ngôn ngữ giao diện", "Choose App Language", "앱 언어 선택", "表示言語を選択", "选择界面语言")
    val subPickerTitle get() = pick("Chọn phụ đề mặc định", "Default Subtitle Language", "기본 자막 언어 선택", "デフォルト字幕言語", "选择默认字幕语言")
    fun subDefaultRow(name: String) = pick("💬 Phụ đề mặc định: $name  ▸", "💬 Default Subtitles: $name  ▸", "💬 기본 자막: $name  ▸", "💬 既定の字幕: $name  ▸", "💬 默认字幕：$name  ▸")
    fun subAutoAppLang(appName: String) = pick("Theo ngôn ngữ app ($appName)", "Match App ($appName)", "앱 언어와 동일 ($appName)", "アプリに合わせる ($appName)", "跟随界面语言 ($appName)")
    val subDefaultOff get() = pick("Tắt mặc định", "Off by default", "기본 끄기", "デフォルトでオフ", "默认关闭")
    val subPreviewSample get() = pick("Xem thử: \"Phụ đề hiển thị sắc nét như rạp chiếu phim\"", "Preview: \"Crystal-clear cinema subtitles\"", "미리보기: \"영화관처럼 선명한 자막\"", "プレビュー：「映画館のように鮮明な字幕」", "预览：“影院级清晰字幕显示效果”")
    val allProviders get() = pick("Tất cả", "All", "전체", "すべて", "全部")
    val streamSubReadyTag get() = pick("✓ Sub Việt sẵn", "✓ Sub Ready", "✓ 자막 내장", "✓ 字幕対応", "✓ 内置字幕")
    fun aiTranslateSubBtn(langName: String) = pick("✨ AI Dịch sub chuẩn nhịp (0ms) → $langName", "✨ AI Sync Translate Sub → $langName", "✨ AI 정밀 자막 번역 (0ms) → $langName", "✨ AI 同期字幕翻訳 (0ms) → $langName", "✨ AI 零延迟翻译字幕 → $langName")
    fun liveAiSubToggle(langName: String, active: Boolean) = if (active) {
        pick(
            "✨ AI Dịch trực tiếp → $langName (0ms): ĐANG BẬT",
            "✨ Live AI Translate → $langName (0ms): ON",
            "✨ 실시간 AI 번역 → $langName (0ms): 켜짐",
            "✨ リアルタイムAI翻訳 → $langName (0ms): オン",
            "✨ AI 实时翻译 → $langName (0ms)：已开启"
        )
    } else {
        pick(
            "✨ AI Dịch trực tiếp → $langName (0ms): TẮT",
            "✨ Live AI Translate → $langName (0ms): OFF",
            "✨ 실시간 AI 번역 → $langName (0ms): 꺼짐",
            "✨ リアルタイムAI翻訳 → $langName (0ms): オフ",
            "✨ AI 实时翻译 → $langName (0ms)：已关闭"
        )
    }
    fun liveAiSubActiveToast(langName: String) = pick(
        "✨ Đang bật AI dịch trực tiếp sang $langName (0ms)",
        "✨ Live AI subtitles active → $langName (0ms)",
        "✨ 실시간 AI 자막 번역 중 → $langName (0ms)",
        "✨ リアルタイムAI字幕翻訳中 → $langName (0ms)",
        "✨ 已开启 AI 实时翻译字幕 → $langName (0ms)"
    )
    val liveAiSubOffToast get() = pick(
        "Đã tắt AI dịch trực tiếp phụ đề",
        "Live AI subtitle translation off",
        "실시간 AI 자막 번역 꺼짐",
        "リアルタイムAI字幕翻訳オフ",
        "已关闭 AI 实时字幕翻译"
    )
    val aiTranslatingSub get() = pick("Đang dịch phụ đề chuẩn nhịp 0ms…", "Translating zero-delay subtitles…", "0ms 정밀 자막 번역 중…", "0ms 同期字幕を翻訳中…", "正在翻译零延迟字幕…")
    val aiTranslatedReady get() = pick("✓ Đã nạp phụ đề chuẩn 0ms!", "✓ Synced subtitle loaded!", "✓ 0ms 번역 자막 적용 완료!", "✓ 同期字幕を読み込みました！", "✓ 零延迟字幕加载成功！")
    val hashMatchedToast get() = pick("✓ Đã khớp phụ đề chuẩn 100% (0ms)", "✓ Exact 0ms subtitle matched!", "✓ 100% 정밀 싱크 자막 일치!", "✓ 100% 完全一致字幕を適用！", "✓ 已匹配 100% 精准零延迟字幕！")
    val settingsSubSection get() = pick("HIỂN THỊ PHỤ ĐỀ", "SUBTITLE APPEARANCE", "자막 표시 설정", "字幕表示設定", "字幕外观设置")
    fun subSizeName(pct: Int): String = when (pct) {
        70 -> pick("Rất nhỏ (70%)", "Tiny (70%)", "매우 작게 (70%)", "極小 (70%)", "极小 (70%)")
        85 -> pick("Nhỏ (85%)", "Small (85%)", "작게 (85%)", "小 (85%)", "小 (85%)")
        115 -> pick("Hơi lớn (115%)", "Medium-Large (115%)", "약간 크게 (115%)", "やや大 (115%)", "稍大 (115%)")
        125, 130 -> pick("Lớn ($pct%)", "Large ($pct%)", "크게 ($pct%)", "大 ($pct%)", "大 ($pct%)")
        150 -> pick("Rất lớn (150%)", "Extra Large (150%)", "아주 크게 (150%)", "特大 (150%)", "超大 (150%)")
        175 -> pick("Cực lớn (175%)", "Huge (175%)", "초대형 (175%)", "最大 (175%)", "巨大 (175%)")
        else -> pick("Vừa ($pct%)", "Medium ($pct%)", "보통 ($pct%)", "標準 ($pct%)", "标准 ($pct%)")
    }
    fun subSizeRow(pct: Int): String {
        val tag = subSizeName(pct)
        return pick("Cỡ chữ phụ đề: $tag", "Subtitle Size: $tag", "자막 크기: $tag", "字幕サイズ: $tag", "字幕大小：$tag")
    }
    fun subColorName(hex: String): String = when (hex.uppercase()) {
        "#FFD54F" -> pick("Vàng đậm", "Amber Gold", "진한 노랑", "ゴールド", "琥珀黄")
        "#FFEE58" -> pick("Vàng chanh", "Bright Yellow", "밝은 노랑", "イエロー", "亮黄色")
        "#80DEEA" -> pick("Xanh ngọc", "Cyan", "시안", "シアン", "青色")
        "#A5D6A7" -> pick("Xanh lá dịu", "Soft Green", "연한 초록", "ソフトグリーン", "柔和绿")
        "#D6DCE5" -> pick("Xám bạc", "Silver Gray", "실버 그레이", "シルバーグレー", "银灰色")
        "#FFE082" -> pick("Vàng kem", "Warm Cream", "따뜻한 크림", "クリームイエロー", "暖米黄")
        else -> pick("Trắng", "White", "흰색", "白", "白色")
    }
    fun subColorRow(hex: String): String {
        val cname = subColorName(hex)
        return pick("Màu chữ phụ đề: $cname", "Subtitle Color: $cname", "자막 색상: $cname", "字幕カラー: $cname", "字幕颜色：$cname")
    }
    fun subModeName(mode: String): String = when (mode) {
        "box" -> pick("Hộp nền đen mờ", "Dark Box", "어두운 배경 박스", "黒背景ボックス", "半透明黑底框")
        "shadow" -> pick("Đổ bóng nhẹ", "Drop Shadow", "그림자", "ドロップシャドウ", "轻微阴影")
        else -> pick("Viền đen sắc nét", "Crisp Outline", "선명한 외곽선", "くっきり縁取り", "清晰黑描边")
    }
    fun subModeRow(mode: String): String {
        val mname = subModeName(mode)
        return pick("Kiểu nền phụ đề: $mname", "Subtitle Style: $mname", "자막 배경: $mname", "字幕スタイル: $mname", "字幕背景：$mname")
    }
    fun subOffsetName(off: Int): String = when {
        off <= 0 -> pick("Sát mép (0%)", "Edge (0%)", "바닥 밀착 (0%)", "最下部 (0%)", "贴边 (0%)")
        off <= 4 -> pick("Rất thấp ($off%)", "Very Low ($off%)", "매우 낮게 ($off%)", "かなり低め ($off%)", "极低 ($off%)")
        off <= 7 -> pick("Thấp ($off%)", "Low ($off%)", "낮게 ($off%)", "低め ($off%)", "靠下 ($off%)")
        off <= 13 -> pick("Vừa ($off%)", "Medium ($off%)", "중간 ($off%)", "中央寄り ($off%)", "适中 ($off%)")
        off <= 20 -> pick("Cao ($off%)", "High ($off%)", "높게 ($off%)", "高め ($off%)", "靠上 ($off%)")
        else -> pick("Rất cao ($off%)", "Very High ($off%)", "매우 높게 ($off%)", "かなり高め ($off%)", "极高 ($off%)")
    }
    fun subOffsetRow(off: Int): String {
        val oname = subOffsetName(off)
        return pick("Độ cao phụ đề: $oname", "Subtitle Height: $oname", "자막 높이: $oname", "字幕の高さ: $oname", "字幕高度：$oname")
    }
    val settingsSysSection get() = pick("HỆ THỐNG & ADD-ON", "SYSTEM & ADD-ONS", "시스템 및 애드온", "システムとアドオン", "系统与插件")
    val settingsCinemaSection get() = pick("TRÌNH PHÁT & RẠP CHIẾU", "PLAYER & CINEMA", "플레이어 및 시네마", "プレーヤーとシネマ", "播放器与影院")
    val tvChannelTitle get() = pick("Justin TV · TOP 10 Hôm Nay", "Justin TV · TOP 10 Today", "Justin TV · 오늘의 TOP 10", "Justin TV · 今日のTOP 10", "Justin TV · 今日 TOP 10")
    fun autoSkipRow(mode: String): String {
        val tag = when (mode) {
            "intro" -> pick("Bỏ qua Intro", "Skip Intro", "오프닝 건너뛰기", "イントロ自動スキップ", "自动跳过片头")
            "all" -> pick("Intro + Credit", "Intro + Credits", "오프닝 + 엔딩", "イントロ＋クレジット", "跳过片头与片尾")
            else -> pick("Tắt (Hiện nút bấm)", "Off (Show button)", "끄기 (버튼 표시)", "オフ（ボタン表示）", "关闭（显示按钮）")
        }
        return pick("⏭ Tự động bỏ qua Intro: $tag", "⏭ Auto Skip Intro: $tag", "⏭ 자동 오프닝 스킵: $tag", "⏭ 自動イントロスキップ: $tag", "⏭ 自动跳过片头：$tag")
    }
    fun autoFrameRateRow(on: Boolean) = if (on) {
        pick("✓ Khớp tần số quét rạp (24Hz): BẬT", "✓ Cinema Auto Frame-Rate (24Hz): ON", "✓ 시네마 프레임레이트 매칭 (24Hz): 켜짐", "✓ シネマフレームレート自動一致 (24Hz): オン", "✓ 影院帧率自适应 (24Hz)：开启")
    } else {
        pick("Khớp tần số quét rạp (24Hz): TẮT", "Cinema Auto Frame-Rate (24Hz): OFF", "시네마 프레임레이트 매칭 (24Hz): 꺼짐", "シネマフレームレート自動一致 (24Hz): オフ", "影院帧率自适应 (24Hz)：关闭")
    }
    fun hdmiPassthroughRow(on: Boolean) = if (on) {
        pick("✓ Xuất âm thanh vòm HDMI (Passthrough): BẬT", "✓ HDMI Surround Passthrough: ON", "✓ HDMI 서라운드 패스스루: 켜짐", "✓ HDMI サラウンドパススルー: オン", "✓ HDMI 环绕声源码透传：开启")
    } else {
        pick("Xuất âm thanh vòm HDMI (Passthrough): TẮT", "HDMI Surround Passthrough: OFF", "HDMI 서라운드 패스스루: 꺼짐", "HDMI サラウンドパススルー: オフ", "HDMI 环绕声源码透传：关闭")
    }
    val manageAddonsBtn get() = pick("🧩 Quản lý Add-on (Cài / Gỡ trên TV)", "🧩 Manage Add-ons (Install / Remove)", "🧩 애드온 관리 (설치 / 제거)", "🧩 アドオン管理 (追加 / 削除)", "🧩 插件管理 (安装 / 卸载)")
    val iphoneRemoteRow get() = pick("📱 Điều khiển từ iPhone (Mã QR)", "📱 iPhone Remote (QR Code)", "📱 iPhone 리모컨 (QR 코드)", "📱 iPhone リモコン (QRコード)", "📱 iPhone 遥控器 (二维码)")
    val iphoneRemoteTitle get() = pick("Điều khiển TV bằng iPhone", "iPhone TV Remote", "iPhone TV 리모컨", "iPhone TVリモコン", "iPhone 电视遥控器")
    val iphoneRemoteHint get() = pick(
        "Mở Camera iPhone quét mã QR bên dưới (chung Wi-Fi), rồi bấm Chia sẻ → Thêm vào Màn hình chính:",
        "Scan this QR code with your iPhone Camera on the same Wi-Fi, then tap Share → Add to Home Screen:",
        "같은 Wi-Fi에서 iPhone 카메라로 QR 코드를 스캔한 뒤 공유 → 홈 화면에 추가를 누르세요:",
        "同じWi-FiでiPhoneのカメラでQRコードを読み取り、共有 → ホーム画面に追加をタップしてください:",
        "在同一 Wi-Fi 下用 iPhone 相机扫描下方二维码，然后点击分享 → 添加到主屏幕："
    )
    fun adBlockRow(on: Boolean) = if (on) {
        pick("✓ Tự động cắt quảng cáo HLS (.m3u8): BẬT", "✓ HLS Ad-Blocker (.m3u8): ON", "✓ HLS 광고 차단 (.m3u8): 켜짐", "✓ HLS 広告ブロック (.m3u8): オン", "✓ HLS 广告拦截 (.m3u8)：开启")
    } else {
        pick("Tự động cắt quảng cáo HLS (.m3u8): TẮT", "HLS Ad-Blocker (.m3u8): OFF", "HLS 광고 차단 (.m3u8): 꺼짐", "HLS 広告ブロック (.m3u8): オフ", "HLS 广告拦截 (.m3u8)：关闭")
    }
    fun introRow(on: Boolean) = if (on) {
        pick("✓ Hiệu ứng Intro 38 Dãy Đèn: BẬT", "✓ 38-Ribbon Cinema Intro: ON", "✓ 38 라이트 리본 인트로: 켜짐", "✓ 38本ライトリボンイントロ: オン", "✓ 38道光带影院片头：开启")
    } else {
        pick("Hiệu ứng Intro 38 Dãy Đèn: TẮT", "38-Ribbon Cinema Intro: OFF", "38 라이트 리본 인트로: 꺼짐", "38本ライトリボンイントロ: オフ", "38道光带影院片头：关闭")
    }
    val syncAddonsBtn get() = pick("↻ Đồng bộ lại Add-on từ Stremio Cloud", "↻ Sync Add-ons from Stremio Cloud", "↻ Stremio 클라우드에서 애드온 동기화", "↻ Stremioクラウドからアドオン同期", "↻ 从 Stremio 云端同步插件")
    val syncingAddons get() = pick("Đang đồng bộ Add-on…", "Syncing Add-ons…", "애드온 동기화 중…", "アドオンを同期中…", "正在同步插件…")
    fun syncedAddonsToast(count: Int) = pick("Đã đồng bộ $count Add-on từ Stremio Cloud", "Synced $count Add-ons from Stremio Cloud", "Stremio 클라우드에서 애드온 ${count}개 동기화 완료", "Stremioクラウドから${count}件のアドオンを同期しました", "已从 Stremio 云端同步 $count 个插件")
    val addonSyncError get() = pick("Lỗi đồng bộ Add-on", "Add-on sync failed", "애드온 동기화 실패", "アドオンの同期に失敗しました", "同步插件失败")
    val logoutBtn get() = pick("Đăng xuất tài khoản", "Sign Out", "로그아웃", "ログアウト", "退出登录")
    val close get() = pick("Đóng", "Close", "닫기", "閉じる", "关闭")

    // AddonsDialog
    val addonsTitle get() = pick("Quản lý Add-on Stremio Cloud", "Stremio Cloud Add-ons", "Stremio 클라우드 애드온 관리", "Stremio クラウド アドオン管理", "Stremio 云端插件管理")
    val addonsUrlHint get() = pick("Dán link manifest.json hoặc stremio://…", "Paste manifest.json or stremio:// URL…", "manifest.json 또는 stremio:// 링크 붙여넣기…", "manifest.json または stremio:// URL を入力…", "粘贴 manifest.json 或 stremio:// 链接…")
    val addonsInstallBtn get() = pick("+ Cài", "+ Install", "+ 설치", "+ 追加", "+ 安装")
    val addonsPresetsLabel get() = pick("Cài nhanh Add-on đề xuất (1 bấm):", "Quick Install Recommended (1-click):", "추천 애드온 빠른 설치:", "おすすめアドオン（ワンクリック追加）:", "一键快速安装推荐插件：")
    val addonsInstalledLabel get() = pick("Danh sách Add-on đang cài trên tài khoản:", "Installed Add-ons on your account:", "계정에 설치된 애드온 목록:", "アカウントにインストール済みのアドオン:", "账号已安装的插件列表：")
    val addonsEmpty get() = pick("Chưa có Add-on nào trên tài khoản.", "No Add-ons installed yet.", "설치된 애드온이 없습니다.", "インストール済みのアドオンはありません。", "账号暂未安装任何插件。")
    val addonsDefaultTag get() = pick("Mặc định", "Core", "기본", "標準", "默认")
    val addonsRemoveBtn get() = pick("Gỡ", "Remove", "삭제", "削除", "卸载")
    val addonsCoreWarn get() = pick("Cinemeta là Add-on lõi không nên gỡ.", "Cinemeta is a core Add-on and should stay enabled.", "Cinemeta는 핵심 애드온이므로 삭제할 수 없습니다.", "Cinemetaはコアアドオンのため削除できません。", "Cinemeta 为核心插件，不建议卸载。")
    fun addonsRemovedToast(name: String) = pick("Đã gỡ $name", "Removed $name", "$name 삭제됨", "$name を削除しました", "已卸载 $name")
    fun addonsInstalledToast(count: Int) = pick("Đã cài Add-on thành công ($count Add-on)", "Add-on installed ($count total)", "애드온 설치 완료 (총 ${count}개)", "アドオンを追加しました（合計${count}件）", "插件安装成功（共 $count 个）")
    val addonsLoadError get() = pick("Không tải được danh sách Add-on", "Failed to load Add-ons", "애드온 목록을 불러올 수 없습니다", "アドオン一覧を読み込めませんでした", "无法加载插件列表")

    // Player & Controls
    val skipIntro get() = pick("Bỏ qua giới thiệu", "Skip Intro", "오프닝 건너뛰기", "イントロをスキップ", "跳过片头")
    val skipRecap get() = pick("Bỏ qua tóm tắt", "Skip Recap", "줄거리 건너뛰기", "あらすじをスキップ", "跳过前情")
    val skipCredits get() = pick("Bỏ qua danh đề", "Skip Credits", "엔딩 건너뛰기", "クレジットをスキップ", "跳过片尾")
    val upNextHeading get() = pick("Tập tiếp theo", "Up Next", "다음 화", "次のエピソード", "下一集")
    val upNextPlayNow get() = pick("Phát ngay", "Play Now", "바로 재생", "すぐ再生", "立即播放")
    val upNextKeepCredits get() = pick("Xem credit", "Watch Credits", "크레딧 보기", "クレジットを見る", "观看片尾")
    fun playerEndsAt(time: String) = pick(" · Kết thúc lúc $time", " · Ends at $time", " · $time 종료", " · $time 終了", " · 预计 $time 结束")
    val panelSubtitles get() = pick("Phụ đề", "Subtitles", "자막", "字幕", "字幕")
    val panelAudio get() = pick("Âm thanh", "Audio", "오디오", "音声", "音轨")
    val panelSpeed get() = pick("Tốc độ phát", "Playback Speed", "재생 속도", "再生速度", "播放速度")
    val panelPictureSound get() = pick("Hình ảnh & Âm thanh", "Picture & Sound", "화면 및 음향", "映像と音声", "画面与音效")
    val panelStats get() = pick("Thông số phát", "Stream Stats", "재생 정보", "再生統計", "播放信息")
    val panelEpisodes get() = pick("Danh sách tập", "Episodes", "에피소드 목록", "エピソード一覧", "剧集列表")
    fun panelEpisodesWithSource(src: String) = pick("Chọn tập · $src", "Episodes · $src", "에피소드 · $src", "エピソード · $src", "选集 · $src")
    val panelSelectSeason get() = pick("Chọn mùa phim", "Select Season", "시즌 선택", "シーズン選択", "选择季度")
    val subDelayHeading get() = pick("Chỉnh lệch phụ đề", "Subtitle Sync", "자막 싱크 조절", "字幕タイミング調整", "字幕同步微调")
    val subAutoSyncBtn get() = pick("⚡ Tự động đồng bộ phụ đề", "⚡ Auto-sync subtitles", "⚡ 자막 자동 싱크", "⚡ 字幕を自動同期", "⚡ 自动同步字幕")
    val subAutoSyncRunning get() = pick("⏳ Đang phân tích và tự đồng bộ phụ đề…", "⏳ Analyzing & auto-syncing subtitles…", "⏳ 자막 자동 싱크 분석 중…", "⏳ 字幕の自動同期を解析中…", "⏳ 正在分析并自动同步字幕…")
    val subAutoSyncEmbedded get() = pick("Phụ đề nhúng trong video đã khớp sẵn 0ms", "Embedded subtitles are already synced (0ms)", "내장 자막은 이미 동기화되어 있습니다 (0ms)", "内蔵字幕はすでに同期済みです (0ms)", "内置字幕已精准同步 (0ms)")
    fun subAutoSyncOk(delaySec: Double, speedAdjusted: Boolean): String {
        val sign = "%+.2f s".format(delaySec)
        return if (speedAdjusted) {
            pick("✓ Đã đồng bộ: $sign (chỉnh FPS)", "✓ Synced: $sign (FPS adjusted)", "✓ 싱크 완료: $sign (FPS 보정)", "✓ 同期完了: $sign (FPS補正)", "✓ 已同步：$sign（已校准FPS）")
        } else {
            pick("✓ Đã đồng bộ: $sign", "✓ Synced: $sign", "✓ 싱크 완료: $sign", "✓ 同期完了: $sign", "✓ 已同步：$sign")
        }
    }
    val subAutoSyncUnsure get() = pick("Chưa tìm được độ lệch chắc chắn — hãy chỉnh tay", "Could not find a confident offset — adjust manually", "정확한 싱크를 찾지 못했습니다 — 수동 조절하세요", "確実なズレを検出できませんでした — 手動で調整してください", "未找到可靠偏移量 — 请手动微调")
    val subAutoSyncNoRef get() = pick("Chưa có phụ đề tham chiếu để tự đồng bộ", "No reference subtitle available for auto-sync", "자동 싱크용 참조 자막이 없습니다", "自動同期用の参照字幕がありません", "暂无可用于自动同步的参考字幕")
    val subAutoSyncFailed get() = pick("Tự động đồng bộ phụ đề thất bại", "Subtitle auto-sync failed", "자막 자동 싱크 실패", "字幕の自動同期に失敗しました", "字幕自动同步失败")
    val subShiftEarly1s get() = pick("-1.0 s (Sớm hơn 1 giây)", "-1.0 s (Earlier)", "-1.0초 (빠르게)", "-1.0秒 (早く)", "-1.0 秒（提前）")
    val subShiftEarly25 get() = pick("-0.25 s (Sớm hơn 0.25 giây)", "-0.25 s (Earlier)", "-0.25초 (빠르게)", "-0.25秒 (早く)", "-0.25 秒（提前）")
    val subShiftReset get() = pick("Đặt lại 0 s", "Reset 0 s", "0초로 초기화", "0秒にリセット", "重置 0 秒")
    val subShiftLate25 get() = pick("+0.25 s (Trễ hơn 0.25 giây)", "+0.25 s (Later)", "+0.25초 (느리게)", "+0.25秒 (遅く)", "+0.25 秒（延后）")
    val subShiftLate1s get() = pick("+1.0 s (Trễ hơn 1 giây)", "+1.0 s (Later)", "+1.0초 (느리게)", "+1.0秒 (遅く)", "+1.0 秒（延后）")
    val subListHeading get() = pick("Danh sách phụ đề", "Subtitle Tracks", "자막 목록", "字幕トラック", "字幕列表")
    val subOff get() = pick("Tắt", "Off", "끄기", "オフ", "关闭")
    val subEmbeddedTag get() = pick(" · Sẵn trong phim", " · Embedded", " · 내장 자막", " · 内蔵字幕", " · 内置字幕")
    val subExternalTag get() = pick(" · Rời", " · Add-on", " · 외부 자막", " · 外部字幕", " · 外挂字幕")
    val speedNormal get() = pick("Bình thường", "Normal", "보통", "標準", "正常")
    val aspectHeading get() = pick("Khung hình", "Aspect Ratio", "화면 비율", "画面比率", "画面比例")
    val aspectFit get() = pick("Vừa màn hình", "Fit Screen", "화면에 맞춤", "画面に合わせる", "适应屏幕")
    val aspectZoom get() = pick("Cắt đầy (Zoom)", "Zoom Fill", "확대 채우기", "ズーム", "裁剪铺满")
    val aspectFill get() = pick("Kéo giãn", "Stretch", "화면 늘리기", "引き伸ばし", "拉伸铺满")
    val zoomHeading get() = pick("Phóng to", "Picture Zoom", "화면 확대", "拡大", "画面缩放")
    val zoomOff get() = pick("Tắt", "Off", "끄기", "オフ", "关闭")
    val zoomRemoveBars get() = pick("Xóa viền đen", "Remove Black Bars", "레터박스 제거", "黒帯を削除", "去除黑边")
    val audioHeading get() = pick("Âm thanh", "Sound Mode", "사운드 모드", "サウンドモード", "音效模式")
    val soundNormal get() = pick("Bình thường", "Normal", "일반", "標準", "标准")
    val soundDialogue get() = pick("Tăng lời thoại", "Dialogue Boost", "대사 선명", "セリフ強調", "人声增强")
    val soundNight get() = pick("Chế độ ban đêm", "Night Mode", "야간 모드", "ナイトモード", "夜间模式")
    val noOtherAudio get() = pick("Không có kênh âm thanh khác", "No other audio tracks", "다른 오디오 트랙이 없습니다", "他の音声トラックはありません", "没有其他音轨")
    val unsupportedTag get() = pick(" · không hỗ trợ", " · unsupported", " · 지원되지 않음", " · 非対応", " · 不支持")
    val seasonSpecial get() = pick("Ngoại truyện", "Specials", "스페셜", "スペシャル", "特别篇")
    fun changeSeasonRow(label: String, total: Int) = pick(
        "Đổi mùa phim ($label / $total mùa) ▸",
        "Change Season ($label / $total) ▸",
        "시즌 변경 ($label / $total) ▸",
        "シーズン変更 ($label / $total) ▸",
        "切换季度 ($label / $total) ▸"
    )
    fun seasonCountLabel(s: Int, count: Int) = if (s == 0) {
        pick("Ngoại truyện ($count tập)", "Specials ($count eps)", "스페셜 (${count}화)", "スペシャル (${count}話)", "特别篇 ($count 集)")
    } else {
        pick("Mùa $s ($count tập)", "Season $s ($count eps)", "시즌 $s (${count}화)", "シーズン$s (${count}話)", "第${s}季 ($count 集)")
    }
    val statsFrame get() = pick("Khung hình", "Resolution", "해상도", "解像度", "分辨率")
    val statsVideo get() = pick("Hình ảnh", "Video", "비디오", "映像", "视频")
    val statsAudio get() = pick("Âm thanh", "Audio", "오디오", "音声", "音频")
    val statsBitrate get() = pick("Tốc độ bit", "Bitrate", "비트레이트", "ビットレート", "码率")
    fun statsBuffered(sec: Float) = pick("Đã đệm  %.0f giây".format(sec), "Buffered  %.0f s".format(sec), "버퍼  %.0f초".format(sec), "バッファ  %.0f秒".format(sec), "已缓冲  %.0f 秒".format(sec))

    // Torrent & Errors
    val torrentConnecting get() = pick("Đang kết nối nguồn phát…", "Connecting to peers…", "피어 연결 중…", "ピアに接続中…", "正在连接节点…")
    fun torrentPeers(peers: Int, rateMb: Double, weak: Boolean): String {
        val base = pick(
            "$peers nguồn chia sẻ · ${"%.1f".format(rateMb)} MB/s",
            "$peers peers · ${"%.1f".format(rateMb)} MB/s",
            "피어 ${peers}개 · ${"%.1f".format(rateMb)} MB/s",
            "${peers} ピア · ${"%.1f".format(rateMb)} MB/s",
            "$peers 个节点 · ${"%.1f".format(rateMb)} MB/s"
        )
        return if (weak) {
            base + pick(" (nguồn yếu — bấm Quay lại đổi nguồn nhanh hơn)", " (slow — press Back for faster stream)", " (느림 — 뒤로 눌러 다른 소스 선택)", " (低速 — 戻るで別ソースへ)", "（较慢 — 按返回换更快片源）")
        } else {
            base
        }
    }
    val torrentNoSeeders get() = pick("Nguồn này hiện không có người chia sẻ. Bấm Quay lại để chọn nguồn khác.", "No seeders available. Press Back to pick another stream.", "시더가 없습니다. 뒤로 키를 눌러 다른 소스를 선택하세요.", "シードがありません。戻る で別のソースを選択してください。", "当前资源无做种节点，请按返回选择其他片源。")
    fun torrentLowStorage(mb: Long) = pick("Bộ nhớ trống không đủ tải nguồn này ($mb MB). Hãy chọn 1080p nhẹ hơn.", "Insufficient free storage ($mb MB). Pick a smaller 1080p stream.", "저장 공간이 부족합니다 ($mb MB). 더 작은 소스를 선택하세요.", "空き容量が不足しています ($mb MB)。軽いソースを選択してください。", "设备存储空间不足（$mb MB），请选择更小的片源。")
    val torrentInitError get() = pick("Không thể khởi động luồng tải này.", "Could not start torrent stream.", "토렌트 스트림을 시작할 수 없습니다.", "トレントを開始できませんでした。", "无法启动该种子流。")
    val torrentOpenError get() = pick("Không thể mở luồng phát này.", "Could not open stream.", "스트림을 열 수 없습니다.", "ストリームを開けません。", "无法打开该播放流。")

    // v3.5.0: Offline ML Kit, Context Menu, Trailer, Similar & OTA
    val offlineAiSubTitle get() = pick("Dịch phụ đề AI Offline (ML Kit)", "Offline AI Subtitles (ML Kit)", "오프라인 AI 자막 (ML Kit)", "オフラインAI字幕 (ML Kit)", "离线 AI 字幕 (ML Kit)")
    fun offlineAiSubRow(on: Boolean) = if (on) {
        pick("$offlineAiSubTitle: BẬT", "$offlineAiSubTitle: ON", "$offlineAiSubTitle: 켜짐", "$offlineAiSubTitle: ON", "$offlineAiSubTitle: 开启")
    } else {
        pick("$offlineAiSubTitle: TẮT", "$offlineAiSubTitle: OFF", "$offlineAiSubTitle: 꺼짐", "$offlineAiSubTitle: OFF", "$offlineAiSubTitle: 关闭")
    }
    val offlineAiSubClearBtn get() = pick("🗑 Xóa gói dịch Offline (giải phóng bộ nhớ)", "🗑 Clear Offline AI Models", "🗑 오프라인 번역 모델 삭제", "🗑 オフライン翻訳モデルを削除", "🗑 清理离线翻译模型")
    fun offlineAiSubClearedToast(count: Int) = if (count > 0) {
        pick("Đã xóa $count gói dịch Offline", "Cleared $count offline model(s)", "오프라인 모델 ${count}개 삭제됨", "オフラインモデル${count}件を削除しました", "已清理 $count 个离线模型")
    } else {
        pick("Chưa có gói dịch Offline nào trên máy", "No offline models stored", "저장된 오프라인 모델이 없습니다", "保存済みのモデルはありません", "本地暂无已下载的离线模型")
    }
    val offlineAiSubDesc get() = pick("Tải gói dịch trên máy để dịch <20ms không tốn mạng (tốn ~30 MB bộ nhớ)", "Translate cues locally in <20ms after one-time ~30 MB model download", "기기 내 번역 모델을 사용해 <20ms로 즉시 번역 (약 30MB 필요)", "端末内モデルで<20ms即時翻訳（約30MB使用）", "本地离线即时翻译 <20ms（需约 30MB 模型空间）")
    val actionMenuPlay get() = pick("▶ Phát ngay", "▶ Play Now", "▶ 바로 재생", "▶ すぐ再生", "▶ 立即播放")
    val actionMenuDetail get() = pick("ℹ Chi tiết phim", "ℹ View Details", "ℹ 상세 정보", "ℹ 詳細を見る", "ℹ 查看详情")
    val actionMenuDismissCw get() = pick("✕ Xóa khỏi Tiếp tục xem", "✕ Remove from Continue Watching", "✕ 이어보기에서 제거", "✕ 視聴中から削除", "✕ 从继续观看移除")
    val actionMenuMarkWatched get() = pick("✓ Đánh dấu đã xem xong", "✓ Mark as Watched", "✓ 시청 완료 표시", "✓ 視聴済みにする", "✓ 标记为已看完")
    fun actionMenuToggleLibrary(inLib: Boolean) = if (inLib) {
        pick("− Xóa khỏi Danh sách", "− Remove from My List", "− 내 목록에서 제거", "− マイリストから削除", "− 从我的片单移除")
    } else {
        pick("+ Thêm vào Danh sách", "+ Add to My List", "+ 내 목록에 추가", "+ マイリストに追加", "+ 添加到我的片单")
    }
    val trailerButton get() = pick("🎬 Trailer", "🎬 Trailer", "🎬 예고편", "🎬 予告編", "🎬 预告片")
    val trailerUnavailable get() = pick("Không tìm thấy ứng dụng xem Trailer", "No app available to open Trailer", "예고편을 재생할 앱이 없습니다", "予告編を開くアプリがありません", "未找到可播放预告片的应用")
    val similarHeading get() = pick("Có thể bạn cũng thích", "More Like This", "비슷한 추천 콘텐츠", "こちらもおすすめ", "猜你喜欢")
    val otaCheckTitle get() = pick("Kiểm tra cập nhật (OTA)", "Check for Updates (OTA)", "업데이트 확인 (OTA)", "アップデート確認 (OTA)", "检查更新 (OTA)")
    val otaCheckDesc get() = pick("Kiểm tra bản phát hành Justin TV mới nhất trên GitHub", "Check latest Justin TV release on GitHub", "GitHub에서 최신 Justin TV 버전 확인", "GitHubで最新バージョンを確認", "从 GitHub 检查 Justin TV 最新版本")
    val otaChecking get() = pick("Đang kiểm tra bản cập nhật…", "Checking for updates…", "업데이트 확인 중…", "アップデート確認中…", "正在检查更新…")
    fun otaUpToDate(ver: String) = pick("Bạn đang dùng bản mới nhất (v$ver)", "You are on the latest version (v$ver)", "최신 버전 사용 중 (v$ver)", "最新バージョンです (v$ver)", "当前已是最新版本 (v$ver)")
    val otaError get() = pick("Không thể kiểm tra cập nhật lúc này", "Unable to check updates right now", "지금은 업데이트를 확인할 수 없습니다", "現在アップデートを確認できません", "暂时无法检查更新")
    fun otaPromptTitle(ver: String) = pick("Có bản cập nhật mới v$ver", "New Update Available: v$ver", "새 업데이트 v$ver", "新しいアップデート v$ver", "发现新版本 v$ver")
    val otaDownloadInstall get() = pick("Tải & Cài đặt ngay", "Download & Install", "다운로드 및 설치", "ダウンロードしてインストール", "立即下载并安装")
    val otaLater get() = pick("Để sau", "Later", "나중에", "後で", "稍后")
    val otaDownloading get() = pick("Đang tải bản cập nhật…", "Downloading update…", "업데이트 다운로드 중…", "アップデートをダウンロード中…", "正在下载更新…")
    fun otaDownloadProgress(percent: Int, downloadedMb: String, totalMb: String, speedMb: String) = pick(
        "Đang tải… $percent% ($downloadedMb / $totalMb MB · $speedMb MB/s)",
        "Downloading… $percent% ($downloadedMb / $totalMb MB · $speedMb MB/s)",
        "다운로드 중… $percent% ($downloadedMb / $totalMb MB · $speedMb MB/s)",
        "ダウンロード中… $percent% ($downloadedMb / $totalMb MB · $speedMb MB/s)",
        "正在下载… $percent% ($downloadedMb / $totalMb MB · $speedMb MB/s)"
    )
    fun otaDownloadProgressIndeterminate(downloadedMb: String, speedMb: String) = pick(
        "Đang tải… $downloadedMb MB ($speedMb MB/s)",
        "Downloading… $downloadedMb MB ($speedMb MB/s)",
        "다운로드 중… $downloadedMb MB ($speedMb MB/s)",
        "ダウンロード中… $downloadedMb MB ($speedMb MB/s)",
        "正在下载… $downloadedMb MB ($speedMb MB/s)"
    )
    val otaCancel get() = pick("Hủy tải", "Cancel", "취소", "キャンセル", "取消")
    val otaRetry get() = pick("Thử lại", "Retry", "다시 시도", "再試行", "重试")
    val otaOpenInstaller get() = pick("Mở trình cài đặt", "Open Installer", "설치 프로그램 열기", "インストーラーを開く", "打开安装程序")
    val otaOpenPermSettings get() = pick("Mở cài đặt cấp quyền", "Open Permission Settings", "권한 설정 열기", "権限設定を開く", "打开权限设置")
    val otaInstalling get() = pick(
        "Tải xong! Đang mở trình cài đặt Android… Nếu chưa hiện, bấm nút bên dưới.",
        "Download complete! Opening Android installer… Press the button below if it did not open.",
        "다운로드 완료! Android 설치 프로그램을 여는 중… 열리지 않으면 아래 버튼을 누르세요.",
        "ダウンロード完了！Androidインストーラーを開いています… 開かない場合は下のボタンを押してください。",
        "下载完成！正在打开 Android 安装程序… 如未弹出，请点击下方按钮。"
    )
    fun otaDownloadFailed(reason: String) = pick(
        "Tải bản cập nhật thất bại: $reason",
        "Update download failed: $reason",
        "업데이트 다운로드 실패: $reason",
        "アップデートのダウンロードに失敗しました: $reason",
        "更新下载失败：$reason"
    )
    fun otaInstallFailed(reason: String) = pick(
        "Không mở được trình cài đặt: $reason",
        "Could not open installer: $reason",
        "설치 프로그램을 열 수 없습니다: $reason",
        "インストーラーを開けませんでした: $reason",
        "无法打开安装程序：$reason"
    )
    val otaNeedInstallPerm get() = pick("Hãy cấp quyền Cài đặt ứng dụng cho Justin TV rồi bấm lại", "Allow installing apps for Justin TV and try again", "앱 설치 권한을 허용한 후 다시 시도하세요", "インストール権限を許可して再試行してください", "请允许安装未知应用权限后重试")
    val errBadHttp get() = pick("máy chủ nguồn từ chối kết nối", "source server refused connection", "서버 연결 거부됨", "サーバー接続が拒否されました", "片源服务器拒绝连接")
    val errNetwork get() = pick("kết nối mạng bị gián đoạn hoặc nguồn quá chậm", "network interrupted or source too slow", "네트워크 중단 또는 소스 지연", "通信エラーまたはソース低速", "网络中断或片源过慢")
    val errCodec get() = pick("thiết bị không giải mã được định dạng hình/âm thanh này", "unsupported video/audio codec on this device", "기기에서 지원하지 않는 코덱", "この端末で再生できないコーデック", "设备不支持此音视频编码格式")
    val errContainer get() = pick("định dạng tệp không được hỗ trợ", "unsupported file format", "지원되지 않는 파일 형식", "非対応のファイル形式", "不支持的文件格式")
    val nextEpisodeUnavailable get() = pick("Nguồn đang xem chưa có tập này.", "This source does not have the next episode.", "현재 소스에 다음 에피소드가 없습니다.", "このソースに次の話がありません。", "当前片源暂无此集。")
    val streamNoUrl get() = pick("Nguồn phát không có địa chỉ URL.", "Stream has no playable URL.", "재생 가능한 URL이 없습니다.", "再生URLがありません。", "片源缺少播放地址。")

    // v3.7.2: AI Neural Voice Dubbing (Edge Neural TTS + VieNeu-TTS LAN)
    fun aiDubRow(on: Boolean) = if (on) {
        pick("🎙 AI Thuyết minh: BẬT", "🎙 AI Voice Dubbing: ON", "🎙 AI 더빙: 켜짐", "🎙 AI吹替: オン", "🎙 AI 配音：开启")
    } else {
        pick("🎙 AI Thuyết minh: TẮT", "🎙 AI Voice Dubbing: OFF", "🎙 AI 더빙: 꺼짐", "🎙 AI吹替: オフ", "🎙 AI 配音：关闭")
    }
    fun aiDubPlayerToggle(voice: String, active: Boolean) = if (active) {
        pick("🎙 AI Thuyết minh ($voice): ĐANG BẬT", "🎙 AI Dubbing ($voice): ON", "🎙 AI 더빙 ($voice): 켜짐", "🎙 AI吹替 ($voice): オン", "🎙 AI 配音 ($voice)：已开启")
    } else {
        pick("🎙 AI Thuyết minh ($voice): TẮT", "🎙 AI Dubbing ($voice): OFF", "🎙 AI 더빙 ($voice): 꺼짐", "🎙 AI吹替 ($voice): オフ", "🎙 AI 配音 ($voice)：已关闭")
    }
    fun aiDubVoiceRow(voice: String) = pick("🗣 Giọng thuyết minh: $voice ▸", "🗣 Dub Voice: $voice ▸", "🗣 더빙 목소리: $voice ▸", "🗣 音声: $voice ▸", "🗣 配音音色：$voice ▸")
    fun aiDubPanelVoiceRow(voice: String) = pick("🗣 Đổi giọng thuyết minh ($voice) ▸", "🗣 Change Dub Voice ($voice) ▸", "🗣 더빙 목소리 변경 ($voice) ▸", "🗣 吹替音声を変更 ($voice) ▸", "🗣 切换配音音色 ($voice) ▸")
    val aiDubVoicePickerTitle get() = pick("Chọn giọng thuyết minh AI", "Choose AI Dub Voice", "AI 더빙 목소리 선택", "AI 音声を選択", "选择 AI 配音音色")
    fun aiDubStyleRow(styleName: String) = pick("🎭 Cảm xúc & Nhấn nhá: $styleName ▸", "🎭 Emotion & Prosody: $styleName ▸", "🎭 감정 및 억양: $styleName ▸", "🎭 感情・抑揚: $styleName ▸", "🎭 情感与抑扬：$styleName ▸")
    fun aiDubPanelStyleRow(styleName: String) = pick("🎭 Cảm xúc đọc ($styleName) ▸", "🎭 Dub Emotion ($styleName) ▸", "🎭 더빙 감정 ($styleName) ▸", "🎭 吹替スタイル ($styleName) ▸", "🎭 配音情感 ($styleName) ▸")
    val aiDubStylePickerTitle get() = pick("Chọn cảm xúc & nhấn nhá", "Choose Emotion & Prosody", "감정 및 억양 선택", "感情・抑揚を選択", "选择情感与抑扬")
    val aiDubPreviewBtn get() = pick("🔊 Nghe thử giọng đang chọn", "🔊 Preview Selected Voice", "🔊 선택한 목소리 미리 듣기", "🔊 選択中の音声を試聴", "🔊 试听当前音色")
    val aiDubPreviewLoading get() = pick("🔊 Đang tổng hợp giọng thử…", "🔊 Synthesizing voice sample…", "🔊 샘플 음성 생성 중…", "🔊 サンプル音声を生成中…", "🔊 正在合成试听语音…")
    val aiDubPreviewSample get() = pick(
        "Trời ơi, thật không thể tin nổi! Chúng ta phải đi ngay trước khi quá muộn.",
        "Oh my, I cannot believe this! We have to leave right now before it is too late.",
        "세상에, 믿을 수가 없어! 너무 늦기 전에 지금 당장 떠나야 해.",
        "なんてことだ、信じられない！手遅れになる前に今すぐ出発しよう。",
        "天哪，简直不敢相信！我们必须在太晚之前立刻出发。"
    )
    val aiDubPreviewError get() = pick("✕ Không thể phát thử giọng lúc này (kiểm tra mạng)", "✕ Could not preview voice right now", "✕ 지금 음성을 미리 들을 수 없습니다", "✕ 現在音声を試聴できません", "✕ 暂时无法试听语音")
    fun aiDubNeuralToast(voiceName: String) = pick("🎙 AI Thuyết minh Neural ($voiceName)", "🎙 Neural AI Dubbing ($voiceName)", "🎙 Neural AI 더빙 ($voiceName)", "🎙 Neural AI 吹替 ($voiceName)", "🎙 Neural AI 配音 ($voiceName)")

    fun dubVoiceDesc(id: String): String = when (id) {
        "hoaimy" -> pick("Nữ Việt truyền cảm (Mặc định)", "Vietnamese Female · Expressive", "베트남어 여성 · 감성", "ベトナム語 女性 · 表現豊か", "越南语女声 · 富有感染力")
        "namminh" -> pick("Nam Việt trầm ấm", "Vietnamese Male · Warm", "베트남어 남성 · 차분", "ベトナム語 男性 · 落ち着き", "越南语男声 · 沉稳温暖")
        "thuydung" -> pick("Nữ Việt dịu dàng · Kể chuyện", "Vietnamese Female · Gentle Story", "베트남어 여성 · 부드러운 서사", "ベトナム語 女性 · 優しい語り", "越南语女声 · 温柔叙事")
        "thienminh" -> pick("Nam Việt rạp chiếu · Sâu lắng", "Vietnamese Male · Deep Cinema", "베트남어 남성 · 깊은 시네마", "ベトナム語 男性 · シネマ低音", "越南语男声 · 影院低沉")
        "ngochuyen" -> pick("Nữ Việt trẻ trung · Sôi nổi", "Vietnamese Female · Lively", "베트남어 여성 · 발랄", "ベトナム語 女性 · 活発", "越南语女声 · 活力")
        "ava_ml" -> pick("Nữ AI Đa ngữ · Cảm xúc tự nhiên", "Multilingual Female · Expressive", "다국어 여성 · 자연스러운 감정", "多言語 女性 · 自然な感情", "多语女声 · 自然情感")
        "emma_ml" -> pick("Nữ AI Đa ngữ · Tươi sáng", "Multilingual Female · Bright", "다국어 여성 · 밝은 톤", "多言語 女性 · 明るい声", "多语女声 · 明亮清晰")
        "andrew_ml" -> pick("Nam AI Đa ngữ · Ấm áp, lôi cuốn", "Multilingual Male · Warm", "다국어 남성 · 따뜻함", "多言語 男性 · 温かみ", "多语男声 · 温暖磁性")
        "brian_ml" -> pick("Nam AI Đa ngữ · Tự nhiên, rõ nét", "Multilingual Male · Natural", "다국어 남성 · 자연스러움", "多言語 男性 · ナチュラル", "多语男声 · 自然流畅")
        else -> id
    }

    fun dubStyleLabel(id: String): String = when (id) {
        "expressive" -> pick("Tự nhiên · Nhấn nhá cảm xúc", "Natural · Expressive Prosody", "자연스럽게 · 감정 억양", "自然 · 感情豊かな抑揚", "自然 · 情感抑扬")
        "dramatic" -> pick("Kịch tính · Phim rạp", "Dramatic · Cinema", "극적 · 영화관 스타일", "ドラマチック · シネマ", "戏剧感 · 影院风格")
        "warm" -> pick("Trầm ấm · Kể chuyện", "Warm · Storytelling", "따뜻함 · 스토리텔링", "温かみ · ナレーション", "温暖 · 讲故事")
        "brisk" -> pick("Nhanh gọn · Hội thoại nhanh", "Brisk · Fast Dialogue", "빠르게 · 빠른 대화", "テンポ重視 · 早口会話", "紧凑 · 快节奏对话")
        else -> id
    }
    fun aiDubDuckRow(pct: Int) = pick("🎚 Âm lượng phim khi thuyết minh: $pct%", "🎚 Movie Volume During Dub: $pct%", "🎚 더빙 중 영화 음량: $pct%", "🎚 吹替時の映画音量: $pct%", "🎚 配音时原片音量：$pct%")
    fun aiDubServerRow(url: String): String {
        val shown = url.ifBlank { pick("Tự động dò LAN", "Auto-detect LAN", "LAN 자동 검색", "LAN自動検出", "自动发现局域网") }
        return pick("📡 Máy chủ VieNeu LAN: $shown ▸", "📡 VieNeu LAN Server: $shown ▸", "📡 VieNeu LAN 서버: $shown ▸", "📡 VieNeu LAN サーバー: $shown ▸", "📡 VieNeu 局域网服务：$shown ▸")
    }
    val aiDubServerDialogTitle get() = pick("Máy chủ VieNeu-TTS LAN", "VieNeu-TTS LAN Server", "VieNeu-TTS LAN 서버", "VieNeu-TTS LAN サーバー", "VieNeu-TTS 局域网服务器")
    val aiDubServerHint get() = pick("Để trống để tự động dò, hoặc nhập http://192.168.1.x:8765", "Leave blank for auto-discovery, or enter http://192.168.1.x:8765", "비워두면 자동 검색, 또는 http://192.168.1.x:8765 입력", "空欄で自動検出、または http://192.168.1.x:8765", "留空自动发现，或输入 http://192.168.1.x:8765")
    val aiDubTestBtn get() = pick("🔍 Dò tự động & Kiểm tra", "🔍 Auto-Detect & Test", "🔍 자동 검색 및 테스트", "🔍 自動検出とテスト", "🔍 自动发现并测试")
    val aiDubSaveBtn get() = pick("✓ Lưu", "✓ Save", "✓ 저장", "✓ 保存", "✓ 保存")
    fun aiDubActiveToast(voice: String) = pick("🎙 Đang bật AI thuyết minh ($voice)", "🎙 AI Voice Dubbing active ($voice)", "🎙 AI 더빙 활성화 ($voice)", "🎙 AI吹替を有効化 ($voice)", "🎙 已开启 AI 配音 ($voice)")
    val aiDubFallbackToast get() = pick("Chưa thấy máy chủ VieNeu trên PC — đang dùng giọng dự phòng trên TV", "VieNeu PC server offline — using TV fallback voice", "PC VieNeu 서버 미응답 — TV 기본 음성 사용", "PCのVieNeuサーバー未応答 — TV音声を使用", "未检测到电脑 VieNeu 服务 — 正在使用电视备用语音")
    val aiDubTvOfflineToast get() = pick("🎙 Đang dùng giọng đọc dự phòng trên TV", "🎙 Using TV built-in fallback voice", "🎙 TV 기본 음성 사용 중", "🎙 TV内蔵の代替音声を使用中", "🎙 正在使用电视内置备用语音")
    val aiDubTestOk get() = pick("✓ Kết nối VieNeu-TTS thành công!", "✓ Connected to VieNeu-TTS server!", "✓ VieNeu-TTS 서버 연결 성공!", "✓ VieNeu-TTS サーバー接続成功！", "✓ VieNeu-TTS 服务连接成功！")
    val aiDubTestFail get() = pick("✕ Không tìm thấy máy chủ VieNeu trên LAN (hãy mở start-vieneu-dub.bat trên PC)", "✕ VieNeu server not found on LAN (start start-vieneu-dub.bat on PC)", "✕ LAN에서 VieNeu 서버를 찾을 수 없습니다", "✕ LAN上にVieNeuサーバーが見つかりません", "✕ 未在局域网发现 VieNeu 服务（请在电脑运行 start-vieneu-dub.bat）")
    fun otaBadge(ver: String) = pick("⬆ v$ver", "⬆ v$ver", "⬆ v$ver", "⬆ v$ver", "⬆ v$ver")
    val aiDubNoTextSubToast get() = pick("Phim này chưa có phụ đề chữ để AI đọc thuyết minh", "No text subtitles available for AI voice dubbing", "AI 더빙용 텍스트 자막이 없습니다", "AI吹替用のテキスト字幕がありません", "此影片没有可供 AI 配音的文本字幕")
    val aiDubCloudToast get() = pick("🎙 Đang bật Thuyết minh AI (Giọng Việt Cloud)", "🎙 AI Voice Dubbing active (Cloud Vietnamese)", "🎙 AI 더빙 활성화 (클라우드 음성)", "🎙 AI吹替を有効化 (クラウド音声)", "🎙 已开启 AI 配音 (云端语音)")
    fun bilingualSubRow(on: Boolean) = if (on) {
        pick("🔤 Phụ đề Song ngữ (Việt + Gốc): BẬT", "🔤 Bilingual Subtitles: ON", "🔤 이중 자막 (번역 + 원문): 켜짐", "🔤 二言語字幕: オン", "🔤 双语字幕（译文 + 原文）：开启")
    } else {
        pick("🔤 Phụ đề Song ngữ (Việt + Gốc): TẮT", "🔤 Bilingual Subtitles: OFF", "🔤 이중 자막 (번역 + 원문): 꺼짐", "🔤 二言語字幕: オフ", "🔤 双语字幕（译文 + 原文）：关闭")
    }
    fun bilingualSubPlayerToggle(active: Boolean) = if (active) {
        pick("🔤 Phụ đề Song ngữ: ĐANG BẬT", "🔤 Bilingual Subtitles: ON", "🔤 이중 자막: 켜짐", "🔤 二言語字幕: オン", "🔤 双语字幕：已开启")
    } else {
        pick("🔤 Phụ đề Song ngữ: TẮT", "🔤 Bilingual Subtitles: OFF", "🔤 이중 자막: 꺼짐", "🔤 二言語字幕: オフ", "🔤 双语字幕：已关闭")
    }
    val bilingualSubOnToast get() = pick("🔤 Đã bật Phụ đề Song ngữ (Việt + Gốc)", "🔤 Bilingual subtitles enabled", "🔤 이중 자막이 켜졌습니다", "🔤 二言語字幕をオンにしました", "🔤 已开启双语字幕")
    val bilingualSubOffToast get() = pick("Đã tắt Phụ đề Song ngữ", "Bilingual subtitles disabled", "이중 자막이 꺼졌습니다", "二言語字幕をオフにしました", "已关闭双语字幕")
    val bilingualNoForeignSubToast get() = pick("Phim chưa có phụ đề ngoại ngữ gốc để ghép song ngữ", "No foreign text subtitle found for bilingual mode", "이중 자막용 원어 자막이 없습니다", "二言語字幕用の原語字幕がありません", "未找到可用于双语字幕的外语文本字幕")

    // v3.7.3: Deep Subtitle Position, Cinema 21:9 Letterbox, Live Tuner & Bilingual Appearance
    fun subAnchorName(anchor: String): String = when (anchor) {
        "letterbox" -> pick("Dải đen Cinema (21:9)", "Cinema Black Bar (21:9)", "시네마 레터박스 (21:9)", "シネマ黒帯 (21:9)", "影院黑边 (21:9)")
        "top" -> pick("Đỉnh màn hình (né hardsub)", "Top of Screen (avoid hardsub)", "화면 상단 (하드자막 회피)", "画面上部 (焼き込み回避)", "屏幕顶部 (避开硬字幕)")
        else -> pick("Dưới khung hình", "Bottom Inside Frame", "화면 하단", "映像下部", "画面底部")
    }
    fun subAnchorRow(anchor: String): String {
        val n = subAnchorName(anchor)
        return pick("Vùng neo phụ đề: $n", "Position Anchor: $n", "자막 기준 위치: $n", "字幕配置エリア: $n", "字幕锚点区域：$n")
    }
    fun subTextOpacityName(pct: Int): String = when {
        pct <= 72 -> pick("Dịu mắt đêm ($pct%)", "Night Dim ($pct%)", "야간 저휘도 ($pct%)", "夜間ソフト ($pct%)", "夜间柔和 ($pct%)")
        pct <= 88 -> pick("Vừa phải ($pct%)", "Balanced ($pct%)", "중간 밝기 ($pct%)", "やや控えめ ($pct%)", "适中亮度 ($pct%)")
        else -> pick("Rõ tối đa (100%)", "Full Bright (100%)", "최대 밝기 (100%)", "標準 (100%)", "最高亮度 (100%)")
    }
    fun subTextOpacityRow(pct: Int) = pick(
        "Độ sáng chữ (HDR đêm): ${subTextOpacityName(pct)}",
        "Text Brightness (HDR): ${subTextOpacityName(pct)}",
        "자막 밝기 (HDR): ${subTextOpacityName(pct)}",
        "文字の明るさ (HDR): ${subTextOpacityName(pct)}",
        "文字亮度 (HDR)：${subTextOpacityName(pct)}"
    )
    fun subBoxOpacityName(pct: Int): String = when {
        pct <= 50 -> pick("Mờ nhẹ ($pct%)", "Light ($pct%)", "연하게 ($pct%)", "薄め ($pct%)", "轻度透明 ($pct%)")
        pct >= 85 -> pick("Đậm rõ ($pct%)", "Solid ($pct%)", "진하게 ($pct%)", "濃いめ ($pct%)", "深色底框 ($pct%)")
        else -> pick("Tiêu chuẩn ($pct%)", "Standard ($pct%)", "표준 ($pct%)", "標準 ($pct%)", "标准 ($pct%)")
    }
    fun subBoxOpacityRow(pct: Int) = pick(
        "Độ mờ hộp nền: ${subBoxOpacityName(pct)}",
        "Box Opacity: ${subBoxOpacityName(pct)}",
        "배경 박스 농도: ${subBoxOpacityName(pct)}",
        "背景ボックス濃度: ${subBoxOpacityName(pct)}",
        "底框不透明度：${subBoxOpacityName(pct)}"
    )
    fun subBoldRow(bold: Boolean): String {
        val v = if (bold) pick("In đậm", "Bold", "굵게", "太字", "加粗") else pick("Thường", "Regular", "보통", "標準", "常规")
        return pick("Độ đậm chữ: $v", "Font Weight: $v", "글꼴 두께: $v", "文字の太さ: $v", "字体粗细：$v")
    }
    fun bilingualOrderName(order: String): String = when (order) {
        "original_top" -> pick("Gốc trên · Dịch dưới", "Original Top · Translated Bottom", "원문 위 · 번역 아래", "原文が上 · 翻訳が下", "原文在上 · 译文在下")
        else -> pick("Dịch trên · Gốc dưới", "Translated Top · Original Bottom", "번역 위 · 원문 아래", "翻訳が上 · 原文が下", "译文在上 · 原文在下")
    }
    fun bilingualOrderRow(order: String) = pick(
        "Thứ tự Song ngữ: ${bilingualOrderName(order)}",
        "Bilingual Order: ${bilingualOrderName(order)}",
        "이중 자막 순서: ${bilingualOrderName(order)}",
        "二言語の並び順: ${bilingualOrderName(order)}",
        "双语顺序：${bilingualOrderName(order)}"
    )
    fun bilingualScaleRow(pct: Int) = pick(
        "Cỡ chữ dòng phụ: $pct%",
        "Secondary Line Size: $pct%",
        "보조 자막 크기: $pct%",
        "サブ行サイズ: $pct%",
        "副行字号：$pct%"
    )
    fun bilingualColorRow(hex: String) = pick(
        "Màu chữ dòng phụ: ${subColorName(hex)}",
        "Secondary Line Color: ${subColorName(hex)}",
        "보조 자막 색상: ${subColorName(hex)}",
        "サブ行カラー: ${subColorName(hex)}",
        "副行颜色：${subColorName(hex)}"
    )
    val subResetDefaultRow get() = pick("↺ Khôi phục giao diện phụ đề mặc định", "↺ Reset Subtitle Appearance to Default", "↺ 자막 표시 기본값 복원", "↺ 字幕スタイルを初期設定に戻す", "↺ 恢复默认字幕外观")
    val subResetDoneToast get() = pick("✓ Đã khôi phục giao diện phụ đề mặc định", "✓ Subtitle appearance reset to default", "✓ 자막 설정이 초기화되었습니다", "✓ 字幕スタイルを初期設定に戻しました", "✓ 已恢复默认字幕外观")
    val subLiveStyleMenuRow get() = pick("⚙ Giao diện, Vị trí & Song ngữ (Trực tiếp) ▸", "⚙ Appearance, Position & Bilingual (Live) ▸", "⚙ 모양 · 위치 · 이중 자막 (실시간) ▸", "⚙ 外観・位置・二言語設定 (ライブ) ▸", "⚙ 外观、位置与双语（实时调节）▸")
    val subLiveStylePanelTitle get() = pick("Giao diện & Vị trí (◀/▶ để chỉnh)", "Style & Position (◀/▶ to adjust)", "자막 모양 및 위치 (◀/▶ 조절)", "外観と位置 (◀/▶で調整)", "字幕外观与位置（按 ◀/▶ 调节）")
    val subBackToTrackList get() = pick("← Quay lại danh sách phụ đề", "← Back to Subtitles", "← 자막 목록으로", "← 字幕一覧に戻る", "← 返回字幕列表")
    val subGhostPreviewVi get() = pick("Phụ đề mẫu: Bấm ◀ / ▶ trên remote để căn vị trí trực tiếp", "Sample subtitle: Press ◀ / ▶ to align live position", "샘플 자막: 리모컨 ◀ / ▶ 버튼으로 실시간 위치를 맞추세요", "サンプル字幕: リモコンの ◀ / ▶ で位置を直接調整できます", "示例字幕：按遥控器 ◀ / ▶ 实时调整位置与大小")
    val subGhostPreviewOrig get() = pick("Sample subtitle: Press Left / Right on remote to tune live", "Original line preview for bilingual subtitle tuning", "Original line preview for bilingual subtitle tuning", "Original line preview for bilingual subtitle tuning", "Original line preview for bilingual subtitle tuning")
    val subPreviewSampleOrig get() = pick("The world changes when you take the first step.", "La vie est belle quand on avance ensemble.", "The world changes when you take the first step.", "The world changes when you take the first step.", "The world changes when you take the first step.")

    val subAnchorPickerTitle get() = pick("Chọn vùng neo phụ đề", "Choose Subtitle Anchor", "자막 기준 위치 선택", "字幕の配置エリアを選択", "选择字幕锚点区域")
    val subOffsetPickerTitle get() = pick("Chọn độ cao vị trí phụ đề", "Choose Subtitle Height", "자막 높이 선택", "字幕の高さを選択", "选择字幕高度")
    val subSizePickerTitle get() = pick("Chọn cỡ chữ phụ đề", "Choose Subtitle Size", "자막 크기 선택", "字幕サイズを選択", "选择字幕字号")
    val subColorPickerTitle get() = pick("Chọn màu chữ phụ đề", "Choose Subtitle Color", "자막 색상 선택", "字幕カラーを選択", "选择字幕颜色")
    val subModePickerTitle get() = pick("Chọn kiểu nền phụ đề", "Choose Subtitle Background", "자막 배경 스타일 선택", "字幕背景スタイルを選択", "选择字幕背景样式")
    val subOpacityPickerTitle get() = pick("Chọn độ sáng chữ (HDR đêm)", "Choose Text Brightness", "자막 밝기 선택", "文字の明るさを選択", "选择文字亮度")
    val subBoxOpacityPickerTitle get() = pick("Chọn độ mờ hộp nền đen", "Choose Box Opacity", "배경 박스 농도 선택", "背景ボックス濃度を選択", "选择黑底框不透明度")
    val bilingualOrderPickerTitle get() = pick("Chọn thứ tự 2 dòng Song ngữ", "Choose Bilingual Line Order", "이중 자막 줄 순서 선택", "二言語の並び順を選択", "选择双语字幕顺序")
    val bilingualScalePickerTitle get() = pick("Chọn cỡ chữ dòng phụ", "Choose Secondary Line Size", "보조 자막 크기 선택", "サブ行サイズを選択", "选择副行字号")
    val bilingualColorPickerTitle get() = pick("Chọn màu chữ dòng phụ", "Choose Secondary Line Color", "보조 자막 색상 선택", "サブ行カラーを選択", "选择副行颜色")
}
