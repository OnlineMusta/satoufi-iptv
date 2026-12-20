package com.satoufi.iptv

import java.security.MessageDigest

/**
 * منطق نقي (بدون أندرويد) قابل لاختبارات JVM: النماذج، تطبيع البحث العربي،
 * إزالة التكرار، تحليل M3U مع الترويسات، EPG، وسياسات إعادة الاتصال/البفر.
 * ملف Data.kt يضيف التخزين والشبكة فوق هذه النماذج.
 */

enum class Section { LIVE, VOD, SERIES }

data class Profile(
    val name: String,
    val type: String, // xtream | m3u
    val server: String = "",
    val username: String = "",
    val password: String = "",
    val m3uUrl: String = ""
) {
    /** بصمة حساب ثابتة لربط المفضلة/التقدم/الأخيرة بالحساب دون حفظ كلمة المرور في المفتاح. */
    fun fingerprint(): String {
        val raw = if (type == "m3u") "m3u|$m3uUrl" else "xtream|${server.trim().trimEnd('/')}|$username"
        return sha256Hex(raw).take(16)
    }
}

data class Category(val id: String, val name: String)

data class Item(
    val id: String,
    val name: String,
    val icon: String,
    val categoryId: String,
    val section: Section,
    val streamUrl: String,
    val ext: String = "",
    val rating: String = "",
    val plot: String = "",
    val year: String = "",
    val genre: String = "",
    val duration: String = "",
    val backdrop: String = "",
    /** معرف EPG: epg_channel_id من Xtream أو tvg-id من M3U */
    val epgId: String = "",
    /** ترويسات لكل قناة من M3U (Referer/User-Agent/Cookie...) */
    val headers: Map<String, String> = emptyMap()
) {
    fun key() = "${section.name}:$id:$streamUrl"
}

data class Episode(
    val id: String, val title: String, val season: Int, val num: Int,
    val ext: String, val icon: String
)

// ---------- إزالة التكرار وتطبيع المعرفات (منع انهيار مفاتيح Lazy المكررة) ----------

/** تطبيع معرف تصنيف: قصّ، وتحويل الفراغ/"null" لمعرف مشتق من الاسم حتى لا تتصادم المفاتيح. */
fun normalizeCategoryId(raw: String?, name: String): String {
    val v = raw?.trim().orEmpty()
    if (v.isNotEmpty() && !v.equals("null", true)) return v
    val n = name.trim().ifBlank { "عام" }
    return "name:" + sha256Hex(n.lowercase()).take(12)
}

fun dedupeCategories(cats: List<Category>): List<Category> {
    val seen = LinkedHashMap<String, Category>()
    for (c in cats) {
        val id = if (c.id == "all") "all" else normalizeCategoryId(c.id, c.name)
        if (!seen.containsKey(id)) seen[id] = Category(id, c.name.trim().ifBlank { "عام" })
    }
    return seen.values.toList()
}

/** إزالة عناصر مكررة بمفتاح Lazy نفسه مع الحفاظ على أول ظهور وترتيب القائمة. */
fun dedupeItems(items: List<Item>): List<Item> {
    val seen = HashSet<String>(items.size * 2)
    val out = ArrayList<Item>(items.size)
    for (it in items) if (seen.add(it.key())) out.add(it)
    return out
}

fun dedupeEpisodes(eps: List<Episode>): List<Episode> {
    val seen = HashSet<String>()
    return eps.filter { seen.add("${it.season}:${it.num}:${it.id}") }
        .sortedWith(compareBy({ it.season }, { it.num }))
}

// ---------- تطبيع البحث العربي ----------

private val arabicDiacritics = Regex("[\\u064B-\\u0652\\u0670\\u0640]")

/**
 * تطبيع للبحث: همزات (أإآ→ا، ؤ→و، ئ→ي)، ة→ه، ى→ي، إزالة التشكيل والتطويل،
 * أرقام عربية مشرقية→غربية، حروف صغيرة، ومسافات موحدة.
 */
fun normalizeArabic(s: String): String {
    if (s.isBlank()) return ""
    val noMarks = arabicDiacritics.replace(s, "")
    val sb = StringBuilder(noMarks.length)
    for (ch in noMarks) {
        sb.append(
            when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                'ؤ' -> 'و'
                'ئ', 'ى' -> 'ي'
                'ة' -> 'ه'
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                else -> ch.lowercaseChar()
            }
        )
    }
    return sb.toString().replace(Regex("\\s+"), " ").trim()
}

fun matchesQuery(normalizedName: String, normalizedQuery: String): Boolean =
    normalizedQuery.isEmpty() || normalizedName.contains(normalizedQuery)

// ---------- Base64 نقي (عناوين EPG في Xtream غالبًا base64) ----------

private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

