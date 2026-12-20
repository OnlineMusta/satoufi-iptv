package com.satoufi.iptv

/**
 * تصنيف عناصر M3U بصرامة حتى لا تظهر القنوات في قسمي الأفلام/المسلسلات.
 * اسم المجموعة وحده لا يكفي: قوائم القنوات المفتوحة فيها مجموعات مثل
 * "Movies" و"Series" لكنها قنوات بث مباشر (.m3u8).
 * نعتمد على رابط التشغيل نفسه: مسارات Xtream القياسية /movie/ و/series/
 * أو امتدادات ملفات فيديو، أو نمط S01E02 للحلقات.
 */
object M3uClassify {
    private val vodExt = listOf(".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm", ".m4v")
    private val episodePattern = Regex("""(?i)\bS\d{1,2}\s?E\d{1,3}\b""")

    fun classify(name: String, group: String, url: String): Section {
        val u = url.lowercase().substringBefore('?')
        val g = group.lowercase()
        val isLiveStream = u.endsWith(".m3u8") || u.endsWith(".ts") || u.contains("/live/")
        return when {
            u.contains("/series/") -> Section.SERIES
            u.contains("/movie/") -> Section.VOD
            episodePattern.containsMatchIn(name) || episodePattern.containsMatchIn(url) -> Section.SERIES
            vodExt.any { u.endsWith(it) } -> {
                // ملف فيديو: مسلسل إن دلّت المجموعة على ذلك، وإلا فيلم
                if (listOf("series", "مسلسل", "مسلسلات").any { g.contains(it) }) Section.SERIES
                else Section.VOD
            }
            // بث مباشر صريح يبقى قناة مهما كان اسم المجموعة
            isLiveStream -> Section.LIVE
            else -> Section.LIVE
        }
    }
}
