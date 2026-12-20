package com.satoufi.iptv

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.ImageRequest
import java.io.File
import okhttp3.OkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext


class MainActivity : ComponentActivity() {
    /** يُسجّله المشغّل لـ PiP التلقائي عند مغادرة التطبيق أثناء التشغيل. */
    var pipCallback: (() -> Unit)? = null

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        runCatching { pipCallback?.invoke() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent, onPrimary = DS.OnAccent,
                    secondary = DS.AccentText, onSecondary = DS.OnAccent,
                    background = Bg, onBackground = DS.TextPrimary,
                    surface = Card, onSurface = DS.TextPrimary,
                    surfaceVariant = CardHi, onSurfaceVariant = DS.TextSecondary,
                    outline = DS.Line, error = DS.Error, onError = DS.OnAccent
                ),
                typography = Typography(
                    headlineLarge = TextStyle(fontSize = DS.TypeHeadline, fontWeight = FontWeight.ExtraBold),
                    titleLarge = TextStyle(fontSize = DS.TypeTitle, fontWeight = FontWeight.ExtraBold),
                    bodyLarge = TextStyle(fontSize = 16.sp),
                    bodyMedium = TextStyle(fontSize = DS.TypeBody),
                    bodySmall = TextStyle(fontSize = 13.sp),
                    labelSmall = TextStyle(fontSize = DS.TypeCaption)
                )
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(Modifier.fillMaxSize(), color = Bg) { App() }
                }
            }
        }
    }
}

/** ImageLoader واحد للتطبيق كله: UA التطبيق، كاش ذاكرة/قرص مضبوط، placeholder/error. */
object AppImages {
    @Volatile private var loader: ImageLoader? = null
    fun get(ctx: android.content.Context): ImageLoader = loader ?: synchronized(this) {
        loader ?: ImageLoader.Builder(ctx.applicationContext)
            .okHttpClient(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        chain.proceed(
                            chain.request().newBuilder()
                                .header("User-Agent", Http.userAgent)
                                .build()
                        )
                    }
                    .build()
            )
            .memoryCache { MemoryCache.Builder(ctx).maxSizePercent(0.20).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(ctx.cacheDir, "image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .crossfade(true)
            .respectCacheHeaders(false)
            .placeholder(android.R.drawable.ic_menu_gallery)
            .error(android.R.drawable.ic_menu_gallery)
            .build().also { loader = it }
    }
}

@Composable
fun AppImage(
    model: String, contentDescription: String?,
    modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Fit
) {
    val ctx = LocalContext.current
    AsyncImage(
        model = ImageRequest.Builder(ctx)
            .data(model)
            .crossfade(true)
            .placeholder(android.R.drawable.ic_menu_gallery)
            .error(android.R.drawable.ic_menu_gallery)
            .build(),
        contentDescription = contentDescription,
        imageLoader = AppImages.get(ctx),
        modifier = modifier,
        contentScale = contentScale
    )
}

/** جالب EPG عند الطلب (Xtream فقط) يُمرّر للبطاقات والمشغّل. */
val LocalEpgFetcher = staticCompositionLocalOf<(suspend (Item) -> List<EpgProgram>)?> { null }

sealed class Screen {
    object Login : Screen()
    object Home : Screen()
    data class Playing(val item: Item) : Screen()
    data class Detail(val item: Item) : Screen()
}

class ContentState {
    var categories by mutableStateOf<Map<Section, List<Category>>>(emptyMap())
    var items by mutableStateOf<Map<Section, List<Item>>>(emptyMap())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var sectionErrors by mutableStateOf<Map<Section, String>>(emptyMap())
    var ownerFingerprint: String = ""
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    var screen by remember { mutableStateOf<Screen>(Screen.Login) }
    var profile by remember { mutableStateOf<Profile?>(null) }
    val content = remember { ContentState() }
    val nav = remember { NavState() }
    val scope = rememberCoroutineScope()
    var loadJob by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var pinPending by remember { mutableStateOf<Item?>(null) }
    var pinPendingPlay by remember { mutableStateOf(false) }

    fun publishItems(section: Section, items: List<Item>) {
        content.items = content.items + (section to dedupeItems(items))
        content.sectionErrors = content.sectionErrors - section
    }

    fun publishSectionError(section: Section, e: Exception) {
        content.sectionErrors = content.sectionErrors + (section to friendlyError(e))
    }