/** فك base64 إلى نص UTF-8؛ يرجع null إن لم يكن النص base64 صالحًا/مقروءًا. */
fun decodeBase64Utf8(s: String): String? {
    val t = s.trim()
    if (t.length < 4 || t.length % 4 == 1) return null
    // عناوين عادية فيها مسافات/عربي ليست base64
    if (t.any { it !in B64 && it != '=' && it != '-' && it != '_' }) return null
    val clean = t.replace('-', '+').replace('_', '/').trimEnd('=')
    if (clean.isEmpty()) return null
    val out = ArrayList<Byte>(clean.length * 3 / 4)
    var acc = 0; var bits = 0
    for (ch in clean) {
        val v = B64.indexOf(ch)
        if (v < 0) return null
        acc = (acc shl 6) or v; bits += 6
        if (bits >= 8) {
            bits -= 8
            out.add(((acc shr bits) and 0xFF).toByte())
        }
    }
    if (out.isEmpty()) return null
    val bytes = ByteArray(out.size) { out[it] }
    val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return null
    // رفض النتائج المشوّهة (حروف تحكم/استبدال كثيرة)
    if (text.any { it == '�' || (it.code < 32 && it != '\n' && it != '\t') }) return null
    return text.trim().ifBlank { null }
}

/** عنوان EPG: جرّب فك base64، وإلا النص كما هو. */
fun epgTitle(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    // لا نفك نصًا فيه مسافات أو عربي؛ base64 الحقيقي بلا مسافات عادة
    if (!t.contains(' ') && t.length >= 8) decodeBase64Utf8(t)?.let { return it }
    return t
}

// ---------- EPG ----------

data class EpgProgram(val title: String, val description: String, val startSec: Long, val endSec: Long)

data class EpgRaw(
    val title: String, val description: String,
    val startTimestamp: Long, val stopTimestamp: Long,
    val startText: String = "", val endText: String = ""
)

/** تحويل "yyyy-MM-dd HH:mm:ss" (بتوقيت السيرفر كما هو) إلى ثوانٍ تقريبية للمقارنة النسبية فقط. */
fun parseEpgDateTimeSec(s: String): Long {
    val m = Regex("""(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})(?::(\d{2}))?""").find(s.trim()) ?: return 0
    val (y, mo, d, h, mi, sec) = m.destructured
    // أيام منذ 1970 بخوارزمية مدنية (بدون منطقة زمنية؛ للمقارنة/الترتيب فقط عند غياب timestamp)
    val yy = y.toInt() - if (mo.toInt() <= 2) 1 else 0
    val era = Math.floorDiv(yy, 400)
    val yoe = yy - era * 400
    val mp = (mo.toInt() + 9) % 12
    val doy = (153 * mp + 2) / 5 + d.toInt() - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    val days = era * 146097L + doe - 719468L
    return days * 86400 + h.toInt() * 3600 + mi.toInt() * 60 + (sec.toIntOrNull() ?: 0)
}

fun parseEpgPrograms(raw: List<EpgRaw>): List<EpgProgram> =
    raw.map { r ->
        val start = if (r.startTimestamp > 0) r.startTimestamp else parseEpgDateTimeSec(r.startText)
        val end = if (r.stopTimestamp > 0) r.stopTimestamp else parseEpgDateTimeSec(r.endText)
        EpgProgram(epgTitle(r.title), epgTitle(r.description), start, end)
    }.filter { it.title.isNotBlank() }
        .sortedBy { it.startSec }

/** الآن/التالي عند لحظة معينة (ثوانٍ). إن لم يوجد جارٍ، الآن=null والتالي أول قادم. */
fun epgNowNext(programs: List<EpgProgram>, nowSec: Long): Pair<EpgProgram?, EpgProgram?> {
    if (programs.isEmpty()) return null to null
    val sorted = programs.sortedBy { it.startSec }
    val current = sorted.lastOrNull { it.startSec <= nowSec && (it.endSec <= 0 || nowSec < it.endSec) }
    val next = sorted.firstOrNull { it.startSec > nowSec }
    return current to next
}

// ---------- سياسات الشبكة/إعادة الاتصال ----------

/** أخطاء HTTP لا تستحق إعادة محاولة (بيانات/صلاحية/غير موجود) عدا 408/429. */
fun isFatalHttp(code: Int): Boolean = code in 400..499 && code != 408 && code != 429

/** تأخير إعادة الاتصال التصاعدي مع سقف. */
fun reconnectBackoffMs(attempt: Int): Long =
    (1200L * attempt.coerceAtLeast(1)).coerceAtMost(8000L)

/** تصفير عداد المحاولات فقط بعد تشغيل مستقر متواصل (لا عند كل READY). */
fun shouldResetReconnectAttempts(stablePlayingMs: Long): Boolean = stablePlayingMs >= 45_000L

const val MAX_RECONNECT_ATTEMPTS = 8

// ---------- أوضاع البفر ----------

data class BufferProfile(
    val minBufferMs: Int, val maxBufferMs: Int,
    val bufferForPlaybackMs: Int, val bufferForPlaybackAfterRebufferMs: Int,
    val targetBufferBytes: Int, val backBufferMs: Int
)

