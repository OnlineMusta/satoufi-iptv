package com.satoufi.iptv

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom

// النماذج والمنطق النقي في Logic.kt؛ هنا التخزين والشبكة وXtream وEPG.

fun Profile.toJson(): JSONObject = JSONObject().apply {
    put("name", name); put("type", type); put("server", server)
    put("username", username); put("password", password); put("m3uUrl", m3uUrl)
}

fun profileFromJson(o: JSONObject) = Profile(
    o.optString("name"), o.optString("type", "xtream"), o.optString("server"),
    o.optString("username"), o.optString("password"), o.optString("m3uUrl")
)

class HttpException(val code: Int, message: String = "HTTP $code") : RuntimeException(message)

class Store(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("satoufi", Context.MODE_PRIVATE)

    /**
     * بصمة الحساب الحالي لربط المفضلة/التقدم/الأخيرة/التصنيفات المخفية بالحساب.
     * البيانات القديمة (قبل 2.0) بلا بادئة تبقى مقروءة لأي حساب (ترحيل آمن)،
     * والكتابة الجديدة دائمًا ببادئة الحساب.
     */
    @Volatile var accountId: String = ""

    private fun scoped(key: String) = if (accountId.isBlank()) key else "acct:$accountId|$key"
    private fun unscoped(key: String): String? = when {
        accountId.isNotBlank() && key.startsWith("acct:$accountId|") -> key.substringAfter('|')
        key.startsWith("acct:") -> null // حساب آخر
        else -> key // قديم بلا بادئة
    }

    // ---- ملفات الحسابات (قراءة آمنة: JSON تالف لا ينهار) ----
    fun profiles(): List<Profile> = runCatching {
        val arr = JSONArray(p.getString("profiles", "[]") ?: "[]")
        val out = mutableListOf<Profile>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(profileFromJson(it)) }
        out
    }.getOrDefault(emptyList())

    fun saveProfile(profile: Profile) {
        val list = profiles().filter { it.name != profile.name }.toMutableList()
        list.add(0, profile)
        val arr = JSONArray(); list.forEach { arr.put(it.toJson()) }
        p.edit().putString("profiles", arr.toString()).putString("lastProfile", profile.name).apply()
    }

    fun deleteProfile(name: String) {
        val arr = JSONArray(); profiles().filter { it.name != name }.forEach { arr.put(it.toJson()) }
        val e = p.edit().putString("profiles", arr.toString())
        if (p.getString("lastProfile", null) == name) e.remove("lastProfile")
        e.apply()
    }

    fun lastProfile(): Profile? {
        val n = p.getString("lastProfile", null) ?: return null
        return profiles().firstOrNull { it.name == n }
    }

    // ---- المفضلة (مرتبطة بالحساب + توافق قديم) ----
    fun favorites(): Set<String> = runCatching {
        (p.getStringSet("favorites", emptySet()) ?: emptySet())
            .mapNotNull { unscoped(it) }.toSet()
    }.getOrDefault(emptySet())

    fun toggleFavorite(key: String): Set<String> {
        val raw = (p.getStringSet("favorites", emptySet()) ?: emptySet()).toMutableSet()
        val isFav = raw.contains(scoped(key)) || raw.contains(key)
        if (isFav) { raw.remove(scoped(key)); raw.remove(key) } else raw.add(scoped(key))
        p.edit().putStringSet("favorites", raw).apply()
        return favorites()
    }

    // ---- متابعة المشاهدة ----
    fun saveProgress(item: Item, pos: Long, dur: Long) {
        if (item.section == Section.LIVE || pos < 5000) return
        if (dur > 0 && pos > dur - 10000) { clearProgress(item.key()); return }
        val all = progressRaw().toMutableMap()
        all[scoped(item.key())] = JSONObject().apply {
            put("name", item.name); put("icon", item.icon); put("url", item.streamUrl)
            put("section", item.section.name); put("id", item.id); put("pos", pos); put("dur", dur)
            put("ts", System.currentTimeMillis()); put("epgId", item.epgId)
        }
        writeProgress(all)
    }

    private fun progressRaw(): Map<String, JSONObject> = runCatching {
        val obj = JSONObject(p.getString("progress", "{}") ?: "{}")
        val out = mutableMapOf<String, JSONObject>()
        obj.keys().forEach { k -> obj.optJSONObject(k)?.let { out[k] = it } }
        out
    }.getOrDefault(emptyMap())

    private fun writeProgress(all: Map<String, JSONObject>) {
        val obj = JSONObject()
        all.entries.sortedByDescending { it.value.optLong("ts") }.take(120)
            .forEach { obj.put(it.key, it.value) }
        p.edit().putString("progress", obj.toString()).apply()
    }

    /** تقدم الحساب الحالي فقط، بمفاتيح بلا بادئة (متوافق مع واجهة 1.x). */
    fun progressAll(): Map<String, JSONObject> {
        val out = LinkedHashMap<String, JSONObject>()
        // القديم أولًا ثم الخاص بالحساب يطغى عليه
        for ((k, v) in progressRaw()) {
            val u = unscoped(k) ?: continue
            if (k == u) out[u] = v
        }
        for ((k, v) in progressRaw()) {
            val u = unscoped(k) ?: continue
            if (k != u) out[u] = v
        }
        return out
    }

    fun progressFor(key: String): Long = progressAll()[key]?.optLong("pos", 0) ?: 0

    fun clearProgress(key: String) {
        val all = progressRaw().toMutableMap()
        all.remove(scoped(key)); all.remove(key)
        writeProgress(all)
    }

    // ---- آخر القنوات المشاهدة ----
    fun addRecentChannel(item: Item) {
        if (item.section != Section.LIVE) return
        val list = recentChannels().filter { it.key() != item.key() }.toMutableList()
        list.add(0, item)
        val arr = JSONArray()
        list.take(24).forEach { i ->
            arr.put(JSONObject().apply {
                put("id", i.id); put("name", i.name); put("icon", i.icon)
                put("cat", i.categoryId); put("url", i.streamUrl); put("epgId", i.epgId)
                put("headers", JSONObject(i.headers))
            })
        }
        p.edit().putString("recent:" + accountId, arr.toString()).apply()
    }

    fun recentChannels(): List<Item> = runCatching {
        val arr = JSONArray(p.getString("recent:" + accountId, "[]") ?: "[]")
        val out = mutableListOf<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val headers = mutableMapOf<String, String>()
            o.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            out.add(
                Item(
                    o.optString("id"), o.optString("name"), o.optString("icon"),
                    o.optString("cat", "all"), Section.LIVE, o.optString("url"),
                    epgId = o.optString("epgId"), headers = headers
                )
            )
        }
        dedupeItems(out.filter { it.streamUrl.isNotBlank() })
    }.getOrDefault(emptyList())

    // ---- تصنيفات مخفية (لكل حساب) ----
    fun hiddenCategories(): Set<String> =
        p.getStringSet("hiddenCats:" + accountId, emptySet()) ?: emptySet()

    fun setCategoryHidden(section: Section, catId: String, hidden: Boolean) {
        val s = hiddenCategories().toMutableSet()
        val k = "${section.name}:$catId"
        if (hidden) s.add(k) else s.remove(k)
        p.edit().putStringSet("hiddenCats:" + accountId, s).apply()
    }

    // ---- قفل أبوي PIN (مجزأ مع ملح، لا يُحفظ صريحًا) ----
    fun hasPin(): Boolean = !p.getString("pinHash", null).isNullOrBlank()

    fun setPin(pin: String?) {
        if (pin.isNullOrBlank()) {
            p.edit().remove("pinHash").remove("pinSalt").apply(); return
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        p.edit().putString("pinSalt", salt).putString("pinHash", pinHash(pin, salt)).apply()
    }

    fun checkPin(pin: String): Boolean {
        val salt = p.getString("pinSalt", null) ?: return false
        val hash = p.getString("pinHash", null) ?: return false
        return pinHash(pin, salt) == hash
    }

    // ---- إعدادات ----
    fun bufferMode(): Int = p.getInt("bufferMode", 1).coerceIn(0, 2)
    fun setBufferMode(v: Int) = p.edit().putInt("bufferMode", v.coerceIn(0, 2)).apply()
    fun resizeMode(): Int = p.getInt("resizeMode", 0)
    fun setResizeMode(v: Int) = p.edit().putInt("resizeMode", v).apply()
    fun orientationMode(): Int = p.getInt("orientationMode", 0) // 0 تلقائي، 1 أفقي، 2 طولي
    fun setOrientationMode(v: Int) = p.edit().putInt("orientationMode", v).apply()
    fun decoderMode(): Int = p.getInt("decoderMode", 0) // 0 عتادي/تلقائي، 1 برمجي مفضّل
    fun setDecoderMode(v: Int) = p.edit().putInt("decoderMode", v).apply()
    fun userAgent(): String = p.getString("userAgent", "")?.ifBlank { DEFAULT_UA } ?: DEFAULT_UA
    fun setUserAgent(v: String) = p.edit().putString("userAgent", v.trim()).apply()
    /** سقف الجودة: 0 تلقائي حسب الشاشة، 1 ‏1080p، 2 ‏4K */
    fun maxQuality(): Int = p.getInt("maxQuality", 0).coerceIn(0, 2)
    fun setMaxQuality(v: Int) = p.edit().putInt("maxQuality", v.coerceIn(0, 2)).apply()
    fun autoPip(): Boolean = p.getBoolean("autoPip", true)
    fun setAutoPip(v: Boolean) = p.edit().putBoolean("autoPip", v).apply()

    fun clearFavoritesAndHistory() {
        val rawFav = (p.getStringSet("favorites", emptySet()) ?: emptySet())
            .filter { unscoped(it) == null }.toSet()
        val rawProg = progressRaw().filterKeys { unscoped(it) == null }
        val e = p.edit().putStringSet("favorites", rawFav).remove("recent:" + accountId)
        e.apply()
        writeProgress(rawProg)
    }

    // ---- نسخ احتياطي (إعدادات + مفضلة + تقدم + أخيرة؛ بلا حسابات/كلمات مرور) ----
    fun exportBackup(): String {
        val o = JSONObject()
        o.put("app", "satoufi-iptv"); o.put("version", 2)
        o.put("exportedAt", System.currentTimeMillis())
        o.put("settings", JSONObject().apply {
            put("bufferMode", bufferMode()); put("resizeMode", resizeMode())
            put("orientationMode", orientationMode()); put("decoderMode", decoderMode())
            put("userAgent", userAgent()); put("maxQuality", maxQuality()); put("autoPip", autoPip())
        })
        o.put("favorites", JSONArray(favorites().toList()))
        val prog = JSONObject(); progressAll().forEach { (k, v) -> prog.put(k, v) }
        o.put("progress", prog)
        o.put("hiddenCategories", JSONArray(hiddenCategories().toList()))
        return o.toString(2)
    }

    /** استيراد؛ يرجع ملخصًا أو يرمي عند ملف غير صالح. لا يلمس الحسابات أبدًا. */
    fun importBackup(text: String): String {
        val o = JSONObject(text)
        if (o.optString("app") != "satoufi-iptv") throw RuntimeException("الملف ليس نسخة احتياطية لصطوفي IPTV")
        var favCount = 0; var progCount = 0
        o.optJSONObject("settings")?.let { s ->
            setBufferMode(s.optInt("bufferMode", bufferMode()))
            setResizeMode(s.optInt("resizeMode", resizeMode()))
            setOrientationMode(s.optInt("orientationMode", orientationMode()))
            setDecoderMode(s.optInt("decoderMode", decoderMode()))
            s.optString("userAgent").takeIf { it.isNotBlank() }?.let { setUserAgent(it) }
            setMaxQuality(s.optInt("maxQuality", maxQuality()))
            setAutoPip(s.optBoolean("autoPip", autoPip()))
        }
        o.optJSONArray("favorites")?.let { arr ->
            val raw = (p.getStringSet("favorites", emptySet()) ?: emptySet()).toMutableSet()
            for (i in 0 until arr.length()) {
                val k = arr.optString(i)
                if (k.isNotBlank()) { raw.add(scoped(k)); favCount++ }
            }
            p.edit().putStringSet("favorites", raw).apply()
        }
        o.optJSONObject("progress")?.let { prog ->
            val all = progressRaw().toMutableMap()
            prog.keys().forEach { k ->
                prog.optJSONObject(k)?.let { all[scoped(k)] = it; progCount++ }
            }
            writeProgress(all)
        }
        o.optJSONArray("hiddenCategories")?.let { arr ->
            val s = hiddenCategories().toMutableSet()
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { s.add(it) }
            p.edit().putStringSet("hiddenCats:" + accountId, s).apply()
        }
        return "تم الاستيراد: $favCount مفضلة، $progCount عنصر متابعة، والإعدادات"
    }

    companion object { const val DEFAULT_UA = "SatoufiIPTV/2.0 (Android)" }
}