    /**
     * تحميل تدريجي: مصادقة، ثم تصنيفات متوازية، ثم المباشر أولًا يُعرض فورًا،
     * ثم الأفلام/المسلسلات بالتوازي. Job + generation يمنعان سباق الحسابات،
     * والحساب يُحفظ فقط بعد نجاح المصادقة/جلب القائمة.
     */
    fun load(p: Profile, saveAfterAuth: Boolean = false) {
        loadJob?.cancel()
        val gen = ++generation
        profile = p
        store.accountId = p.fingerprint()
        screen = Screen.Home
        content.loading = true; content.error = null; content.sectionErrors = emptyMap()
        if (content.ownerFingerprint != p.fingerprint()) {
            content.items = emptyMap(); content.categories = emptyMap()
            content.ownerFingerprint = p.fingerprint()
        }
        loadJob = scope.launch {
            try {
                if (p.type == "m3u") {
                    val parsed = withContext(Dispatchers.IO) {
                        val text = Http.get(p.m3uUrl, 45000)
                        val (_, items, cats) = M3u.parse(text)
                        if (items.values.all { it.isEmpty() }) {
                            throw RuntimeException("القائمة فارغة أو الرابط غير صحيح")
                        }
                        cats to items
                    }
                    if (gen != generation) return@launch
                    if (saveAfterAuth) store.saveProfile(p)
                    content.categories = parsed.first
                    content.items = parsed.second
                } else {
                    val x = Xtream(p)
                    withContext(Dispatchers.IO) { x.auth() }
                    if (gen != generation) return@launch
                    if (saveAfterAuth) store.saveProfile(p)
                    supervisorScope {
                        // التصنيفات بالتوازي
                        val catJobs = Section.values().map { sec ->
                            async {
                                sec to runCatching {
                                    withContext(Dispatchers.IO) {
                                        when (sec) {
                                            Section.LIVE -> x.liveCategories()
                                            Section.VOD -> x.vodCategories()
                                            Section.SERIES -> x.seriesCategories()
                                        }
                                    }
                                }
                            }
                        }
                        catJobs.forEach { job ->
                            val (sec, res) = job.await()
                            if (gen != generation) return@supervisorScope
                            res.onSuccess {
                                content.categories = content.categories + (sec to dedupeCategories(it))
                            }.onFailure { e ->
                                if (e is CancellationException) throw e
                                content.categories = content.categories +
                                    (sec to listOf(Category("all", "الكل")))
                            }
                        }
                        // المباشر أولًا
                        runCatching { withContext(Dispatchers.IO) { x.liveStreams() } }
                            .onSuccess { if (gen == generation) publishItems(Section.LIVE, it) }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                if (gen == generation) publishSectionError(Section.LIVE, e as Exception)
                            }
                        if (gen != generation) return@supervisorScope
                        // الأفلام والمسلسلات بالتوازي، يُنشر كلٌّ عند وصوله
                        val vodJob = async {
                            runCatching { withContext(Dispatchers.IO) { x.vodStreams() } }
                        }
                        val seriesJob = async {
                            runCatching { withContext(Dispatchers.IO) { x.seriesList() } }
                        }
                        vodJob.await()
                            .onSuccess { if (gen == generation) publishItems(Section.VOD, it) }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                if (gen == generation) publishSectionError(Section.VOD, e as Exception)
                            }
                        seriesJob.await()
                            .onSuccess { if (gen == generation) publishItems(Section.SERIES, it) }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                if (gen == generation) publishSectionError(Section.SERIES, e as Exception)
                            }
                    }
                }
            } catch (e: CancellationException) {
                // إلغاء مقصود (تبديل حساب/زر إلغاء)
            } catch (e: Exception) {
                if (gen == generation) content.error = friendlyError(e)
            } finally {
                if (gen == generation) content.loading = false
            }
        }
    }

    /** إعادة محاولة قسم واحد فقط دون إعادة تحميل كل شيء. */
    fun retrySection(section: Section) {
        val p = profile ?: return
        if (p.type != "xtream") { load(p); return }
        val gen = generation
        content.loading = true
        content.sectionErrors = content.sectionErrors - section
        loadJob = scope.launch {
            try {
                val x = Xtream(p)
                val cats = runCatching {
                    withContext(Dispatchers.IO) {
                        when (section) {
                            Section.LIVE -> x.liveCategories()
                            Section.VOD -> x.vodCategories()
                            Section.SERIES -> x.seriesCategories()
                        }
                    }
                }.getOrNull()
                if (gen != generation) return@launch
                if (cats != null) {
                    content.categories = content.categories + (section to dedupeCategories(cats))
                }
                val items = withContext(Dispatchers.IO) {
                    when (section) {
                        Section.LIVE -> x.liveStreams()
                        Section.VOD -> x.vodStreams()
                        Section.SERIES -> x.seriesList()
                    }
                }
                if (gen == generation) publishItems(section, items)
            } catch (e: CancellationException) {
            } catch (e: Exception) {
                if (gen == generation) publishSectionError(section, e)
            } finally {
                if (gen == generation) content.loading = false
            }
        }
    }

    fun cancelLoad() {
        generation++
        loadJob?.cancel()
        content.loading = false
        if (content.items.values.all { it.isEmpty() }) {
            screen = Screen.Login
        }
    }

    LaunchedEffect(Unit) { Http.userAgent = store.userAgent(); store.lastProfile()?.let { load(it) } }

    // جالب EPG: عند الطلب لقناة واحدة، كاش 20 دقيقة، Xtream فقط
    val epgFetcher: (suspend (Item) -> List<EpgProgram>)? =
        if (profile?.type == "xtream") {
            { item: Item ->
                val p = profile
                if (p == null || item.section != Section.LIVE) emptyList()
                else {
                    val key = p.fingerprint() + ":" + item.id
                    EpgCache.get(key) ?: withContext(Dispatchers.IO) {
                        runCatching { Xtream(p).shortEpg(item.id) }.getOrDefault(emptyList())
                    }.also { if (it.isNotEmpty()) EpgCache.put(key, it) }
                }
            }
        } else null

    fun doOpen(item: Item) {
        screen = when {
            item.section == Section.LIVE -> Screen.Playing(item)
            item.section == Section.SERIES && item.streamUrl.isNotEmpty() -> Screen.Playing(item)
            else -> Screen.Detail(item)
        }
    }

    fun gated(item: Item, play: Boolean) {
        val catName = content.categories[item.section]
            ?.firstOrNull { it.id == item.categoryId }?.name ?: ""
        if (store.hasPin() && looksAdult("$catName ${item.name}")) {
            pinPending = item; pinPendingPlay = play
        } else if (play) {
            screen = Screen.Playing(item)
        } else {
            doOpen(item)
        }
    }

    CompositionLocalProvider(LocalEpgFetcher provides epgFetcher) {
        when (val s = screen) {
            is Screen.Login -> LoginScreen(store) { p -> load(p, saveAfterAuth = true) }
            is Screen.Home -> HomeScreen(
                store, profile, content, nav,
                onOpen = { gated(it, false) },
                onPlay = { gated(it, true) },
                onLogout = {
                    generation++; loadJob?.cancel()
                    profile = null; content.loading = false; screen = Screen.Login
                },
                onRetry = { profile?.let { load(it) } },
                onRetrySection = { retrySection(it) },
                onCancelLoad = { cancelLoad() }
            )
            is Screen.Playing -> {
                BackHandler { screen = Screen.Home }
                PlayerScreen(
                    s.item, store,
                    playlist = if (s.item.section == Section.LIVE) {
                        content.items[Section.LIVE] ?: emptyList()
                    } else emptyList(),
                    epgFetcher = epgFetcher
                ) { screen = Screen.Home }
            }
            is Screen.Detail -> {
                BackHandler { screen = Screen.Home }
                DetailScreen(s.item, profile, store,
                    onBack = { screen = Screen.Home },
                    onPlay = { screen = Screen.Playing(it) })
            }
        }
    }

    // حوار القفل الأبوي
    pinPending?.let { pending ->
        var pin by remember(pending.key()) { mutableStateOf("") }
        var pinError by remember(pending.key()) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { pinPending = null },
            title = { Text("قفل أبوي") },
            text = {
                Column {
                    Text("هذا المحتوى مقفل برقم PIN")
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        pin, { pin = it.filter { c -> c.isDigit() }.take(8) },
                        label = { Text("رقم PIN") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    pinError?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = DS.Error, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (store.checkPin(pin)) {
                        val item = pending; val play = pinPendingPlay
                        pinPending = null
                        if (play) screen = Screen.Playing(item) else doOpen(item)
                    } else {
                        pinError = "رقم PIN غير صحيح"
                    }
                }) { Text("فتح") }
            },
            dismissButton = {
                TextButton(onClick = { pinPending = null }) { Text("إلغاء") }
            }
        )
    }
}

fun friendlyError(e: Exception): String {
    val m = e.message ?: ""
    return when {
        m.contains("بيانات الدخول") || m.contains("القائمة فارغة") -> m
        m.contains("HTTP 401") || m.contains("HTTP 403") -> "بيانات الدخول غير صحيحة أو الاشتراك منتهٍ"
        m.contains("Unable to resolve host") -> "تعذّر الوصول للسيرفر. تأكد من رابط السيرفر والإنترنت"
        m.contains("timeout", true) || m.contains("timed out", true) -> "السيرفر لا يرد. حاول مجددًا بعد قليل"
        else -> "حدث خطأ في الاتصال. تأكد من البيانات والإنترنت ثم حاول مجددًا"
    }
}

@Composable
fun Logo(size: Int = 84) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.28).dp))
            .background(Accent),
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.Filled.PlayArrow, null, tint = DS.OnAccent, modifier = Modifier.size((size * 0.62).dp))
    }
}

// ---------------- Login ----------------