/** mode: 0 سريع، 1 متوازن، 2 مستقر. المباشر والعند-الطلب بملفات مختلفة. */
fun bufferProfile(mode: Int, isLive: Boolean): BufferProfile = when {
    isLive && mode == 0 -> BufferProfile(10_000, 30_000, 1_000, 2_000, 24 * 1024 * 1024, 0)
    isLive && mode == 2 -> BufferProfile(30_000, 60_000, 2_500, 5_000, 64 * 1024 * 1024, 0)
    isLive -> BufferProfile(20_000, 45_000, 1_500, 3_500, 48 * 1024 * 1024, 0)
    mode == 0 -> BufferProfile(10_000, 40_000, 1_000, 2_000, 32 * 1024 * 1024, 15_000)
    mode == 2 -> BufferProfile(25_000, 90_000, 2_500, 5_000, 96 * 1024 * 1024, 60_000)
    else -> BufferProfile(15_000, 60_000, 1_500, 3_000, 64 * 1024 * 1024, 30_000)
}

// ---------- PIN / تجزئة ----------

fun sha256Hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

fun pinHash(pin: String, salt: String): String = sha256Hex("$salt:$pin")

/** هل يوحي اسم التصنيف/العنصر بمحتوى للبالغين (للقفل الأبوي الاختياري)؟ */
fun looksAdult(text: String): Boolean {
    val t = text.lowercase()
    return listOf("adult", "xxx", "+18", "18+", "للكبار", "بالغين").any { t.contains(it) }
}

// ---------- تحليل M3U (مع tvg-id وترويسات لكل قناة) ----------

object M3u {
    private fun attr(line: String, name: String): String =
        Regex("""$name="([^"]*)"""").find(line)?.groupValues?.get(1)?.trim() ?: ""

    /** ترويسات من #EXTVLCOPT:key=value و#KODIPROP:key=value (http-referrer/http-user-agent/http-cookie...). */
    fun parseHeaderLine(line: String, into: MutableMap<String, String>) {
        val body = line.substringAfter(':', "").trim()
        val eq = body.indexOf('=')
        if (eq <= 0) return
        val key = body.substring(0, eq).trim().lowercase()
        val value = body.substring(eq + 1).trim()
        if (value.isEmpty()) return
        val header = when (key) {
            "http-referrer", "http-referer", "referrer", "referer" -> "Referer"
            "http-user-agent", "user-agent" -> "User-Agent"
            "http-cookie", "cookie" -> "Cookie"
            "http-origin", "origin" -> "Origin"
            else -> return
        }
        into[header] = value
    }

    fun parse(text: String): Triple<List<Category>, Map<Section, List<Item>>, Map<Section, List<Category>>> {
        val live = mutableListOf<Item>(); val vod = mutableListOf<Item>(); val series = mutableListOf<Item>()
        val cats = mutableMapOf<Section, LinkedHashMap<String, Category>>()
        Section.values().forEach { cats[it] = linkedMapOf("all" to Category("all", "الكل")) }
        var name = ""; var logo = ""; var group = "عام"; var tvgId = ""
        var headers = mutableMapOf<String, String>()
        var idx = 0
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF") -> {
                    name = line.substringAfterLast(",").trim()
                    logo = attr(line, "tvg-logo")
                    tvgId = attr(line, "tvg-id")
                    group = attr(line, "group-title").ifBlank { "عام" }
                    headers = mutableMapOf()
                }
                line.startsWith("#EXTVLCOPT", true) || line.startsWith("#KODIPROP", true) ->
                    parseHeaderLine(line, headers)
                line.isNotEmpty() && !line.startsWith("#") -> {
                    // بعض القوائم تلحق الترويسات بالرابط نفسه: url|Referer=...|User-Agent=...
                    var url = line
                    val pipe = line.indexOf('|')
                    if (pipe > 0) {
                        url = line.substring(0, pipe).trim()
                        line.substring(pipe + 1).split('|').forEach { part ->
                            val eq = part.indexOf('=')
                            if (eq > 0) {
                                val k = part.substring(0, eq).trim()
                                val v = part.substring(eq + 1).trim()
                                if (v.isNotEmpty() && k.lowercase() in
                                    listOf("referer", "referrer", "user-agent", "cookie", "origin")
                                ) headers[if (k.equals("referrer", true)) "Referer" else k] = v
                            }
                        }
                    }
                    val section = M3uClassify.classify(name, group, url)
                    val catId = normalizeCategoryId(group, group)
                    cats[section]!!.putIfAbsent(catId, Category(catId, group))
                    val item = Item(
                        "m3u${idx++}", name.ifBlank { "قناة" }, logo, catId, section, url,
                        epgId = tvgId, headers = headers.toMap()
                    )
                    when (section) {
                        Section.LIVE -> live.add(item)
                        Section.VOD -> vod.add(item)
                        Section.SERIES -> series.add(item)
                    }
                    name = ""; logo = ""; group = "عام"; tvgId = ""; headers = mutableMapOf()
                }
            }
        }
        val bySection = mapOf(
            Section.LIVE to dedupeItems(live),
            Section.VOD to dedupeItems(vod),
            Section.SERIES to dedupeItems(series)
        )
        val catsBySection = cats.mapValues { dedupeCategories(it.value.values.toList()) }
        return Triple(catsBySection[Section.LIVE] ?: emptyList(), bySection, catsBySection)
    }
}
