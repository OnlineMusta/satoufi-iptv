package com.satoufi.iptv

import java.util.Base64

private var passed = 0
private var failed = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        passed++; println("PASS  $name")
    } else {
        failed++; println("FAIL  $name  $detail")
    }
}

private fun eq(name: String, actual: Any?, expected: Any?) =
    check(name, actual == expected, "expected=$expected actual=$actual")

fun main() {
    // ---- تصنيف M3U الصارم ----
    eq("classify live m3u8 in Movies group",
        M3uClassify.classify("Action TV", "Movies", "http://x/live/u/p/1.m3u8"), Section.LIVE)
    eq("classify xtream movie path",
        M3uClassify.classify("Film", "عام", "http://x/movie/u/p/9.mp4"), Section.VOD)
    eq("classify xtream series path",
        M3uClassify.classify("Ep", "عام", "http://x/series/u/p/9.mp4"), Section.SERIES)
    eq("classify S01E02",
        M3uClassify.classify("Show S01E02", "عام", "http://x/v/9.mp4"), Section.SERIES)
    eq("classify mp4 film",
        M3uClassify.classify("Film", "أفلام", "http://x/v/9.mp4"), Section.VOD)
    eq("classify ts live",
        M3uClassify.classify("Ch", "Series", "http://x/ch/1.ts"), Section.LIVE)

    // ---- تطبيع البحث العربي ----
    eq("normalize hamza/teh/alef-maqsura",
        normalizeArabic("الأخبارُ المدرسة على"), "الاخبار المدرسه علي")
    eq("normalize diacritics+tatweel", normalizeArabic("قنــاةٌ"), "قناه")
    eq("normalize eastern digits", normalizeArabic("قناة ١٢"), "قناه 12")
    check("search matches hamza variant",
        matchesQuery(normalizeArabic("الإخبارية"), normalizeArabic("الاخباريه")))
    check("search rejects different",
        !matchesQuery(normalizeArabic("رياضة"), normalizeArabic("أخبار")))

    // ---- إزالة التكرار وتطبيع التصنيفات ----
    val items = listOf(
        Item("1", "A", "", "5", Section.LIVE, "http://x/1.m3u8"),
        Item("1", "A duplicate", "", "5", Section.LIVE, "http://x/1.m3u8"),
        Item("2", "B", "", "5", Section.LIVE, "http://x/2.m3u8"),
        Item("1", "Same id other url", "", "5", Section.LIVE, "http://x/other.m3u8")
    )
    eq("dedupe items by lazy key", dedupeItems(items).size, 3)
    eq("dedupe keeps first", dedupeItems(items)[0].name, "A")
    val cats = dedupeCategories(
        listOf(
            Category("all", "الكل"), Category("5", "أخبار"),
            Category("5", "أخبار مكررة"), Category("", "رياضة"), Category("null", "رياضة")
        )
    )
    eq("dedupe categories", cats.size, 3)
    check("blank category id normalized stable",
        normalizeCategoryId("", "رياضة") == normalizeCategoryId(null, "رياضة"))
    check("category ids unique", cats.map { it.id }.distinct().size == cats.size)
    eq("dedupe episodes", dedupeEpisodes(
        listOf(Episode("9", "e1", 1, 1, "mp4", ""), Episode("9", "e1 dup", 1, 1, "mp4", ""))
    ).size, 1)

    // ---- EPG: base64 + الآن/التالي + توقيت نصي ----
    val arabicTitle = "نشرة الأخبار"
    val b64 = Base64.getEncoder().encodeToString(arabicTitle.toByteArray(Charsets.UTF_8))
    eq("epg base64 arabic title", epgTitle(b64), arabicTitle)
    eq("epg plain title untouched", epgTitle("Morning Show"), "Morning Show")
    eq("epg plain arabic untouched", epgTitle("برنامج الصباح"), "برنامج الصباح")
    val programs = parseEpgPrograms(
        listOf(
            EpgRaw(b64, "", 1000, 2000),
            EpgRaw("Next Show", "", 2000, 3000),
            EpgRaw("", "", 3000, 4000)
        )
    )
    eq("epg parse drops empty + decodes", programs.size, 2)
    eq("epg now", epgNowNext(programs, 1500).first?.title, arabicTitle)
    eq("epg next", epgNowNext(programs, 1500).second?.title, "Next Show")
    eq("epg before all: now null", epgNowNext(programs, 500).first, null)
    eq("epg before all: next first", epgNowNext(programs, 500).second?.title, arabicTitle)
    eq("epg datetime parse epoch", parseEpgDateTimeSec("1970-01-01 00:00:00"), 0L)
    eq("epg datetime parse day", parseEpgDateTimeSec("1970-01-02 01:00:00"), 90000L)
    val textPrograms = parseEpgPrograms(
        listOf(EpgRaw("Show", "", 0, 0, "2026-01-01 10:00:00", "2026-01-01 11:00:00"))
    )
    check("epg text times ordered", textPrograms[0].endSec - textPrograms[0].startSec == 3600L)

    // ---- M3U: tvg-id + ترويسات + تكرار ----
    val m3u = """
        #EXTM3U
        #EXTINF:-1 tvg-id="news1" tvg-logo="http://img/1.png" group-title="أخبار",قناة الأخبار
        #EXTVLCOPT:http-referrer=http://ref.example/
        #EXTVLCOPT:http-user-agent=MyAgent/1.0
        http://srv/live/1.m3u8
        #EXTINF:-1 tvg-id="news1" group-title="أخبار",قناة الأخبار مكررة
        http://srv/live/1.m3u8
        #EXTINF:-1 group-title="أفلام",فيلم
        http://srv/movie/9.mp4|Referer=http://pipe.example/|Cookie=abc=1
        #EXTINF:-1 group-title="عام",قناة بلا معرف
        #KODIPROP:http-cookie=session=xyz
        http://srv/live/2.m3u8
    """.trimIndent()
    val (_, bySection, catsBySection) = M3u.parse(m3u)
    eq("m3u live count after dedupe-by-url? (ids differ, both kept)",
        bySection[Section.LIVE]?.size, 3)
    val first = bySection[Section.LIVE]!!.first()
    eq("m3u tvg-id stored", first.epgId, "news1")
    eq("m3u referer header", first.headers["Referer"], "http://ref.example/")
    eq("m3u user-agent header", first.headers["User-Agent"], "MyAgent/1.0")
    val film = bySection[Section.VOD]!!.first()
    eq("m3u pipe referer", film.headers["Referer"], "http://pipe.example/")
    eq("m3u pipe cookie", film.headers["Cookie"], "abc=1")
    eq("m3u pipe stripped from url", film.streamUrl, "http://srv/movie/9.mp4")
    val kodiprop = bySection[Section.LIVE]!!.last()
    eq("m3u kodiprop cookie", kodiprop.headers["Cookie"], "session=xyz")
    check("m3u category ids unique",
        catsBySection.values.all { list -> list.map { it.id }.distinct().size == list.size })
    check("m3u item keys unique per section",
        bySection.values.all { list -> list.map { it.key() }.distinct().size == list.size })

    // ---- سياسات إعادة الاتصال/HTTP/البفر ----
    check("http 401 fatal", isFatalHttp(401))
    check("http 403 fatal", isFatalHttp(403))
    check("http 404 fatal", isFatalHttp(404))
    check("http 429 retryable", !isFatalHttp(429))
    check("http 500 retryable", !isFatalHttp(500))
    eq("backoff attempt1", reconnectBackoffMs(1), 1200L)
    eq("backoff capped", reconnectBackoffMs(20), 8000L)
    check("no reset before stable", !shouldResetReconnectAttempts(10_000))
    check("reset after stable 45s", shouldResetReconnectAttempts(45_000))
    eq("buffer live balanced min", bufferProfile(1, true).minBufferMs, 20_000)
    eq("buffer live balanced max", bufferProfile(1, true).maxBufferMs, 45_000)
    eq("buffer live stable max", bufferProfile(2, true).maxBufferMs, 60_000)
    check("buffer vod backBuffer", bufferProfile(1, false).backBufferMs > 0)
    check("buffer byte cap present", bufferProfile(2, false).targetBufferBytes in 1..(128 * 1024 * 1024))

    // ---- PIN / بصمة الحساب / قفل أبوي ----
    check("pin hash differs by salt", pinHash("1234", "a") != pinHash("1234", "b"))
    check("pin hash deterministic", pinHash("1234", "a") == pinHash("1234", "a"))
    check("pin hash not plain", !pinHash("1234", "a").contains("1234"))
    val p1 = Profile("a", "xtream", "http://s:8080/", "user", "secret1")
    val p2 = Profile("b", "xtream", "http://s:8080", "user", "secret2")
    eq("fingerprint ignores password/name", p1.fingerprint(), p2.fingerprint())
    check("fingerprint differs by user",
        p1.fingerprint() != Profile("a", "xtream", "http://s:8080", "other", "x").fingerprint())
    check("adult category detected", looksAdult("Adult +18"))
    check("normal category not adult", !looksAdult("أخبار"))

    println("----")
    println("passed=$passed failed=$failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