@Composable
fun LoginScreen(store: Store, onLogin: (Profile) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var m3u by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(store.profiles()) }

    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(28.dp))
            Logo(92)
            Spacer(Modifier.height(14.dp))
            Text("صطوفي IPTV", fontSize = 32.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Text("قنواتك وأفلامك ومسلسلاتك في مكان واحد", color = Muted)
            Spacer(Modifier.height(26.dp))

            Column(
                Modifier.fillMaxWidth().widthIn(max = 520.dp).clip(RoundedCornerShape(20.dp))
                    .background(Card.copy(alpha = 0.85f)).padding(18.dp)
            ) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(DS.RadiusCard)).background(Bg2).padding(4.dp)) {
                    listOf("Xtream Codes", "رابط M3U").forEachIndexed { i, t ->
                        var focused by remember { mutableStateOf(false) }
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                                .background(if (tab == i) Accent else Color.Transparent)
                                .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(10.dp)) else Modifier)
                                .onFocusChanged { focused = it.isFocused }
                                .clickable { tab = i }.focusable().padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(t, color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                }
                Spacer(Modifier.height(16.dp))

                @Composable
                fun field(value: String, onChange: (String) -> Unit, label: String, isPassword: Boolean = false) {
                    OutlinedTextField(
                        value, onChange, label = { Text(label) }, singleLine = true,
                        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        shape = RoundedCornerShape(12.dp)
                    )
                }
                field(name, { name = it }, "اسم الحساب (اختياري)")
                if (tab == 0) {
                    field(server, { server = it }, "رابط السيرفر  مثال: http://example.com:8080")
                    field(username, { username = it }, "اسم المستخدم")
                    field(password, { password = it }, "كلمة المرور", true)
                } else {
                    field(m3u, { m3u = it }, "رابط M3U")
                }
                error?.let { Text(it, color = DS.Error); Spacer(Modifier.height(8.dp)) }
                Button(
                    onClick = {
                        error = null
                        if (tab == 0) {
                            var srv = server.trim().trimEnd('/')
                            if (srv.isNotEmpty() && !srv.startsWith("http")) srv = "http://$srv"
                            if (srv.isEmpty() || username.isBlank() || password.isBlank()) {
                                error = "املأ رابط السيرفر واسم المستخدم وكلمة المرور"
                            } else onLogin(Profile(name.ifBlank { username.trim() }, "xtream", srv, username.trim(), password.trim()))
                        } else {
                            if (!m3u.trim().startsWith("http")) error = "أدخل رابط M3U صحيحًا يبدأ بـ http"
                            else onLogin(Profile(name.ifBlank { "قائمة M3U" }, "m3u", m3uUrl = m3u.trim()))
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(DS.RadiusCard)
                ) {
                    Icon(Icons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(6.dp))
                    Text("دخول ومشاهدة", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
            }

            if (saved.isNotEmpty()) {
                Spacer(Modifier.height(26.dp))
                Text("حسابات محفوظة", color = Color.White, fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp))
                Spacer(Modifier.height(8.dp))
                saved.forEach { p ->
                    var focused by remember { mutableStateOf(false) }
                    Row(
                        Modifier.fillMaxWidth().widthIn(max = 520.dp).padding(bottom = 8.dp)
                            .clip(RoundedCornerShape(DS.RadiusCard)).background(Card)
                            .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusCard)) else Modifier)
                            .onFocusChanged { focused = it.isFocused }
                            .clickable { onLogin(p) }.focusable().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(42.dp).clip(CircleShape).background(CardHi), Alignment.Center) {
                            Icon(if (p.type == "m3u") Icons.Filled.PlaylistPlay else Icons.Filled.Person, null, tint = Accent)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, color = Color.White, fontWeight = FontWeight.Bold)
                            Text(if (p.type == "m3u") "رابط M3U" else p.server, color = Muted, fontSize = 12.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { store.deleteProfile(p.name); saved = store.profiles() }) {
                            Icon(Icons.Outlined.Delete, "حذف", tint = DS.Error)
                        }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            Text("التطبيق مشغّل فقط؛ المحتوى يأتي من اشتراكك الخاص", color = Faint, fontSize = 12.sp)
        }
    }
}

// ---------------- Home shell ----------------

enum class Tab(val title: String, val icon: ImageVector) {
    HOME("الرئيسية", Icons.Outlined.Home),
    LIVE("مباشر", Icons.Outlined.LiveTv),
    VOD("أفلام", Icons.Outlined.Movie),
    SERIES("مسلسلات", Icons.Outlined.VideoLibrary),
    FAV("المفضلة", Icons.Outlined.FavoriteBorder),
    SEARCH("بحث", Icons.Outlined.Search),
    SETTINGS("الإعدادات", Icons.Outlined.Settings)
}

/** حالة تنقّل تعيش في App حتى لا تضيع عند الرجوع من المشغّل/التفاصيل. */
class NavState {
    var tab by mutableStateOf(Tab.HOME)
    val category = mutableStateMapOf<Section, String>()
    var searchQuery by mutableStateOf("")
    val homeListState = LazyListState()
    val searchListState = LazyListState()
    val gridStates = mapOf(
        Section.LIVE to LazyGridState(),
        Section.VOD to LazyGridState(),
        Section.SERIES to LazyGridState()
    )
    val favGridState = LazyGridState()
}