object Http {
    @Volatile var userAgent: String = Store.DEFAULT_UA

    /**
     * GET مع إعادة محاولة للأخطاء العابرة فقط (شبكة/5xx/408/429) حتى محاولتين إضافيتين.
     * أخطاء 4xx الأخرى فورية. مهلة اتصال قصيرة ومهلة قراءة حسب الطلب.
     */
    fun get(url: String, readTimeoutMs: Int = 20000): String {
        var last: Exception? = null
        repeat(3) { attempt ->
            var conn: HttpURLConnection? = null
            try {
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = readTimeoutMs
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept", "*/*")
                conn.instanceFollowRedirects = true
                val code = conn.responseCode
                if (code !in 200..299) throw HttpException(code)
                BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { return it.readText() }
            } catch (e: HttpException) {
                if (isFatalHttp(e.code)) throw e
                last = e
            } catch (e: Exception) {
                last = e
            } finally {
                runCatching { conn?.disconnect() }
            }
            if (attempt < 2) Thread.sleep(700L * (attempt + 1))
        }
        throw last ?: RuntimeException("network")
    }
}

class Xtream(private val profile: Profile) {
    private val base = profile.server.trim().trimEnd('/')
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun api(action: String? = null, extra: String = ""): String {
        var u = "$base/player_api.php?username=${enc(profile.username)}&password=${enc(profile.password)}"
        if (action != null) u += "&action=$action"
        if (extra.isNotEmpty()) u += extra
        return u
    }

    fun auth(): JSONObject {
        val o = JSONObject(Http.get(api(), 15000))
        val user = o.optJSONObject("user_info") ?: throw RuntimeException("بيانات الدخول غير صحيحة")
        if (user.optInt("auth", 0) != 1) throw RuntimeException("بيانات الدخول غير صحيحة أو الاشتراك منتهٍ")
        return o
    }

    private fun categories(action: String): List<Category> {
        val arr = JSONArray(Http.get(api(action), 20000))
        val out = mutableListOf(Category("all", "الكل"))
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("category_name").trim().ifBlank { "عام" }
            out.add(Category(normalizeCategoryId(o.optString("category_id"), name), name))
        }
        return dedupeCategories(out)
    }

    fun liveCategories() = categories("get_live_categories")
    fun vodCategories() = categories("get_vod_categories")
    fun seriesCategories() = categories("get_series_categories")

    fun liveStreams(): List<Item> {
        val arr = JSONArray(Http.get(api("get_live_streams"), 45000))
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("stream_id").trim()
            if (id.isBlank()) continue
            // بعض السيرفرات تخلط الأنواع؛ لا نقبل في البث المباشر إلا live
            val st = o.optString("stream_type")
            if (st.isNotBlank() && st != "live") continue
            val name = o.optString("name").trim().ifBlank { "قناة $id" }
            out.add(
                Item(
                    id, name, o.optString("stream_icon"),
                    normalizeCategoryId(o.optString("category_id"), name), Section.LIVE,
                    "$base/live/${enc(profile.username)}/${enc(profile.password)}/$id.m3u8",
                    epgId = o.optString("epg_channel_id").trim()
                )
            )
        }
        return dedupeItems(out)
    }

    fun vodStreams(): List<Item> {
        val arr = JSONArray(Http.get(api("get_vod_streams"), 45000))
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("stream_id").trim()
            if (id.isBlank()) continue
            // لا نقبل في الأفلام إلا VOD فعليًا (movie) حتى لا تتسرب القنوات
            val st = o.optString("stream_type")
            if (st.isNotBlank() && st != "movie" && st != "vod") continue
            val ext = o.optString("container_extension", "mp4").ifBlank { "mp4" }
            val name = o.optString("name").trim().ifBlank { "فيلم $id" }
            out.add(
                Item(
                    id, name, o.optString("stream_icon"),
                    normalizeCategoryId(o.optString("category_id"), name), Section.VOD,
                    "$base/movie/${enc(profile.username)}/${enc(profile.password)}/$id.$ext", ext,
                    rating = o.optString("rating").ifBlank { o.optString("rating_5based") }
                )
            )
        }
        return dedupeItems(out)
    }

    fun seriesList(): List<Item> {
        val arr = JSONArray(Http.get(api("get_series"), 45000))
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("series_id").trim()
            if (id.isBlank()) continue
            val backdrop = o.optJSONArray("backdrop_path")?.optString(0) ?: ""
            val name = o.optString("name").trim().ifBlank { "مسلسل $id" }
            out.add(
                Item(
                    id, name, o.optString("cover"),
                    normalizeCategoryId(o.optString("category_id"), name), Section.SERIES, "",
                    rating = o.optString("rating"),
                    plot = o.optString("plot"),
                    year = o.optString("releaseDate").take(4),
                    genre = o.optString("genre"),
                    backdrop = backdrop
                )
            )
        }
        return dedupeItems(out)
    }

    fun vodInfo(item: Item): Item {
        val o = JSONObject(Http.get(api("get_vod_info", "&vod_id=${enc(item.id)}"), 20000))
        val info = o.optJSONObject("info") ?: return item
        val backdrop = info.optJSONArray("backdrop_path")?.optString(0) ?: ""
        return item.copy(
            icon = info.optString("movie_image").ifBlank { item.icon },
            rating = info.optString("rating").ifBlank { item.rating },
            plot = info.optString("plot").ifBlank { info.optString("description") },
            year = info.optString("releasedate").take(4).ifBlank { info.optString("release_date").take(4) },
            genre = info.optString("genre"),
            duration = info.optString("duration"),
            backdrop = backdrop
        )
    }

    fun episodes(seriesId: String): List<Episode> {
        val o = JSONObject(Http.get(api("get_series_info", "&series_id=${enc(seriesId)}"), 30000))
        val eps = o.optJSONObject("episodes") ?: return emptyList()
        val out = mutableListOf<Episode>()
        eps.keys().forEach { seasonKey ->
            val arr = eps.optJSONArray(seasonKey) ?: return@forEach
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val id = e.optString("id").trim()
                if (id.isBlank()) continue
                out.add(
                    Episode(
                        id, e.optString("title"),
                        e.optInt("season", seasonKey.toIntOrNull() ?: 1),
                        e.optInt("episode_num", i + 1),
                        e.optString("container_extension", "mp4").ifBlank { "mp4" },
                        e.optJSONObject("info")?.optString("movie_image") ?: ""
                    )
                )
            }
        }
        return dedupeEpisodes(out)
    }

    fun episodeUrl(ep: Episode) =
        "$base/series/${enc(profile.username)}/${enc(profile.password)}/${ep.id}.${ep.ext}"

    /** EPG قصير لقناة واحدة عند الطلب فقط (لا جلب جماعي). */
    fun shortEpg(streamId: String, limit: Int = 6): List<EpgProgram> {
        val text = Http.get(api("get_short_epg", "&stream_id=${enc(streamId)}&limit=$limit"), 12000)
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val arr = o.optJSONArray("epg_listings") ?: return emptyList()
        val raw = mutableListOf<EpgRaw>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            raw.add(
                EpgRaw(
                    title = e.optString("title"),
                    description = e.optString("description"),
                    startTimestamp = e.optLong("start_timestamp", e.optLong("startTimestamp")),
                    stopTimestamp = e.optLong("stop_timestamp", e.optLong("stopTimestamp")),
                    startText = e.optString("start"),
                    endText = e.optString("end")
                )
            )
        }
        return parseEpgPrograms(raw)
    }
}

/** كاش EPG في الذاكرة بمهلة 20 دقيقة؛ مفتاحه بصمة الحساب + القناة. */
object EpgCache {
    private const val TTL_MS = 20 * 60 * 1000L
    private val cache = HashMap<String, Pair<Long, List<EpgProgram>>>()

    @Synchronized
    fun get(key: String): List<EpgProgram>? {
        val (ts, programs) = cache[key] ?: return null
        if (System.currentTimeMillis() - ts > TTL_MS) {
            cache.remove(key); return null
        }
        return programs
    }

    @Synchronized
    fun put(key: String, programs: List<EpgProgram>) {
        if (cache.size > 400) cache.clear()
        cache[key] = System.currentTimeMillis() to programs
    }
}
