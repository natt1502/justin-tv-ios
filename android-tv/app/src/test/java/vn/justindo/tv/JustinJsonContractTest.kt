package vn.justindo.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.justindo.tv.core.AppUpdater
import vn.justindo.tv.core.HomeData
import vn.justindo.tv.core.MetaDetail
import vn.justindo.tv.core.StreamsResult
import vn.justindo.tv.core.SubtitleItem
import vn.justindo.tv.player.DohOkHttpDns
import vn.justindo.tv.player.OfflineSubtitleTranslator

class JustinJsonContractTest {

    @Test
    fun testHomeDataParsesSpotlightContinueTop10AndRows() {
        val json = JSONObject(
            """
            {
              "spotlight": [
                {
                  "id": "tt123",
                  "type": "movie",
                  "name": "Địa Đạo",
                  "imdbRating": "8.4",
                  "genres": ["Chiến tranh", "Chính kịch"]
                }
              ],
              "continueWatching": [
                {
                  "id": "tt456",
                  "type": "series",
                  "name": "Khi Cuộc Đời Cho Bạn Quả Quýt",
                  "videoId": "tt456:1:4",
                  "episodeLabel": "Phần 1 · Tập 4",
                  "progressRatio": 0.45,
                  "timeOffsetMs": 900000,
                  "durationMs": 2000000
                }
              ],
              "top10Movies": [
                { "id": "tt123", "type": "movie", "name": "Địa Đạo", "rank": 1 }
              ],
              "top10Series": [],
              "rows": [
                {
                  "id": "kkphim:movie:phim-le",
                  "title": "KKPhim · Phim lẻ mới",
                  "kind": "poster",
                  "items": [
                    { "id": "kk1", "type": "movie", "name": "Phim Test" }
                  ]
                }
              ]
            }
            """.trimIndent()
        )
        val data = HomeData.fromJson(json)
        assertEquals(1, data.spotlight.size)
        assertEquals("Địa Đạo", data.spotlight[0].name)
        assertEquals(1, data.continueWatching.size)
        assertEquals("tt456:1:4", data.continueWatching[0].videoId)
        assertEquals(1, data.top10Movies[0].rank)
        assertEquals(1, data.rows.size)
    }

    @Test
    fun testMetaDetailParsesEpisodesAndResume() {
        val json = JSONObject(
            """
            {
              "id": "tt456",
              "type": "series",
              "name": "Test Series",
              "description": "Mô tả",
              "runtimeMinutes": 55,
              "episodes": [
                { "id": "tt456:1:1", "season": 1, "episode": 1, "title": "Tập 1", "watched": true, "progressRatio": 0.95 },
                { "id": "tt456:1:2", "season": 1, "episode": 2, "title": "Tập 2", "watched": false, "progressRatio": 0.3 }
              ],
              "resume": { "videoId": "tt456:1:2", "timeOffset": 600000, "duration": 2000000 }
            }
            """.trimIndent()
        )
        val d = MetaDetail.fromJson(json)
        assertEquals(2, d.episodes.size)
        assertNotNull(d.resume)
        assertEquals("tt456:1:2", d.resume?.videoId)
        assertTrue(d.episodes[0].watched)
    }

    @Test
    fun testStreamsResultAndSubtitlesContract() {
        val sJson = JSONObject(
            """
            {
              "quickPick": {
                "id": "kk:0",
                "provider": "KKPhim",
                "title": "Vietsub · Test",
                "subtitle": "KKPhim CDN · Máy chủ phát ngay",
                "quality": "1080p",
                "resolutionPx": 1080,
                "url": "https://cdn.example/index.m3u8",
                "isDirectCdn": true,
                "isTorrent": false,
                "seeds": 0
              },
              "streams": [
                {
                  "id": "tor:0",
                  "provider": "Torrentio",
                  "title": "1080p x264",
                  "subtitle": "Torrentio · 45 người chia sẻ",
                  "quality": "1080p",
                  "resolutionPx": 1080,
                  "infoHash": "0123456789abcdef0123456789abcdef01234567",
                  "fileIdx": 0,
                  "trackers": ["https://tracker.tamersunion.org:443/announce"],
                  "isDirectCdn": false,
                  "isTorrent": true,
                  "seeds": 45
                }
              ]
            }
            """.trimIndent()
        )
        val sr = StreamsResult.fromJson(sJson)
        assertNotNull(sr.quickPick)
        assertEquals("KKPhim", sr.quickPick?.provider)
        assertEquals(1, sr.streams.size)
        assertTrue(sr.streams[0].isTorrent)

        val subsArr = JSONArray(
            """
            [
              { "url": "https://sub.example/vi.srt", "lang": "vie", "label": "Tiếng Việt · SubDL", "source": "subdl", "start": true }
            ]
            """.trimIndent()
        )
        val subs = SubtitleItem.listFrom(subsArr)
        assertEquals(1, subs.size)
        assertTrue(subs[0].start)
        assertEquals("vie", subs[0].lang)
    }

    @Test
    fun testNullJsonFieldsNeverBecomeLiteralNullString() {
        val cardJson = JSONObject(
            """
            {
              "id": "tt999",
              "type": "movie",
              "name": "Phim Test",
              "poster": null,
              "background": "null",
              "episodeLabel": null,
              "releaseInfo": "2026-"
            }
            """.trimIndent()
        )
        val card = vn.justindo.tv.core.MetaCard.fromJson(cardJson)
        assertEquals(null, card.poster)
        assertEquals(null, card.background)
        assertEquals(null, card.episodeLabel)
        assertEquals("2026", card.releaseInfo)

        val torJson = JSONObject(
            """
            {
              "id": "tor:0",
              "provider": "Torrentio",
              "title": "1080p",
              "subtitle": "Torrentio · 30 người chia sẻ",
              "quality": "1080p",
              "resolutionPx": 1080,
              "url": null,
              "infoHash": "0123456789abcdef0123456789abcdef01234567",
              "badge": null,
              "isTorrent": true,
              "seeds": 30
            }
            """.trimIndent()
        )
        val st = vn.justindo.tv.core.StreamItem.fromJson(torJson)
        assertEquals(null, st.url)
        assertEquals(null, st.badge)
        assertTrue(st.isTorrent && st.url.isNullOrBlank())
    }