@Composable
fun HomeScreen(
    store: Store, profile: Profile?, content: ContentState, nav: NavState,
    onOpen: (Item) -> Unit, onPlay: (Item) -> Unit, onLogout: () -> Unit, onRetry: () -> Unit,
    onRetrySection: (Section) -> Unit = {}, onCancelLoad: () -> Unit = {}
) {
    var tab by remember { mutableStateOf(nav.tab) }
    LaunchedEffect(tab) { nav.tab = tab }
    var favorites by remember { mutableStateOf(store.favorites()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    val toggleFav: (Item) -> Unit = { favorites = store.toggleFavorite(it.key()) }

    BoxWithConstraints(Modifier.fillMaxSize().background(Bg)) {
        val wide = maxWidth >= 840.dp
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                // شريط جانبي للتلفزيون والشاشات الواسعة
                Column(
                    Modifier.width(96.dp).fillMaxHeight().background(DS.Nav)
                        .padding(vertical = 18.dp, horizontal = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Logo(52)
                    Spacer(Modifier.height(14.dp))
                    Tab.values().forEach { t -> RailItem(t, tab == t) { tab = t } }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                // الشريط العلوي
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!wide) { Logo(40); Spacer(Modifier.width(10.dp)) }
                    Column(Modifier.weight(1f)) {
                        Text("صطوفي IPTV", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
                        Text(profile?.name ?: "", color = Muted, fontSize = 12.sp, maxLines = 1)
                    }
                    IconButton(onClick = { tab = Tab.SEARCH }) { Icon(Icons.Outlined.Search, "بحث", tint = Color.White) }
                    IconButton(onClick = { tab = Tab.FAV }) { Icon(Icons.Outlined.FavoriteBorder, "المفضلة", tint = Color.White) }
                    IconButton(onClick = onRetry) { Icon(Icons.Outlined.Refresh, "تحديث", tint = Color.White) }
                    IconButton(onClick = { tab = Tab.SETTINGS }) { Icon(Icons.Outlined.Settings, "الإعدادات", tint = Color.White) }
                }

                if (content.loading) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(color = Accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("جارٍ تحميل المحتوى… يظهر المباشر أولًا", color = Muted, fontSize = 13.sp,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = onCancelLoad) { Text("إلغاء", color = Accent) }
                    }
                    LinearProgressIndicator(
                        color = Accent, trackColor = Card,
                        modifier = Modifier.fillMaxWidth().height(3.dp)
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val hasContent = content.items.values.any { it.isNotEmpty() }
                    when {
                        content.loading && !hasContent -> SkeletonHome()
                        content.error != null && !hasContent -> ErrorState(content.error!!, onRetry, onLogout)
                        tab == Tab.HOME -> HomeTab(store, content, nav, favorites, refreshTick, onOpen, onPlay, toggleFav) { tab = it }
                        tab == Tab.LIVE -> SectionTab(Section.LIVE, profile, store, content, nav, favorites, onOpen, toggleFav, onRetrySection)
                        tab == Tab.VOD -> SectionTab(Section.VOD, profile, store, content, nav, favorites, onOpen, toggleFav, onRetrySection)
                        tab == Tab.SERIES -> SectionTab(Section.SERIES, profile, store, content, nav, favorites, onOpen, toggleFav, onRetrySection)
                        tab == Tab.FAV -> {
                            val favs = remember(content.items, favorites) {
                                dedupeItems(content.items.values.flatten().filter { favorites.contains(it.key()) })
                            }
                            if (favs.isEmpty()) EmptyState(Icons.Filled.FavoriteBorder, "لا مفضلة بعد",
                                "اضغط القلب على أي قناة أو فيلم أو مسلسل لإضافته هنا")
                            else MixedGrid(favs, favorites, onOpen, toggleFav, nav.favGridState)
                        }
                        tab == Tab.SEARCH -> SearchTab(content, nav, favorites, onOpen, toggleFav)
                        tab == Tab.SETTINGS -> SettingsTab(store, profile, content, onLogout) {
                            refreshTick++; favorites = store.favorites()
                        }
                    }
                }

                if (!wide) {
                    // شريط تنقل سفلي للجوال
                    Row(
                        Modifier.fillMaxWidth().background(DS.Nav)
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        listOf(Tab.HOME, Tab.LIVE, Tab.VOD, Tab.SERIES, Tab.SEARCH).forEach { t ->
                            BottomItem(t, tab == t, Modifier.weight(1f)) { tab = t }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RailItem(t: Tab, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, label = "rail")
    Column(
        Modifier.fillMaxWidth().scale(scale).clip(RoundedCornerShape(DS.RadiusCard))
            .background(if (selected) Accent.copy(alpha = 0.18f) else Color.Transparent)
            .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusCard)) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }.focusable().padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(t.icon, t.title, tint = if (selected || focused) Accent else Muted, modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(3.dp))
        Text(t.title, color = if (selected) Color.White else Muted, fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
fun BottomItem(t: Tab, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier.clip(RoundedCornerShape(DS.RadiusCard))
            .background(if (selected) Accent.copy(alpha = 0.16f) else Color.Transparent)
            .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusCard)) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }.focusable().padding(vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(t.icon, t.title, tint = if (selected || focused) Accent else Muted, modifier = Modifier.size(24.dp))
        Text(t.title, color = if (selected) Color.White else Muted, fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}

// ---------------- Home tab ----------------

@Composable
fun HomeTab(
    store: Store, content: ContentState, nav: NavState, favorites: Set<String>, refreshTick: Int,
    onOpen: (Item) -> Unit, onPlay: (Item) -> Unit, onFav: (Item) -> Unit, goTab: (Tab) -> Unit
) {
    val live = content.items[Section.LIVE] ?: emptyList()
    val vod = content.items[Section.VOD] ?: emptyList()
    val series = content.items[Section.SERIES] ?: emptyList()
    val hero = remember(content.items) {
        vod.firstOrNull { it.backdrop.isNotBlank() }
            ?: series.firstOrNull { it.backdrop.isNotBlank() }
            ?: vod.firstOrNull { it.icon.isNotBlank() }
            ?: series.firstOrNull { it.icon.isNotBlank() }
            ?: live.firstOrNull { it.icon.isNotBlank() }
    }
    val continueItems = remember(refreshTick, content.items) {
        store.progressAll().values.sortedByDescending { it.optLong("ts") }
            .distinctBy { it.optString("section") + ":" + it.optString("id") + ":" + it.optString("url") }
            .map { o ->
            Item(o.optString("id"), o.optString("name"), o.optString("icon"), "all",
                runCatching { Section.valueOf(o.optString("section")) }.getOrDefault(Section.VOD),
                o.optString("url")) to
                if (o.optLong("dur") > 0) (o.optLong("pos").toFloat() / o.optLong("dur")).coerceIn(0f, 1f) else 0f
        }
    }
    val favs = remember(content.items, favorites) {
        dedupeItems(content.items.values.flatten().filter { favorites.contains(it.key()) })
    }
    val recent = remember(refreshTick, content.items) { store.recentChannels() }

    LazyColumn(
        Modifier.fillMaxSize(), state = nav.homeListState,
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        if (hero != null) {
            item { HeroBanner(hero, favorites.contains(hero.key()), onOpen = { onOpen(hero) },
                onPlay = { if (hero.section == Section.SERIES && hero.streamUrl.isEmpty()) onOpen(hero) else onPlay(hero) },
                onFav = { onFav(hero) }) }
        }
        if (recent.isNotEmpty()) {
            item {
                SectionTitle("آخر القنوات", Icons.Filled.LiveTv) { goTab(Tab.LIVE) }
                LazyRow(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(recent, key = { "recent:" + it.key() }) { item ->
                        ChannelCard(item, favorites.contains(item.key()), width = 168,
                            onClick = { onOpen(item) }, onFav = { onFav(item) })
                    }
                }
            }
        }
        if (continueItems.isNotEmpty()) {
            item {
                SectionTitle("متابعة المشاهدة", Icons.Filled.History)
                LazyRow(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(continueItems, key = { it.first.key() }) { (item, frac) ->
                        PosterCard(item, favorites.contains(item.key()), width = 128, progress = frac,
                            onClick = { onPlay(item) }, onFav = { onFav(item) })
                    }
                }
            }
        }
        if (favs.isNotEmpty()) {
            item {
                SectionTitle("المفضلة", Icons.Filled.Favorite) { goTab(Tab.FAV) }
                ItemRow(favs.take(20), favorites, onOpen, onFav)
            }
        }
        if (vod.isNotEmpty()) {
            item {
                SectionTitle("أحدث الأفلام", Icons.Filled.Movie) { goTab(Tab.VOD) }
                ItemRow(vod.takeLast(20).reversed(), favorites, onOpen, onFav)
            }
        }
        if (series.isNotEmpty()) {
            item {
                SectionTitle("مسلسلات", Icons.Filled.VideoLibrary) { goTab(Tab.SERIES) }
                ItemRow(series.takeLast(20).reversed(), favorites, onOpen, onFav)
            }
        }
        if (live.isNotEmpty()) {
            item {
                SectionTitle("قنوات مباشرة", Icons.Filled.LiveTv) { goTab(Tab.LIVE) }
                LazyRow(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(live.take(24), key = { it.key() }) { item ->
                        ChannelCard(item, favorites.contains(item.key()), width = 168,
                            onClick = { onOpen(item) }, onFav = { onFav(item) })
                    }
                }
            }
        }
        if (live.isEmpty() && vod.isEmpty() && series.isEmpty()) {
            item { EmptyState(Icons.Outlined.CloudOff, "لا محتوى", "لم يصل أي محتوى من هذا الحساب") }
        }
    }
}

@Composable
fun SectionTitle(title: String, icon: ImageVector, onMore: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = Accent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(8.dp))
        Text(title, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 19.sp, modifier = Modifier.weight(1f))
        if (onMore != null) {
            Text("عرض الكل", color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onMore() }.focusable()
                    .padding(horizontal = 8.dp, vertical = 4.dp))
        }
    }
}

@Composable
fun ItemRow(items: List<Item>, favorites: Set<String>, onOpen: (Item) -> Unit, onFav: (Item) -> Unit) {
    LazyRow(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(items, key = { it.key() }) { item ->
            if (item.section == Section.LIVE)
                ChannelCard(item, favorites.contains(item.key()), 168, { onOpen(item) }, { onFav(item) })
            else
                PosterCard(item, favorites.contains(item.key()), 128, null, { onOpen(item) }, { onFav(item) })
        }
    }
}

@Composable
fun HeroBanner(item: Item, isFav: Boolean, onOpen: () -> Unit, onPlay: () -> Unit, onFav: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .height(300.dp).clip(RoundedCornerShape(DS.RadiusHero)).background(CardHi)
            .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusHero)) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onOpen() }.focusable()
    ) {
        val img = item.backdrop.ifBlank { item.icon }
        if (img.isNotBlank()) {
            AppImage(img, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Box(Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color.Transparent, Bg.copy(alpha = 0.55f), Bg.copy(alpha = 0.96f)))
        ))
        Column(Modifier.align(Alignment.BottomStart).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Chip(when (item.section) {
                    Section.LIVE -> "بث مباشر"; Section.VOD -> "فيلم مميز"; Section.SERIES -> "مسلسل مميز"
                }, Accent)
                if (item.rating.isNotBlank() && item.rating != "0") {
                    Spacer(Modifier.width(8.dp))
                    Chip("★ ${item.rating}", DS.RatingBg, DS.RatingText)
                }
                if (item.year.isNotBlank()) { Spacer(Modifier.width(8.dp)); Chip(item.year, CardHi) }
            }
            Spacer(Modifier.height(10.dp))
            Text(item.name, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 26.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (item.plot.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(item.plot, color = DS.TextSecondary, fontSize = 13.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onPlay, shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(46.dp)) {
                    Icon(Icons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(6.dp))
                    Text("شاهد الآن", fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                OutlinedButton(onClick = onFav, shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(46.dp)) {
                    Icon(if (isFav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, null,
                        tint = if (isFav) Accent else Color.White)
                    Spacer(Modifier.width(6.dp))
                    Text("المفضلة", color = Color.White)
                }
            }
        }
    }
}

@Composable
fun Chip(text: String, bg: Color, fg: Color = Color.White) {
    Box(Modifier.clip(RoundedCornerShape(8.dp)).background(bg).padding(horizontal = 10.dp, vertical = 4.dp)) {
        Text(text, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

// ---------------- Cards ----------------

@Composable
fun PosterCard(
    item: Item, isFav: Boolean, width: Int = 128, progress: Float? = null,
    onClick: () -> Unit, onFav: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.05f else 1f, label = "poster")
    Column(Modifier.width(width.dp).scale(scale)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(DS.RadiusCard))
                .background(CardHi)
                .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusCard)) else Modifier)
                .onFocusChanged { focused = it.isFocused }
                .clickable { onClick() }.focusable()
        ) {
            if (item.icon.isNotBlank()) {
                AppImage(item.icon, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(if (item.section == Section.SERIES) Icons.Filled.VideoLibrary else Icons.Filled.Movie,
                    null, tint = DS.TextMuted, modifier = Modifier.size(48.dp).align(Alignment.Center))
            }
            Box(Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.45f)))
            ))
            if (item.rating.isNotBlank() && item.rating != "0") {
                Box(Modifier.align(Alignment.TopStart).padding(6.dp)) { Chip("★ ${item.rating}", Color.Black.copy(alpha = 0.65f)) }
            }
            IconButton(onClick = onFav, modifier = Modifier.align(Alignment.TopEnd).size(34.dp)) {
                Icon(if (isFav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "مفضلة",
                    tint = if (isFav) Accent else Color.White)
            }
            if (progress != null && progress > 0f) {
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(5.dp).background(Color.White.copy(alpha = 0.25f))) {
                    Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Accent))
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(item.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.height(34.dp))
    }
}

