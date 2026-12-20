package com.satoufi.iptv

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * نظام تصميم «صطوفي IPTV» v2.1 — مصدر واحد لكل رموز الواجهة.
 * موثّق في DESIGN.md بجذر المشروع. الألوان محسوبة بـ Adobe Leonardo
 * ومتحقق من تباينها بـ chroma.js (WCAG)، والمسافات من Open Props،
 * والأيقونات خطية بأسلوب Lucide (Outlined) عدا حالات التشغيل/المفضلة النشطة.
 * المرجع: نظام «المحتوى أولًا في الظلام» من مكتبة DESIGN.md (Spotify) مكيّفًا
 * لهوية برتقالية واحدة — بلا بنفسجي وبلا تدرجات زخرفية.
 */
object DS {
    // أسطح فحمية دافئة: الواجهة تتراجع والبوستر/القناة هي مصدر اللون
    val Bg = Color(0xFF100E0C)
    val Bg2 = Color(0xFF171410)
    val Card = Color(0xFF1E1A16)
    val CardHi = Color(0xFF292219)
    val Nav = Color(0xFF0C0A09)
    val Line = Color(0xFF3A322A)

    // نصوص دافئة ملوّنة من درجة السطح (لا رمادي صِرف) — تباين على Bg:
    val TextPrimary = Color(0xFFF7F2EA)   // 17.29:1
    val TextSecondary = Color(0xFFCFC4B4) // 11.20:1
    val TextMuted = Color(0xFFA89A87)     // 7.01:1 (كان Faint القديم 3.70:1 ويفشل)

    // لون علامة واحد فقط: برتقالي الشعار. Leonardo عند 7:1 أعطى #FF7A1B،
    // أي أن برتقالي العلامة نفسه يحقق التباين الأعلى على الخلفية (7.38:1).
    val Accent = Color(0xFFFF7A1A)
    val AccentText = Color(0xFFFFA257)    // نص برتقالي صغير: 9.68:1 على Bg
    val OnAccent = Color(0xFF1D1005)      // نص فوق البرتقالي: 7.13:1

    // دلالات فقط، لا زخرفة
    val Error = Color(0xFFFF8A80)         // 8.44:1 على Bg
    val ErrorBg = Color(0xFF2B1614)       // Error فوقه: 7.49:1
    val Live = Color(0xFFD92D20)          // أبيض فوقه: 4.83:1
    val RatingBg = Color(0xFF2A2110)
    val RatingText = Color(0xFFFFCF6E)    // 10.88:1 على RatingBg

    // مسافات Open Props (--size-1..7 = 4/8/16/20/24/28/32) بصيغة dp
    val SpaceXs = 4.dp
    val SpaceSm = 8.dp
    val SpaceMd = 16.dp
    val SpaceLg = 20.dp
    val SpaceXl = 24.dp
    val SpaceXxl = 32.dp

    // أنصاف أقطار متناسقة (مشتقة من --radius-2/3 في Open Props)
    val RadiusChip = 8.dp
    val RadiusControl = 12.dp
    val RadiusCard = 16.dp
    val RadiusHero = 24.dp

    // تركيز D-pad: إطار برتقالي 3dp + تكبير خفيف — مرئي من بعيد على التلفاز
    val FocusBorder = 3.dp
    const val FocusScale = 1.05f

    // سلّم خطي (Open Props --font-size-0..4 مكيّفًا للعربية والتلفاز)
    val TypeCaption = 12.sp
    val TypeBody = 14.sp
    val TypeTitle = 19.sp
    val TypeHeadline = 26.sp
}

// أسماء متوافقة مع الكود القائم — كلها تشير لرموز DS، لا قيم مبعثرة
val Bg = DS.Bg
val Bg2 = DS.Bg2
val Card = DS.Card
val CardHi = DS.CardHi
val Accent = DS.Accent
val Muted = DS.TextMuted
val Faint = DS.TextMuted