    @Test
    fun testSubtitleStylePrefsAndAddonSummaryContract() {
        val style = vn.justindo.tv.core.SubtitleStylePrefs(
            sizePercent = 125,
            textColorHex = "#FFD54F",
            styleMode = "box",
            offsetPercent = 9,
            bold = true
        ).toPlayerJson()
        assertEquals(125, style.getInt("size"))
        assertEquals("#FFD54F", style.getString("text"))
        assertEquals("#B8000000", style.getString("background"))
        assertEquals(9, style.getInt("offset"))

        val addons = vn.justindo.tv.core.AddonSummary.listFrom(
            JSONArray("""[{"id":"org.stremio.kkphim","name":"KKPhim","version":"1.2.0","transportUrl":"https://kk.example/manifest.json","description":"Phim Việt","types":["movie","series"]}]""")
        )
        assertEquals(1, addons.size)
        assertEquals("KKPhim", addons[0].name)
        assertEquals(2, addons[0].types.size)
    }

    @Test
    fun testAllFiveAppLanguagesAreCompleteAndDistinct() {
        val homeTitles = mutableSetOf<String>()
        val quickPlays = mutableSetOf<String>()
        for (lang in vn.justindo.tv.core.AppLang.entries) {
            vn.justindo.tv.core.I18n.current = lang
            assertTrue(vn.justindo.tv.core.I18n.tabHome.isNotBlank())
            assertTrue(vn.justindo.tv.core.I18n.quickPlay.isNotBlank())
            assertTrue(vn.justindo.tv.core.I18n.settingsTitle.isNotBlank())
            assertTrue(vn.justindo.tv.core.I18n.panelSubtitles.isNotBlank())
            homeTitles.add(vn.justindo.tv.core.I18n.tabHome)
            quickPlays.add(vn.justindo.tv.core.I18n.quickPlay)
        }
            assertEquals(5, homeTitles.size)
        assertEquals(5, quickPlays.size)
        vn.justindo.tv.core.I18n.current = vn.justindo.tv.core.AppLang.VI
    }

    @Test
    fun testOpenSubtitlesHashAndStremioStreamSubtitleFields() {
        val head = ByteArray(65536) { 0x01 }
        val tail = ByteArray(65536) { 0x02 }
        val hash = vn.justindo.tv.player.TorrentEngine.computeOpenSubtitlesHash(head, tail, 1_000_000L)
        assertEquals(16, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })

        val stJson = JSONObject(
            """
            {
              "id": "tor:1",
              "provider": "Torrentio",
              "title": "The.Gorge.2025.2160p.WEB-DL-FLUX",
              "subtitle": "Torrentio · 120 người chia sẻ",
              "quality": "4K",
              "resolutionPx": 2160,
              "infoHash": "0123456789abcdef0123456789abcdef01234567",
              "videoSize": 23461234567,
              "sizeLabel": "21.85 GB",
              "detailLine": "👤 120 · 💾 21.85 GB · ⚙️ 1337x · 🇻🇳 / 🇬🇧",
              "hdrTags": "4k DV | HDR10+",
              "hasEmbeddedSubHint": true,
              "suppressAutoSub": false,
              "isTorrent": true,
              "seeds": 120
            }
            """.trimIndent()
        )
        val st = vn.justindo.tv.core.StreamItem.fromJson(stJson)
        assertEquals(23461234567L, st.videoSize)
        assertEquals("21.85 GB", st.sizeLabel)
        assertEquals("4k DV | HDR10+", st.hdrTags)
        assertTrue(st.hasEmbeddedSubHint)
        assertEquals(false, st.suppressAutoSub)