@Composable
fun ChannelCard(item: Item, isFav: Boolean, width: Int = 168, onClick: () -> Unit, onFav: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    // EPG عند التركيز فقط (ريموت/تنقّل) مع تأخير قصير؛ لا جلب لآلاف القنوات دفعة واحدة
    val epgFetcher = LocalEpgFetcher.current
    var epgNowTitle by remember(item.key()) { mutableStateOf<String?>(null) }
    LaunchedEffect(focused, item.key()) {
        if (focused && epgFetcher != null && epgNowTitle == null) {
            delay(400)
            runCatching { epgFetcher(item) }.getOrNull()?.let { programs ->
                epgNowTitle = epgNowNext(programs, System.currentTimeMillis() / 1000).first?.title
            }
        }
    }
    val scale by animateFloatAsState(if (focused) 1.05f else 1f, label = "channel")
    Column(Modifier.width(width.dp).scale(scale)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(DS.RadiusCard))
                .background(Card)
                .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusCard)) else Modifier)
                .onFocusChanged { focused = it.isFocused }
                .clickable { onClick() }.focusable()
                .padding(12.dp),
            contentAlignment = Alignment.Center
        ) {
            if (item.icon.isNotBlank()) {
                AppImage(item.icon, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            } else {
                Icon(Icons.Filled.LiveTv, null, tint = DS.TextMuted, modifier = Modifier.size(44.dp))
            }
            Box(Modifier.align(Alignment.TopStart)) { Chip("مباشر", DS.Live) }
            IconButton(onClick = onFav, modifier = Modifier.align(Alignment.TopEnd).size(32.dp)) {
                Icon(if (isFav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "مفضلة",
                    tint = if (isFav) Accent else Color.White)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(item.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        epgNowTitle?.let {
            Text("الآن: $it", color = Accent, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ---------------- Section / grids / search ----------------

@Composable
fun SectionTab(
    section: Section, profile: Profile?, store: Store, content: ContentState, nav: NavState,
    favorites: Set<String>, onOpen: (Item) -> Unit, onFav: (Item) -> Unit,
    onRetrySection: (Section) -> Unit = {}
) {
    var category by remember(section) { mutableStateOf(nav.category[section] ?: "all") }
    LaunchedEffect(category) { nav.category[section] = category }
    val hidden = store.hiddenCategories() // قراءة خفيفة؛ تضمن انعكاس تغيير الإعدادات فورًا
    val cats = remember(content.categories, hidden) {
        dedupeCategories(content.categories[section] ?: listOf(Category("all", "الكل")))
            .filter { it.id == "all" || "${section.name}:${it.id}" !in hidden }
    }
    val all = content.items[section] ?: emptyList()
    val shown = remember(all, category, hidden) {
        val visible = all.filter { "${section.name}:${it.categoryId}" !in hidden }
        if (category == "all") visible else visible.filter { it.categoryId == category }
    }
    val sectionError = content.sectionErrors[section]

    Column(Modifier.fillMaxSize()) {
        if (sectionError != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(12.dp)).background(DS.ErrorBg)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.CloudOff, null, tint = DS.Error, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(sectionError, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { onRetrySection(section) }) {
                    Text("إعادة محاولة القسم", color = Accent, fontWeight = FontWeight.Bold)
                }
            }
        }
        LazyRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(cats, key = { it.id }) { c ->
                var focused by remember { mutableStateOf(false) }
                val sel = category == c.id
                Box(
                    Modifier.clip(RoundedCornerShape(18.dp))
                        .background(if (sel) Accent else Card)
                        .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(18.dp)) else Modifier)
                        .onFocusChanged { focused = it.isFocused }
                        .clickable { category = c.id }.focusable()
                        .padding(horizontal = 16.dp, vertical = 9.dp)
                ) {
                    Text(c.name, color = Color.White, fontSize = 13.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            shown.isNotEmpty() -> {
                if (section == Section.LIVE) {
                    ChannelGrid(shown, favorites, onOpen, onFav, nav.gridStates[section])
                } else {
                    PosterGrid(shown, favorites, onOpen, onFav, nav.gridStates[section])
                }
            }
            sectionError != null && all.isEmpty() ->
                EmptyState(Icons.Outlined.CloudOff, "تعذّر تحميل هذا القسم", sectionError)
            all.isEmpty() && profile?.type == "m3u" && section == Section.VOD ->
                EmptyState(Icons.Filled.Movie, "لا أفلام في هذه القائمة",
                    "هذه القائمة لا تحتوي أفلامًا؛ هي قائمة قنوات فقط. جرّب حساب Xtream أو قائمة M3U فيها أفلام")
            all.isEmpty() && profile?.type == "m3u" && section == Section.SERIES ->
                EmptyState(Icons.Filled.VideoLibrary, "لا مسلسلات في هذه القائمة",
                    "هذه القائمة لا تحتوي مسلسلات؛ هي قائمة قنوات فقط. جرّب حساب Xtream أو قائمة M3U فيها مسلسلات")
            all.isEmpty() -> EmptyState(
                when (section) {
                    Section.LIVE -> Icons.Filled.LiveTv
                    Section.VOD -> Icons.Filled.Movie
                    Section.SERIES -> Icons.Filled.VideoLibrary
                },
                when (section) {
                    Section.LIVE -> "لا قنوات"
                    Section.VOD -> "لا أفلام"
                    Section.SERIES -> "لا مسلسلات"
                },
                "لم يصل محتوى لهذا القسم من حسابك. تأكد أن اشتراكك يشمله ثم حدّث"
            )
            else -> EmptyState(Icons.Filled.FilterAltOff, "لا محتوى في هذا التصنيف", "اختر تصنيفًا آخر أو «الكل»")
        }
    }
}

@Composable
fun PosterGrid(
    items: List<Item>, favorites: Set<String>, onOpen: (Item) -> Unit, onFav: (Item) -> Unit,
    state: LazyGridState? = null
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(124.dp),
        state = state ?: rememberLazyGridState(),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        gridItems(items, key = { it.key() }) { item ->
            PosterCard(item, favorites.contains(item.key()), width = 124,
                onClick = { onOpen(item) }, onFav = { onFav(item) })
        }
    }
}

@Composable
fun ChannelGrid(
    items: List<Item>, favorites: Set<String>, onOpen: (Item) -> Unit, onFav: (Item) -> Unit,
    state: LazyGridState? = null
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(164.dp),
        state = state ?: rememberLazyGridState(),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        gridItems(items, key = { it.key() }) { item ->
            ChannelCard(item, favorites.contains(item.key()), width = 164,
                onClick = { onOpen(item) }, onFav = { onFav(item) })
        }
    }
}

@Composable
fun MixedGrid(
    items: List<Item>, favorites: Set<String>, onOpen: (Item) -> Unit, onFav: (Item) -> Unit,
    state: LazyGridState? = null
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(124.dp),
        state = state ?: rememberLazyGridState(),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        gridItems(items, key = { it.key() }) { item ->
            if (item.section == Section.LIVE)
                ChannelCard(item, favorites.contains(item.key()), 164, { onOpen(item) }, { onFav(item) })
            else
                PosterCard(item, favorites.contains(item.key()), 124, null, { onOpen(item) }, { onFav(item) })
        }
    }
}

@Composable
fun SearchTab(
    content: ContentState, nav: NavState, favorites: Set<String>,
    onOpen: (Item) -> Unit, onFav: (Item) -> Unit
) {
    var query by remember { mutableStateOf(nav.searchQuery) }
    LaunchedEffect(query) { nav.searchQuery = query }
    // فهرس أسماء مطبّعة يُبنى مرة عند تغيّر المحتوى، والبحث نفسه خارج الخيط الرئيسي مع debounce
    var index by remember { mutableStateOf<Map<Section, List<Pair<Item, String>>>>(emptyMap()) }
    LaunchedEffect(content.items) {
        index = withContext(Dispatchers.Default) {
            content.items.mapValues { (_, list) -> list.map { it to normalizeArabic(it.name) } }
        }
    }
    var results by remember { mutableStateOf<Map<Section, List<Item>>>(emptyMap()) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(query, index) {
        val q = normalizeArabic(query)
        if (q.isBlank()) {
            results = emptyMap(); searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(250)
        results = withContext(Dispatchers.Default) {
            index.mapValues { (_, pairs) ->
                pairs.asSequence()
                    .filter { matchesQuery(it.second, q) }
                    .map { it.first }
                    .distinctBy { it.key() }
                    .take(60)
                    .toList()
            }
        }
        searching = false
    }
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            query, { query = it }, label = { Text("ابحث عن قناة أو فيلم أو مسلسل") },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = if (query.isNotEmpty()) {
                { IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, "مسح") } }
            } else null,
            singleLine = true,
            shape = RoundedCornerShape(DS.RadiusCard),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        )
        val live = results[Section.LIVE] ?: emptyList()
        val vod = results[Section.VOD] ?: emptyList()
        val series = results[Section.SERIES] ?: emptyList()
        when {
            query.isBlank() ->
                EmptyState(Icons.Filled.Search, "ابحث في كل المحتوى", "اكتب اسم قناة أو فيلم أو مسلسل")
            searching && live.isEmpty() && vod.isEmpty() && series.isEmpty() ->
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator(color = Accent)
                }
            live.isEmpty() && vod.isEmpty() && series.isEmpty() ->
                EmptyState(Icons.Filled.SearchOff, "لا نتائج", "لا نتائج لـ «$query». جرّب كلمة أخرى")
            else -> LazyColumn(
                Modifier.fillMaxSize(), state = nav.searchListState,
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                if (vod.isNotEmpty()) {
                    item(key = "s-vod") { SectionTitle("أفلام", Icons.Filled.Movie); ItemRow(vod, favorites, onOpen, onFav) }
                }
                if (series.isNotEmpty()) {
                    item(key = "s-series") { SectionTitle("مسلسلات", Icons.Filled.VideoLibrary); ItemRow(series, favorites, onOpen, onFav) }
                }
                if (live.isNotEmpty()) {
                    item(key = "s-live") {
                        SectionTitle("قنوات مباشرة", Icons.Filled.LiveTv)
                        LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(live, key = { it.key() }) { item ->
                                ChannelCard(item, favorites.contains(item.key()), 168, { onOpen(item) }, { onFav(item) })
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------- Detail ----------------

@Composable
fun DetailScreen(item: Item, profile: Profile?, store: Store, onBack: () -> Unit, onPlay: (Item) -> Unit) {
    var detail by remember(item.key()) { mutableStateOf(item) }
    var episodes by remember(item.key()) { mutableStateOf<List<Episode>>(emptyList()) }
    var loading by remember(item.key()) { mutableStateOf(item.section == Section.SERIES) }
    var error by remember(item.key()) { mutableStateOf<String?>(null) }
    var season by remember(item.key()) { mutableIntStateOf(1) }
    var favorites by remember { mutableStateOf(store.favorites()) }
    val scope = rememberCoroutineScope()
    val isFav = favorites.contains(item.key())

    fun load() {
        if (profile == null || profile.type != "xtream") { loading = false; return }
        loading = item.section == Section.SERIES; error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val x = Xtream(profile)
                    if (item.section == Section.VOD) {
                        runCatching { detail = x.vodInfo(item) }
                    } else if (item.section == Section.SERIES) {
                        episodes = x.episodes(item.id)
                    }
                }
                season = episodes.minOfOrNull { it.season } ?: 1
            } catch (e: Exception) { error = friendlyError(e) }
            finally { loading = false }
        }
    }
    LaunchedEffect(item.key()) { load() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Box(Modifier.fillMaxWidth().height(320.dp).background(CardHi)) {
            val img = detail.backdrop.ifBlank { detail.icon }
            if (img.isNotBlank()) {
                AppImage(img, detail.name, Modifier.fillMaxSize(),
                    contentScale = if (detail.backdrop.isNotBlank()) ContentScale.Crop else ContentScale.Fit)
            } else {
                Icon(if (item.section == Section.SERIES) Icons.Filled.VideoLibrary else Icons.Filled.Movie,
                    null, tint = DS.TextMuted, modifier = Modifier.size(72.dp).align(Alignment.Center))
            }
            Box(Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Transparent, Bg))
            ))
            IconButton(onClick = onBack, modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                .clip(CircleShape).background(Color.Black.copy(alpha = 0.5f))) {
                Icon(Icons.Filled.ArrowBack, "رجوع", tint = Color.White)
            }
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Row {
                if (detail.icon.isNotBlank()) {
                    AppImage(detail.icon, detail.name,
                        Modifier.width(104.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Crop)
                    Spacer(Modifier.width(16.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(detail.name, color = Color.White, fontWeight = FontWeight.ExtraBold,
                        fontSize = 24.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip(if (item.section == Section.SERIES) "مسلسل" else "فيلم", Accent)
                        if (detail.rating.isNotBlank() && detail.rating != "0") Chip("★ ${detail.rating}", DS.RatingBg, DS.RatingText)
                        if (detail.year.isNotBlank()) Chip(detail.year, CardHi)
                    }
                    if (detail.genre.isNotBlank() || detail.duration.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(listOf(detail.genre, detail.duration).filter { it.isNotBlank() }.joinToString("  •  "),
                            color = Muted, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            Row {
                if (item.section == Section.VOD) {
                    Button(onClick = { onPlay(detail) }, shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(52.dp)) {
                        Icon(Icons.Filled.PlayArrow, null)
                        Spacer(Modifier.width(6.dp))
                        Text("تشغيل الفيلم", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                }
                OutlinedButton(
                    onClick = { favorites = store.toggleFavorite(item.key()) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(52.dp).then(if (item.section == Section.SERIES) Modifier.weight(1f) else Modifier)
                ) {
                    Icon(if (isFav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, null,
                        tint = if (isFav) Accent else Color.White)
                    Spacer(Modifier.width(6.dp))
                    Text(if (isFav) "في المفضلة" else "أضف للمفضلة", color = Color.White)
                }
            }
            if (detail.plot.isNotBlank()) {
                Spacer(Modifier.height(18.dp))
                Text("القصة", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Spacer(Modifier.height(6.dp))
                Text(detail.plot, color = DS.TextSecondary, fontSize = 14.sp, lineHeight = 22.sp)
            }

            if (item.section == Section.SERIES) {
                Spacer(Modifier.height(22.dp))
                Text("الحلقات", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Spacer(Modifier.height(10.dp))
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(color = Accent, modifier = Modifier.size(26.dp))
                        Spacer(Modifier.width(12.dp))
                        Text("جارٍ تحميل الحلقات…", color = Muted)
                    }
                    error != null -> Column {
                        Text(error!!, color = DS.Error)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { load() }) { Text("إعادة المحاولة") }
                    }
                    episodes.isEmpty() -> Text("لا حلقات متاحة لهذا المسلسل", color = Muted)
                    else -> {
                        val seasons = remember(episodes) { episodes.map { it.season }.distinct().sorted() }
                        val seasonEpisodes = remember(episodes, season) {
                            episodes.filter { it.season == season }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(seasons, key = { it }) { s ->
                                var focused by remember { mutableStateOf(false) }
                                Box(
                                    Modifier.clip(RoundedCornerShape(16.dp))
                                        .background(if (season == s) Accent else Card)
                                        .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(16.dp)) else Modifier)
                                        .onFocusChanged { focused = it.isFocused }
                                        .clickable { season = s }.focusable()
                                        .padding(horizontal = 16.dp, vertical = 9.dp)
                                ) { Text("الموسم $s", color = Color.White, fontWeight = FontWeight.Bold) }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        // قائمة كسولة للحلقات (مهمة للمسلسلات الطويلة)
                        LazyColumn(
                            Modifier.fillMaxWidth().heightIn(max = 640.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                        items(seasonEpisodes, key = { "${it.season}:${it.num}:${it.id}" }) { ep ->
                            var focused by remember(ep.id) { mutableStateOf(false) }
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(DS.RadiusCard)).background(Card)
                                    .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(DS.RadiusCard)) else Modifier)
                                    .onFocusChanged { focused = it.isFocused }
                                    .clickable {
                                        val prof = profile ?: return@clickable
                                        val x = Xtream(prof)
                                        onPlay(Item(ep.id, "${item.name} — ${ep.title.ifBlank { "حلقة ${ep.num}" }}",
                                            ep.icon.ifBlank { item.icon }, item.categoryId,
                                            Section.SERIES, x.episodeUrl(ep), ep.ext))
                                    }.focusable().padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(46.dp).clip(CircleShape).background(Accent.copy(alpha = 0.16f)),
                                    Alignment.Center) {
                                    Icon(Icons.Filled.PlayArrow, null, tint = Accent)
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(ep.title.ifBlank { "الحلقة ${ep.num}" }, color = Color.White,
                                        fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text("الموسم ${ep.season} • الحلقة ${ep.num}", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                        }
                    }
                }
            }
            Spacer(Modifier.height(28.dp))
        }
    }
}

// ---------------- States & settings ----------------

@Composable
fun EmptyState(icon: ImageVector, title: String, subtitle: String) {
    Box(Modifier.fillMaxSize().padding(28.dp), Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(84.dp).clip(CircleShape).background(Card), Alignment.Center) {
                Icon(icon, null, tint = Accent, modifier = Modifier.size(42.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
fun ErrorState(message: String, onRetry: () -> Unit, onLogout: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(28.dp), Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(84.dp).clip(CircleShape).background(DS.ErrorBg), Alignment.Center) {
                Icon(Icons.Outlined.CloudOff, null, tint = DS.Error, modifier = Modifier.size(42.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text("تعذّر تحميل المحتوى", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.height(6.dp))
            Text(message, color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(18.dp))
            Button(onClick = onRetry, shape = RoundedCornerShape(12.dp)) { Text("إعادة المحاولة") }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onLogout, shape = RoundedCornerShape(12.dp)) { Text("تغيير الحساب") }
        }
    }
}

@Composable
fun SkeletonHome() {
    val transition = rememberInfiniteTransition(label = "skeleton")
    val alpha by transition.animateFloat(
        initialValue = 0.35f, targetValue = 0.8f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "alpha"
    )
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Box(Modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(DS.RadiusHero))
            .background(Card).alpha(alpha))
        Spacer(Modifier.height(22.dp))
        Box(Modifier.width(160.dp).height(20.dp).clip(RoundedCornerShape(8.dp)).background(Card).alpha(alpha))
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(5) {
                Column {
                    Box(Modifier.width(124.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(DS.RadiusCard))
                        .background(Card).alpha(alpha))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.width(100.dp).height(14.dp).clip(RoundedCornerShape(6.dp))
                        .background(Card).alpha(alpha))
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Text("جارٍ تحميل المحتوى…", color = Muted)
    }
}

@Composable
private fun SettingsSection(title: String, subtitle: String? = null) {
    Spacer(Modifier.height(24.dp))
    Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    if (subtitle != null) Text(subtitle, color = Muted, fontSize = 12.sp)
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun ChoiceRow(options: List<String>, selected: Int, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEachIndexed { i, t ->
            var focused by remember { mutableStateOf(false) }
            Box(
                Modifier.clip(RoundedCornerShape(16.dp))
                    .background(if (selected == i) Accent else Card)
                    .then(if (focused) Modifier.border(DS.FocusBorder, Accent, RoundedCornerShape(16.dp)) else Modifier)
                    .onFocusChanged { focused = it.isFocused }
                    .clickable { onPick(i) }.focusable()
                    .padding(horizontal = 18.dp, vertical = 11.dp)
            ) { Text(t, color = Color.White, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
fun SettingsTab(store: Store, profile: Profile?, content: ContentState, onLogout: () -> Unit, onCleared: () -> Unit) {
    val ctx = LocalContext.current
    var buffer by remember { mutableIntStateOf(store.bufferMode()) }
    var decoder by remember { mutableIntStateOf(store.decoderMode()) }
    var maxQuality by remember { mutableIntStateOf(store.maxQuality()) }
    var autoPip by remember { mutableStateOf(store.autoPip()) }
    var ua by remember { mutableStateOf(store.userAgent()) }
    var msg by remember { mutableStateOf<String?>(null) }
    var showHiddenCats by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var hasPin by remember { mutableStateOf(store.hasPin()) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            msg = runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use {
                    it.write(store.exportBackup().toByteArray(Charsets.UTF_8))
                } ?: throw RuntimeException("تعذّر فتح الملف")
                "تم تصدير النسخة الاحتياطية (بدون حسابات/كلمات مرور)"
            }.getOrElse { "فشل التصدير: ${it.message}" }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            msg = runCatching {
                val text = ctx.contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw RuntimeException("تعذّر قراءة الملف")
                store.importBackup(text).also { onCleared() }
            }.getOrElse { "فشل الاستيراد: ${it.message}" }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Card).padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp).clip(CircleShape).background(CardHi), Alignment.Center) {
                    Icon(Icons.Filled.Person, null, tint = Accent, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(profile?.name ?: "—", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text(if (profile?.type == "m3u") "رابط M3U" else (profile?.server ?: ""),
                        color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                CountStat("قناة", content.items[Section.LIVE]?.size ?: 0)
                CountStat("فيلم", content.items[Section.VOD]?.size ?: 0)
                CountStat("مسلسل", content.items[Section.SERIES]?.size ?: 0)
            }
        }

        SettingsSection("وضع البفر", "سريع: بداية أسرع. متوازن: الافتراضي. مستقر: أفضل على النت الضعيف لكن بداية أبطأ")
        ChoiceRow(listOf("سريع", "متوازن", "مستقر"), buffer) {
            buffer = it; store.setBufferMode(it); msg = "يُطبق عند تشغيل فيديو جديد"
        }

        SettingsSection("سقف الجودة", "تلقائي حسب شاشة جهازك (1080p للجوال عادة)، أو حدّد بنفسك")
        ChoiceRow(listOf("تلقائي", "1080p", "4K"), maxQuality) {
            maxQuality = it; store.setMaxQuality(it); msg = "يُطبق عند تشغيل فيديو جديد"
        }

        SettingsSection("فك تشفير الفيديو", "العتادي أسرع وأخف على البطارية. جرّب البرمجي إذا ظهرت شاشة سوداء أو تقطيع في الصورة")
        ChoiceRow(listOf("عتادي (تلقائي)", "برمجي"), decoder) {
            decoder = it; store.setDecoderMode(it); msg = "يُطبق عند تشغيل فيديو جديد"
        }

        SettingsSection("صورة داخل صورة تلقائيًا", "عند مغادرة التطبيق أثناء التشغيل (إن دعم الجهاز)")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = autoPip, onCheckedChange = {
                autoPip = it; store.setAutoPip(it)
            })
            Spacer(Modifier.width(10.dp))
            Text(if (autoPip) "مفعّل" else "متوقف", color = Color.White)
        }

        SettingsSection("User-Agent للمشغّل", "بعض السيرفرات تطلب User-Agent معينًا. اتركه كما هو إن لم تعرف")
        OutlinedTextField(
            value = ua, onValueChange = { ua = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = Accent, unfocusedBorderColor = CardHi
            )
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { store.setUserAgent(ua); Http.userAgent = store.userAgent(); msg = "تم حفظ User-Agent" },
                colors = ButtonDefaults.buttonColors(containerColor = Accent)
            ) { Text("حفظ") }
            OutlinedButton(onClick = {
                ua = Store.DEFAULT_UA; store.setUserAgent(ua); Http.userAgent = ua; msg = "تمت الاستعادة للافتراضي"
            }) { Text("الافتراضي") }
        }

        SettingsSection("القفل الأبوي", "رقم PIN يمنع فتح المحتوى المصنّف للبالغين دون إدخاله")
        OutlinedButton(
            onClick = { showPinDialog = true },
            modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp)
        ) {
            Icon(Icons.Filled.Lock, null)
            Spacer(Modifier.width(8.dp))
            Text(if (hasPin) "تغيير / إزالة رقم PIN" else "تعيين رقم PIN")
        }

        SettingsSection("إخفاء تصنيفات", "اخفِ تصنيفات لا تريد ظهورها في الأقسام (لهذا الحساب)")
        OutlinedButton(
            onClick = { showHiddenCats = true },
            modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp)
        ) {
            Icon(Icons.Filled.VisibilityOff, null)
            Spacer(Modifier.width(8.dp))
            Text("اختيار التصنيفات المخفية")
        }

        SettingsSection(
            "نسخ احتياطي",
            "تصدير/استيراد الإعدادات والمفضلة وسجل المتابعة كملف JSON. " +
                "تحذير: لا يشمل الحسابات أو كلمات المرور، فلا تشارك ملفًا أضفت إليه بيانات دخول يدويًا"
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { runCatching { exportLauncher.launch("satoufi-backup.json") }
                    .onFailure { msg = "لا يوجد تطبيق ملفات متاح للتصدير" } },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                modifier = Modifier.weight(1f).height(50.dp), shape = RoundedCornerShape(12.dp)
            ) { Text("تصدير") }
            OutlinedButton(
                onClick = { runCatching { importLauncher.launch(arrayOf("application/json", "text/plain")) }
                    .onFailure { msg = "لا يوجد تطبيق ملفات متاح للاستيراد" } },
                modifier = Modifier.weight(1f).height(50.dp), shape = RoundedCornerShape(12.dp)
            ) { Text("استيراد") }
        }

        Spacer(Modifier.height(28.dp))
        OutlinedButton(
            onClick = { store.clearFavoritesAndHistory(); msg = "تم مسح المفضلة وسجل المتابعة"; onCleared() },
            modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp)
        ) { Text("مسح المفضلة وسجل المتابعة") }
        Spacer(Modifier.height(10.dp))
        Button(onClick = onLogout, modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(12.dp)) { Text("تغيير الحساب / تسجيل الخروج") }
        msg?.let { Spacer(Modifier.height(12.dp)); Text(it, color = Accent) }
        Spacer(Modifier.height(28.dp))
        Text("صطوفي IPTV — الإصدار 2.1", color = Faint, fontSize = 12.sp)
        Text("مشغّل Xtream Codes وM3U للجوال وشاشات أندرويد. التطبيق لا يوفر أي محتوى؛ يعمل باشتراكك الخاص فقط.",
            color = Faint, fontSize = 12.sp)
    }

    if (showHiddenCats) {
        var hidden by remember { mutableStateOf(store.hiddenCategories()) }
        AlertDialog(
            onDismissRequest = { showHiddenCats = false },
            title = { Text("التصنيفات المخفية") },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                    Section.values().forEach { sec ->
                        val cats = (content.categories[sec] ?: emptyList())
                            .filter { it.id != "all" }
                        if (cats.isNotEmpty()) {
                            item(key = "h-${sec.name}") {
                                Text(
                                    when (sec) {
                                        Section.LIVE -> "مباشر"
                                        Section.VOD -> "أفلام"
                                        Section.SERIES -> "مسلسلات"
                                    },
                                    color = Accent, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            }
                            items(cats, key = { "${sec.name}:${it.id}" }) { c ->
                                val key = "${sec.name}:${c.id}"
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable {
                                            val nowHidden = key !in hidden
                                            store.setCategoryHidden(sec, c.id, nowHidden)
                                            hidden = store.hiddenCategories()
                                        }
                                        .focusable().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = key in hidden,
                                        onCheckedChange = { checked ->
                                            store.setCategoryHidden(sec, c.id, checked)
                                            hidden = store.hiddenCategories()
                                        }
                                    )
                                    Text(c.name, modifier = Modifier.weight(1f), maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHiddenCats = false; onCleared() }) { Text("تم") }
            }
        )
    }

    if (showPinDialog) {
        var current by remember { mutableStateOf("") }
        var newPin by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text(if (hasPin) "تغيير / إزالة PIN" else "تعيين PIN") },
            text = {
                Column {
                    if (hasPin) {
                        OutlinedTextField(
                            current, { current = it.filter { c -> c.isDigit() }.take(8) },
                            label = { Text("PIN الحالي") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    OutlinedTextField(
                        newPin, { newPin = it.filter { c -> c.isDigit() }.take(8) },
                        label = { Text("PIN الجديد (4-8 أرقام)") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    pinError?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = DS.Error, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        hasPin && !store.checkPin(current) -> pinError = "PIN الحالي غير صحيح"
                        newPin.length < 4 -> pinError = "PIN الجديد يجب أن يكون 4 أرقام على الأقل"
                        else -> {
                            store.setPin(newPin); hasPin = true
                            showPinDialog = false; msg = "تم تعيين القفل الأبوي"
                        }
                    }
                }) { Text("حفظ") }
            },
            dismissButton = {
                Row {
                    if (hasPin) {
                        TextButton(onClick = {
                            if (store.checkPin(current)) {
                                store.setPin(null); hasPin = false
                                showPinDialog = false; msg = "تمت إزالة القفل الأبوي"
                            } else {
                                pinError = "PIN الحالي غير صحيح"
                            }
                        }) { Text("إزالة", color = DS.Error) }
                    }
                    TextButton(onClick = { showPinDialog = false }) { Text("إلغاء") }
                }
            }
        )
    }
}

@Composable
fun CountStat(label: String, count: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("$count", color = Accent, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
        Text(label, color = Muted, fontSize = 12.sp)
    }
}