        val subs = SubtitleItem.listFrom(
            JSONArray(
                """[{"url":"https://s/a.srt","lang":"vie","label":"Tiếng Việt · ★ Khớp 100% · OpenSubtitles","source":"addon","start":true,"score":10250,"isHashMatch":true,"releaseHint":"FLUX"}]"""
            )
        )
        assertEquals(1, subs.size)
        assertTrue(subs[0].isHashMatch)
        assertEquals(10250, subs[0].score)
        assertEquals("FLUX", subs[0].releaseHint)
    }

    @Test
    fun testDeepLinkValidationAndDisplayFrameRateMatcher() {
        val valid = vn.justindo.tv.player.TvChannelSync.parseDeepLinkParts(
            "justintv", "detail", listOf("series", "tt10919420", "tt10919420:1:2")
        )
        assertNotNull(valid)
        assertEquals("series", valid?.type)
        assertEquals("tt10919420", valid?.id)
        assertEquals("tt10919420:1:2", valid?.videoId)

        // Reject unsafe scheme, type, or path traversal IDs
        assertEquals(
            null,
            vn.justindo.tv.player.TvChannelSync.parseDeepLinkParts("http", "detail", listOf("movie", "tt123"))
        )
        assertEquals(
            null,
            vn.justindo.tv.player.TvChannelSync.parseDeepLinkParts("justintv", "detail", listOf("channel", "tt123"))
        )
        assertEquals(
            null,
            vn.justindo.tv.player.TvChannelSync.parseDeepLinkParts("justintv", "detail", listOf("movie", "../etc/passwd"))
        )

        val rates = listOf(23.976f, 24.0f, 50.0f, 59.94f, 60.0f)
        assertEquals(23.976f, vn.justindo.tv.player.DisplayFrameRate.pickBestRate(rates, 23.976f))
        assertEquals(50.0f, vn.justindo.tv.player.DisplayFrameRate.pickBestRate(rates, 25.0f))
        assertEquals(59.94f, vn.justindo.tv.player.DisplayFrameRate.pickBestRate(rates, 29.97f))
        assertEquals(null, vn.justindo.tv.player.DisplayFrameRate.pickBestRate(listOf(60.0f), 23.976f))

        // LiveSubtitleTranslator MIME filter: allow SRT/ASS/VTT/Media3 cues, reject PGS/VobSub/DVB bitmaps
        assertTrue(vn.justindo.tv.player.LiveSubtitleTranslator.isTranslatableMime("application/x-subrip", null))
        assertTrue(vn.justindo.tv.player.LiveSubtitleTranslator.isTranslatableMime("text/x-ssa", null))
        assertTrue(vn.justindo.tv.player.LiveSubtitleTranslator.isTranslatableMime("application/x-media3-cues", "application/x-subrip"))
        assertEquals(false, vn.justindo.tv.player.LiveSubtitleTranslator.isTranslatableMime("application/pgs", null))
        assertEquals(false, vn.justindo.tv.player.LiveSubtitleTranslator.isTranslatableMime("application/vobsub", null))
        assertEquals(false, vn.justindo.tv.player.LiveSubtitleTranslator.isTranslatableMime("application/x-media3-cues", "application/pgs"))
    }

    @Test
    fun testAppUpdaterSemverAndReleaseFiltering() {
        assertTrue(AppUpdater.isNewer("v3.5.0", "3.4.1"))
        assertFalse(AppUpdater.isNewer("3.5.0", "3.5.0"))
        assertFalse(AppUpdater.isNewer("v2.38.25", "3.5.0"))
        assertTrue(AppUpdater.isNewer("v3.5.1-beta", "3.5.0"))

        val releasesJson = """
            [
              {
                "tag_name": "v2.38.25",
                "draft": false,
                "prerelease": false,
                "body": "WebView release",
                "assets": [
                  { "name": "justin-tv.apk", "browser_download_url": "https://example.com/justin-tv.apk", "size": 123456 }
                ]
              },
              {
                "tag_name": "v3.5.0",
                "draft": false,
                "prerelease": false,
                "body": "Rust v3.5.0 release",
                "assets": [
                  { "name": "justin-tv-rust.apk", "browser_download_url": "https://example.com/justin-tv-rust.apk", "size": 25000000 }
                ]
              }
            ]
        """.trimIndent()

        val found = AppUpdater.parseLatestRustRelease(releasesJson, "3.4.1")
        assertNotNull(found)
        assertEquals("3.5.0", found?.version)
        assertEquals("https://example.com/justin-tv-rust.apk", found?.downloadUrl)
        assertEquals(25000000L, found?.sizeBytes)

        assertNull(AppUpdater.parseLatestRustRelease(releasesJson, "3.5.0"))
        assertNull(AppUpdater.parseLatestRustRelease(releasesJson, "3.6.0"))

        val v361Json = """
            [
              {
                "tag_name": "v2.38.25",
                "draft": false,
                "prerelease": false,
                "body": "WebView release",
                "assets": [
                  { "name": "justin-tv.apk", "browser_download_url": "https://example.com/webview.apk", "size": 123456 }
                ]
              },
              {
                "tag_name": "v3.6.1",
                "draft": false,
                "prerelease": false,
                "body": "Justin TV v3.6.1",
                "assets": [
                  { "name": "justin-tv-rust.apk", "browser_download_url": "https://example.com/justin-tv-rust.apk", "size": 34000000 },
                  { "name": "justin-tv.apk", "browser_download_url": "https://example.com/justin-tv.apk", "size": 34100000 }
                ]
              }
            ]
        """.trimIndent()
        val foundPrimary = AppUpdater.parseLatestRustRelease(v361Json, "3.6.0")
        assertNotNull(foundPrimary)
        assertEquals("3.6.1", foundPrimary?.version)
        assertEquals("https://example.com/justin-tv.apk", foundPrimary?.downloadUrl)
        assertEquals(34100000L, foundPrimary?.sizeBytes)

        val v361PrimaryOnlyJson = """
            [
              {
                "tag_name": "v3.6.1",
                "draft": false,
                "prerelease": false,
                "body": "Justin TV v3.6.1",
                "assets": [
                  { "name": "justin-tv.apk", "browser_download_url": "https://example.com/justin-tv.apk", "size": 34100000 }
                ]
              }
            ]
        """.trimIndent()
        val foundOnlyPrimary = AppUpdater.parseLatestRustRelease(v361PrimaryOnlyJson, "3.6.0")
        assertNotNull(foundOnlyPrimary)
        assertEquals("https://example.com/justin-tv.apk", foundOnlyPrimary?.downloadUrl)
    }

    @Test
    fun testDohOkHttpDnsJsonParser() {
        val dohJson = """
            {
              "Status": 0,
              "Answer": [
                { "name": "api.github.com", "type": 5, "data": "github.map.fastly.net." },
                { "name": "api.github.com", "type": 1, "data": "140.82.121.6" },
                { "name": "api.github.com", "type": 1, "data": "" }
              ]
            }
        """.trimIndent()
        val ips = DohOkHttpDns.parseDohJsonIps(dohJson)
        assertEquals(1, ips.size)
        assertEquals("140.82.121.6", ips[0].hostAddress)
    }

    @Test
    fun testOfflineSubtitleTranslatorLanguageMapping() {
        assertEquals("vi", OfflineSubtitleTranslator.normalizeLangCode("vi"))
        assertEquals("vi", OfflineSubtitleTranslator.normalizeLangCode("vie"))
        assertEquals("en", OfflineSubtitleTranslator.normalizeLangCode("en"))
        assertEquals("en", OfflineSubtitleTranslator.normalizeLangCode("eng"))
        assertEquals("ko", OfflineSubtitleTranslator.normalizeLangCode("ko"))
        assertEquals("ko", OfflineSubtitleTranslator.normalizeLangCode("kor"))
        assertEquals("ja", OfflineSubtitleTranslator.normalizeLangCode("ja"))
        assertEquals("ja", OfflineSubtitleTranslator.normalizeLangCode("jpn"))
        assertEquals("zh", OfflineSubtitleTranslator.normalizeLangCode("zh"))
        assertEquals("zh", OfflineSubtitleTranslator.normalizeLangCode("zho"))
        assertEquals("ko", OfflineSubtitleTranslator.normalizeLangCode("Korean · ★ Khớp 100%"))
        assertEquals("zh", OfflineSubtitleTranslator.normalizeLangCode("Chinese (Simplified)"))
        assertEquals("ja", OfflineSubtitleTranslator.normalizeLangCode("Tiếng Nhật"))
        assertNull(OfflineSubtitleTranslator.normalizeLangCode("und"))
        assertNull(OfflineSubtitleTranslator.normalizeLangCode(null))
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("안녕하세요"))
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("こんにちは"))
        assertTrue(OfflineSubtitleTranslator.containsNonLatinScript("你好世界"))
        assertEquals(false, OfflineSubtitleTranslator.containsNonLatinScript("Hello world"))
    }

    @Test
    fun testSubtitleStyleArgbHexPreservesAlphaByte() {
        val boxJson = vn.justindo.tv.core.SubtitleStylePrefs(styleMode = "box").toPlayerJson()
        val bgHex = boxJson.getString("background").removePrefix("#")
        assertEquals(8, bgHex.length)
        val parsedBg = bgHex.toLong(16).toInt()
        assertEquals(0xB8, (parsedBg ushr 24) and 0xFF)

        val outlineJson = vn.justindo.tv.core.SubtitleStylePrefs(styleMode = "outline").toPlayerJson()
        val outlineHex = outlineJson.getString("outline").removePrefix("#")
        assertEquals(8, outlineHex.length)
        val parsedOutline = outlineHex.toLong(16).toInt()
        assertEquals(0xFF, (parsedOutline ushr 24) and 0xFF)
    }

    @Test
    fun testMetaDetailTrailerYtIdContract() {
        val withTrailer = MetaDetail.fromJson(
            JSONObject(
                """
                {
                  "id": "tt123",
                  "type": "movie",
                  "name": "Test Movie",
                  "description": "Desc",
                  "trailerYtId": "dQw4w9WgXcQ"
                }
                """.trimIndent()
            )
        )
        assertEquals("dQw4w9WgXcQ", withTrailer.trailerYtId)

        val withoutTrailer = MetaDetail.fromJson(
            JSONObject(
                """
                {
                  "id": "tt124",
                  "type": "movie",
                  "name": "No Trailer",
                  "description": "Desc"
                }
                """.trimIndent()
            )
        )
        assertNull(withoutTrailer.trailerYtId)
    }

    @Test
    fun testIntroWallClockProgressAndFade() {
        assertEquals(0f, vn.justindo.tv.player.Intro.computeProgress(0L), 0.0001f)
        assertEquals(0.5f, vn.justindo.tv.player.Intro.computeProgress(1425L), 0.001f)
        assertEquals(1f, vn.justindo.tv.player.Intro.computeProgress(2850L), 0.0001f)
        assertEquals(1f, vn.justindo.tv.player.Intro.computeProgress(5000L), 0.0001f)

        assertEquals(1f, vn.justindo.tv.player.Intro.computeFadeAlpha(0L), 0.0001f)
        val midAlpha = vn.justindo.tv.player.Intro.computeFadeAlpha(175L)
        assertTrue(midAlpha in 0.1f..0.5f)
        assertEquals(0f, vn.justindo.tv.player.Intro.computeFadeAlpha(350L), 0.0001f)
    }

    @Test
    fun testTorrentUnlockWindowSurvivesTailCueSeek() {
        val unlocked = BooleanArray(501)
        val head = vn.justindo.tv.player.TorrentEngine.collectPiecesToUnlock(
            firstPiece = 0,
            lastPiece = 500,
            windowPieces = 40,
            fromPiece = 0,
            unlocked = unlocked
        )
        assertEquals(41, head.size)
        assertEquals(0, head.first())
        assertEquals(40, head.last())

        val tail = vn.justindo.tv.player.TorrentEngine.collectPiecesToUnlock(
            firstPiece = 0,
            lastPiece = 500,
            windowPieces = 40,
            fromPiece = 499,
            unlocked = unlocked
        )
        assertEquals(listOf(499, 500), tail)

        val middle = vn.justindo.tv.player.TorrentEngine.collectPiecesToUnlock(
            firstPiece = 0,
            lastPiece = 500,
            windowPieces = 40,
            fromPiece = 200,
            unlocked = unlocked
        )
        assertEquals(41, middle.size)
        assertEquals(200, middle.first())
        assertEquals(240, middle.last())
    }

    @Test
    fun testSubtitleSeekSkippedOnInitialLoadOnly() {
        val en = listOf(Triple<String?, String?, String?>("1", "en", "English"))
        val vi = listOf(Triple<String?, String?, String?>("2", "vi", "Vietnamese"))

        assertFalse(vn.justindo.tv.player.PlayerActivity.shouldSeekForSubtitleChange(en, emptyList(), userPicked = false))
        assertTrue(vn.justindo.tv.player.PlayerActivity.shouldSeekForSubtitleChange(en, emptyList(), userPicked = true))
        assertTrue(vn.justindo.tv.player.PlayerActivity.shouldSeekForSubtitleChange(vi, en, userPicked = false))
        assertFalse(vn.justindo.tv.player.PlayerActivity.shouldSeekForSubtitleChange(en, en, userPicked = true))
    }

    @Test
    fun testLoadingSplashArtworkResolutionAndWallClockAnim() {
        assertEquals(
            "https://bg.example/1.jpg",
            vn.justindo.tv.player.PlayerLoadingSplash.resolveBackdropUrl("https://bg.example/1.jpg", "https://p.example/1.jpg", "tt4154796")
        )
        assertEquals(
            "https://p.example/1.jpg",
            vn.justindo.tv.player.PlayerLoadingSplash.resolveBackdropUrl("", "https://p.example/1.jpg", "tt4154796")
        )
        assertEquals(
            "https://images.metahub.space/background/medium/tt4154796/img",
            vn.justindo.tv.player.PlayerLoadingSplash.resolveBackdropUrl(null, null, "tt4154796")
        )
        assertNull(vn.justindo.tv.player.PlayerLoadingSplash.resolveBackdropUrl(null, null, "tmdb:123"))

        assertEquals(
            "https://logo.example/1.png",
            vn.justindo.tv.player.PlayerLoadingSplash.resolveLogoUrl("https://logo.example/1.png", "tt4154796")
        )
        assertEquals(
            "https://images.metahub.space/logo/medium/tt4154796/img",
            vn.justindo.tv.player.PlayerLoadingSplash.resolveLogoUrl("", "tt4154796")
        )
        assertNull(vn.justindo.tv.player.PlayerLoadingSplash.resolveLogoUrl(null, null))

        assertTrue(vn.justindo.tv.player.PlayerLoadingSplash.computeBreathAlpha(0L) in 0.859f..0.861f)
        assertTrue(vn.justindo.tv.player.PlayerLoadingSplash.computeBreathAlpha(1100L) in 0.999f..1.001f)
        assertTrue(vn.justindo.tv.player.PlayerLoadingSplash.computeBreathScale(0L) in 0.984f..0.986f)
        assertTrue(vn.justindo.tv.player.PlayerLoadingSplash.computeBreathScale(1100L) in 1.024f..1.026f)
        assertEquals(1f, vn.justindo.tv.player.PlayerLoadingSplash.computeDismissAlpha(0L), 0.001f)
        assertEquals(0f, vn.justindo.tv.player.PlayerLoadingSplash.computeDismissAlpha(320L), 0.001f)

        val detail = vn.justindo.tv.core.MetaDetail.fromJson(
            org.json.JSONObject(
                """{"id":"tt4154796","type":"movie","name":"Avengers","logo":"https://images.metahub.space/logo/medium/tt4154796/img"}"""
            )
        )
        assertEquals("https://images.metahub.space/logo/medium/tt4154796/img", detail.logo)
    }

    @Test
    fun testOtaAutoPromptAndDismissal() {
        assertTrue(vn.justindo.tv.core.AppUpdater.shouldAutoPrompt("3.7.0", null))
        assertFalse(vn.justindo.tv.core.AppUpdater.shouldAutoPrompt("3.7.0", "3.7.0"))
        assertFalse(vn.justindo.tv.core.AppUpdater.shouldAutoPrompt("v3.7.0", "3.7.0"))
        assertTrue(vn.justindo.tv.core.AppUpdater.shouldAutoPrompt("3.7.1", "3.7.0"))
    }

    @Test
    fun testAppUpdaterProgressValidationAndPendingPreservation() {
        assertEquals(-1, AppUpdater.computeDownloadPercent(0L, 0L))
        assertEquals(50, AppUpdater.computeDownloadPercent(17_200_000L, 34_400_000L))
        assertEquals(100, AppUpdater.computeDownloadPercent(40_000_000L, 34_400_000L))

        assertFalse(AppUpdater.isValidDownloadedApk(500_000L, 34_000_000L))
        assertFalse(AppUpdater.isValidDownloadedApk(33_000_000L, 34_000_000L))
        assertTrue(AppUpdater.isValidDownloadedApk(34_000_000L, 34_000_000L))
        assertTrue(AppUpdater.isValidDownloadedApk(20_000_000L, 0L))

        assertTrue(
            AppUpdater.shouldPreservePendingApk(
                "justin-tv.apk",
                "/data/user/0/vn.justindo.tv/cache/updates/justin-tv.apk"
            )
        )
        assertFalse(
            AppUpdater.shouldPreservePendingApk(
                "justin-tv.apk.part",
                "/data/user/0/vn.justindo.tv/cache/updates/justin-tv.apk"
            )
        )
        assertFalse(AppUpdater.shouldPreservePendingApk("justin-tv.apk", null))
    }

    @Test
    fun testTorrentMetaCacheUrlValidation() {
        assertEquals(
            "https://itorrents.org/torrent/2EAB842037FFE9D6E1B265F84ED34D2C72DB9915.torrent",
            vn.justindo.tv.player.TorrentMetaCache.buildItorrentsUrl("2eab842037ffe9d6e1b265f84ed34d2c72db9915")
        )
        assertNull(vn.justindo.tv.player.TorrentMetaCache.buildItorrentsUrl("not-a-hash"))
        assertNull(vn.justindo.tv.player.TorrentMetaCache.buildItorrentsUrl("1234"))
    }

    @Test
    fun testSubtitleTierRankingPrefersEmbeddedAiOverUnmatchedExternalVi() {
        val embeddedEnAi = vn.justindo.tv.player.PlayerActivity.rankSubtitleTrack(
            isExternal = false, isStreamSource = false, isTargetLang = false,
            isForced = false, isTranslatableText = true, isEnglish = true,
            extScore = 0, extHashMatch = false
        )
        val unmatchedExtVi = vn.justindo.tv.player.PlayerActivity.rankSubtitleTrack(
            isExternal = true, isStreamSource = false, isTargetLang = true,
            isForced = false, isTranslatableText = true, isEnglish = false,
            extScore = 0, extHashMatch = false
        )
        val hashMatchedExtVi = vn.justindo.tv.player.PlayerActivity.rankSubtitleTrack(
            isExternal = true, isStreamSource = false, isTargetLang = true,
            isForced = false, isTranslatableText = true, isEnglish = false,
            extScore = 2000, extHashMatch = true
        )
        val ripMatchedExtVi = vn.justindo.tv.player.PlayerActivity.rankSubtitleTrack(
            isExternal = true, isStreamSource = false, isTargetLang = true,
            isForced = false, isTranslatableText = true, isEnglish = false,
            extScore = 1500, extHashMatch = false
        )
        val embeddedVi = vn.justindo.tv.player.PlayerActivity.rankSubtitleTrack(
            isExternal = false, isStreamSource = false, isTargetLang = true,
            isForced = false, isTranslatableText = true, isEnglish = false,
            extScore = 0, extHashMatch = false
        )

        assertTrue(embeddedEnAi.second)
        assertFalse(unmatchedExtVi.second)
        assertTrue(embeddedEnAi.first > unmatchedExtVi.first)
        assertTrue(ripMatchedExtVi.first > embeddedEnAi.first)
        assertTrue(hashMatchedExtVi.first > ripMatchedExtVi.first)
        assertTrue(embeddedVi.first > hashMatchedExtVi.first)
    }

    @Test
    fun testSubtitleSanitizerConvertsMicroDvdAndIgnoresSrt() {
        val microDvd = "{1}{1}23.976\n{240}{360}{y:i}Steve!|Maggie!\n"
        val srt = vn.justindo.tv.player.SubtitleSanitizer.convertMicroDvdToSrt(microDvd)
        assertNotNull(srt)
        assertTrue(srt!!.contains("00:00:10,010 --> 00:00:15,015"))
        assertTrue(srt.contains("Steve!\nMaggie!"))
        assertFalse(srt.contains("{y:i}"))

        val normalSrt = "1\n00:00:01,000 --> 00:00:03,000\nHello\n"
        assertNull(vn.justindo.tv.player.SubtitleSanitizer.convertMicroDvdToSrt(normalSrt))
    }

    @Test
    fun testVoiceDubberSplitForCloudTts() {
        val longText = "Đây là một câu thoại rất dài trong phim hành động, nhân vật đang giải thích kế hoạch tác chiến chi tiết cho cả đội trước khi đột nhập vào căn cứ bí mật của kẻ địch ở phía bắc thành phố đêm nay."
        val chunks = vn.justindo.tv.player.LiveVoiceDubber.splitForCloudTts(longText, 120)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.isNotBlank() && it.length <= 120 })
    }

    @Test
    fun testBilingualSubtitleFormatting() {
        assertEquals(
            "Chào bạn\nHello",
            vn.justindo.tv.player.LiveSubtitleTranslator.buildBilingualPlain("Chào bạn", "Hello")
        )
        assertEquals(
            "Hello",
            vn.justindo.tv.player.LiveSubtitleTranslator.buildBilingualPlain("Hello", "Hello")
        )
        assertEquals(
            "Chào bạn",
            vn.justindo.tv.player.LiveSubtitleTranslator.buildBilingualPlain("Chào bạn", "")
        )
    }

    @Test
    fun testSeasonEpFullDeduplicatesRedundantEpisodeTitle() {
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Tập 8"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Tập 08"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Episode 8"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "8화"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "第8話"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Phần 1 · Tập 8"))
        assertEquals("Phần 1 · Tập 8 · Lời tỏ tình", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Lời tỏ tình"))
        assertEquals(
            "Tập 8",
            vn.justindo.tv.player.PlaybackBus.formatEpisodeLabel(
                vn.justindo.tv.player.PlaybackBus.EpisodeItem("id", 1, 8, "Episode 08")
            )
        )
        assertEquals(
            "Tập 8 · Lời tỏ tình",
            vn.justindo.tv.player.PlaybackBus.formatEpisodeLabel(
                vn.justindo.tv.player.PlaybackBus.EpisodeItem("id", 1, 8, "Lời tỏ tình")
            )
        )
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Mùa 1 · Tập 8"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "Season 1 · Ep 8"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "8"))
        assertEquals("Phần 1 · Tập 8", vn.justindo.tv.core.I18n.seasonEpFull(1, 8, "시즌 1 · 8화"))
        assertEquals("Ngoại truyện", vn.justindo.tv.core.I18n.seasonLabel(0))
    }

    @Test
    fun testTorrentBootstrapSlidingWindowAndUdpRewrite() {
        assertEquals(
            "udp://1.2.3.4:1337/announce",
            vn.justindo.tv.player.TorrentEngine.rewriteUdpTrackerWithIp(
                "udp://tracker.opentrackr.org:1337/announce",
                "1.2.3.4"
            )
        )
        assertNull(
            vn.justindo.tv.player.TorrentEngine.rewriteUdpTrackerWithIp(
                "udp://dead.tracker:1337/announce",
                null
            )
        )
        assertEquals(
            "https://tracker.renfei.net:443/announce",
            vn.justindo.tv.player.TorrentEngine.rewriteUdpTrackerWithIp(
                "https://tracker.renfei.net:443/announce",
                null
            )
        )

        val boot = vn.justindo.tv.player.TorrentEngine.buildBootstrapPiecePriorities(
            totalPieces = 100,
            firstPiece = 0,
            lastPiece = 99
        )
        assertEquals(org.libtorrent4j.Priority.TOP_PRIORITY, boot[0])
        assertEquals(org.libtorrent4j.Priority.TOP_PRIORITY, boot[1])
        assertEquals(org.libtorrent4j.Priority.SIX, boot[2])
        assertEquals(org.libtorrent4j.Priority.SIX, boot[4])
        assertEquals(org.libtorrent4j.Priority.DEFAULT, boot[5])
        assertEquals(org.libtorrent4j.Priority.DEFAULT, boot[15])
        assertEquals(org.libtorrent4j.Priority.LOW, boot[50])
        assertEquals(org.libtorrent4j.Priority.SIX, boot[98])
        assertEquals(org.libtorrent4j.Priority.TOP_PRIORITY, boot[99])

        val slide = vn.justindo.tv.player.TorrentEngine.buildSlidingWindowPriorities(
            totalPieces = 100,
            firstPiece = 0,
            lastPiece = 99,
            fromPiece = 40,
            windowPieces = 10
        )
        assertEquals(org.libtorrent4j.Priority.SIX, slide[0])
        assertEquals(org.libtorrent4j.Priority.IGNORE, slide[20])
        assertEquals(org.libtorrent4j.Priority.TOP_PRIORITY, slide[40])
        assertEquals(org.libtorrent4j.Priority.SIX, slide[41])
        assertEquals(org.libtorrent4j.Priority.DEFAULT, slide[48])
        assertEquals(org.libtorrent4j.Priority.LOW, slide[60])
        assertEquals(org.libtorrent4j.Priority.SIX, slide[99])
    }

    @Test
    fun testMultilineBilingualSpanAndSdhLangAndOtaSemverScan() {
        val tr = "Dòng một\nDòng hai"
        val orig = "Line one\nLine two"
        val plainTopTr = vn.justindo.tv.player.LiveSubtitleTranslator.buildBilingualPlain(tr, orig, "translated_top")
        val spanTopTr = vn.justindo.tv.player.LiveSubtitleTranslator.computeBilingualSecondarySpan(tr, orig, "translated_top")!!
        assertEquals(orig, plainTopTr.substring(spanTopTr.first, spanTopTr.second))

        val plainTopOrig = vn.justindo.tv.player.LiveSubtitleTranslator.buildBilingualPlain(tr, orig, "original_top")
        val spanTopOrig = vn.justindo.tv.player.LiveSubtitleTranslator.computeBilingualSecondarySpan(tr, orig, "original_top")!!
        assertEquals(orig, plainTopOrig.substring(spanTopOrig.first, spanTopOrig.second))

        assertEquals("en", OfflineSubtitleTranslator.normalizeLangCode("English - SDH"))
        assertTrue(vn.justindo.tv.core.AppUpdater.isNewer("3.9.0+build1", "3.8.0"))
        assertEquals("justin-tv-3.9.0.apk", vn.justindo.tv.core.AppUpdater.apkFileNameForVersion("v3.9.0"))

        val releasesJson = """
            [
              {"tag_name":"v2.9.9","draft":false,"prerelease":false,"body":"old patch","assets":[{"name":"justin-tv-rust.apk","browser_download_url":"https://example.com/old.apk","size":20000000}]},
              {"tag_name":"v3.9.0","draft":false,"prerelease":false,"body":"new rel","assets":[{"name":"justin-tv.apk","browser_download_url":"https://example.com/new.apk","size":34000000}]}
            ]
        """.trimIndent()
        val found = vn.justindo.tv.core.AppUpdater.parseLatestRustRelease(releasesJson, "3.8.1")
        assertNotNull(found)
        assertEquals("3.9.0", found!!.version)
    }

    @Test
    fun testTorrentSeekFocusProbeAndWeakStatus() {
        val focus = vn.justindo.tv.player.TorrentEngine.buildSeekFocusPriorities(
            totalPieces = 100,
            firstPiece = 0,
            lastPiece = 99,
            targetPiece = 50
        )
        assertEquals(org.libtorrent4j.Priority.SIX, focus[0])
        assertEquals(org.libtorrent4j.Priority.IGNORE, focus[20])
        assertEquals(org.libtorrent4j.Priority.TOP_PRIORITY, focus[50])
        assertEquals(org.libtorrent4j.Priority.TOP_PRIORITY, focus[51])
        assertEquals(org.libtorrent4j.Priority.SIX, focus[52])
        assertEquals(org.libtorrent4j.Priority.SIX, focus[53])
        assertEquals(org.libtorrent4j.Priority.SIX, focus[54])
        assertEquals(org.libtorrent4j.Priority.SIX, focus[55])
        assertEquals(org.libtorrent4j.Priority.DEFAULT, focus[60])
        assertEquals(org.libtorrent4j.Priority.LOW, focus[75])
        assertEquals(org.libtorrent4j.Priority.SIX, focus[98])
        assertEquals(org.libtorrent4j.Priority.SIX, focus[99])

        assertTrue(
            vn.justindo.tv.player.TorrentEngine.isMetadataProbeRange(
                ranged = true, hasExplicitEnd = true, start = 0L, end = 65_535L, totalSize = 500_000_000L
            )
        )
        assertTrue(
            vn.justindo.tv.player.TorrentEngine.isMetadataProbeRange(
                ranged = true, hasExplicitEnd = false, start = 499_500_000L, end = 499_999_999L, totalSize = 500_000_000L
            )
        )
        assertTrue(
            vn.justindo.tv.player.TorrentEngine.isMetadataProbeRange(
                ranged = true, hasExplicitEnd = false, start = 497_000_000L, end = 499_999_999L, totalSize = 500_000_000L
            )
        )
        assertTrue(
            vn.justindo.tv.player.TorrentEngine.isMetadataProbeRange(
                ranged = true, hasExplicitEnd = false, start = 1_994_000_000L, end = 1_999_999_999L, totalSize = 2_000_000_000L
            )
        )
        assertFalse(
            vn.justindo.tv.player.TorrentEngine.isMetadataProbeRange(
                ranged = true, hasExplicitEnd = false, start = 200_000_000L, end = 499_999_999L, totalSize = 500_000_000L
            )
        )
        assertFalse(
            vn.justindo.tv.player.TorrentEngine.isMetadataProbeRange(
                ranged = false, hasExplicitEnd = false, start = 0L, end = 10_000_000L, totalSize = 10_000_001L
            )
        )

        assertFalse(
            vn.justindo.tv.player.TorrentEngine.isWeakTorrentStatus(
                elapsedSinceStartMs = 120_000L, waitElapsedMs = 1_500L, peers = 3, rateMb = 0.0, totalPayloadBytes = 50L * 1024L * 1024L
            )
        )
        assertTrue(
            vn.justindo.tv.player.TorrentEngine.isWeakTorrentStatus(
                elapsedSinceStartMs = 120_000L, waitElapsedMs = 11_000L, peers = 8, rateMb = 0.05, totalPayloadBytes = 50L * 1024L * 1024L
            )
        )
        assertFalse(
            vn.justindo.tv.player.TorrentEngine.isWeakTorrentStatus(
                elapsedSinceStartMs = 120_000L, waitElapsedMs = 11_000L, peers = 8, rateMb = 1.5, totalPayloadBytes = 50L * 1024L * 1024L
            )
        )
        assertTrue(
            vn.justindo.tv.player.TorrentEngine.isWeakTorrentStatus(
                elapsedSinceStartMs = 16_000L, waitElapsedMs = 0L, peers = 2, rateMb = 0.05, totalPayloadBytes = 0L
            )
        )
    }

    @Test
    fun testDeferredSubtitleHotReloadGuard() {
        assertEquals(45, vn.justindo.tv.player.PlayerActivity.deferredSubtitleCandidateTier(true, "addon", 500))
        assertEquals(44, vn.justindo.tv.player.PlayerActivity.deferredSubtitleCandidateTier(false, "stream", 0))
        assertEquals(40, vn.justindo.tv.player.PlayerActivity.deferredSubtitleCandidateTier(false, "addon", 1200))
        assertEquals(20, vn.justindo.tv.player.PlayerActivity.deferredSubtitleCandidateTier(false, "addon", 0))
        assertEquals(0, vn.justindo.tv.player.PlayerActivity.deferredSubtitleCandidateTier(false, "addon", -2000))

        assertFalse(
            vn.justindo.tv.player.PlayerActivity.shouldHotReloadDeferredSub(
                isTorrent = true, firstFrameRendered = false, playbackStateReady = false,
                candidateTier = 45, appliedAutoSubTier = 0
            )
        )
        assertFalse(
            vn.justindo.tv.player.PlayerActivity.shouldHotReloadDeferredSub(
                isTorrent = true, firstFrameRendered = true, playbackStateReady = true,
                candidateTier = 20, appliedAutoSubTier = 35
            )
        )
        assertTrue(
            vn.justindo.tv.player.PlayerActivity.shouldHotReloadDeferredSub(
                isTorrent = true, firstFrameRendered = true, playbackStateReady = true,
                candidateTier = 45, appliedAutoSubTier = 35
            )
        )
        assertFalse(
            vn.justindo.tv.player.PlayerActivity.shouldHotReloadDeferredSub(
                isTorrent = true, firstFrameRendered = true, playbackStateReady = true,
                candidateTier = 45, appliedAutoSubTier = 50
            )
        )
    }

    @Test
    fun testSubAutoSyncResultAndInferMediaMimeType() {
        val json = JSONObject(
            """
            {
              "status": "ok",
              "delaySec": -2.45,
              "scale": 1.0427,
              "score": 0.82,
              "byWords": false,
              "speedAdjusted": true,
              "referenceLabel": "English · OpenSubtitles PRO",
              "syncedPath": "/data/cache/subsync_123.srt"
            }
            """.trimIndent()
        )
        val parsed = vn.justindo.tv.core.SubAutoSyncResult.fromJson(json)
        assertEquals("ok", parsed.status)
        assertEquals(-2.45, parsed.delaySec, 0.001)
        assertTrue(parsed.speedAdjusted)
        assertEquals("/data/cache/subsync_123.srt", parsed.syncedPath)

        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            vn.justindo.tv.player.PlayerActivity.inferMediaMimeType("https://justin-vn-streams.docaophuc2004.workers.dev/clean/m3u8?u=https%3A%2F%2Fcdn.example%2Findex.m3u8")
        )
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            vn.justindo.tv.player.PlayerActivity.inferMediaMimeType("https://cdn.example/master.m3u8?token=1")
        )
        assertNull(
            vn.justindo.tv.player.PlayerActivity.inferMediaMimeType("https://cdn.example/movie.mp4")
        )
    }
}
