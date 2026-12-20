package com.satoufi.iptv

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.os.Build
import android.util.Rational
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val AccentOrange = DS.Accent

// أوضاع أبعاد العرض: الاسم + وضع PlayerView + نسبة قسرية اختيارية
private data class ResizeOption(val label: String, val mode: Int, val forcedRatio: Float? = null)
private val ResizeOptions = listOf(
    ResizeOption("احتواء (الأصلية)", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    ResizeOption("قصّ وتكبير", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    ResizeOption("تمديد ملء الشاشة", AspectRatioFrameLayout.RESIZE_MODE_FILL),
    ResizeOption("ملء العرض", AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH),
    ResizeOption("ملء الارتفاع", AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT),
    ResizeOption("16:9", AspectRatioFrameLayout.RESIZE_MODE_FILL, 16f / 9f),
    ResizeOption("4:3", AspectRatioFrameLayout.RESIZE_MODE_FILL, 4f / 3f)
)

private enum class PlayerMenu { NONE, QUALITY, AUDIO, SUBS, SPEED, ASPECT, INFO }

private data class TrackOption(
    val label: String,
    val group: Tracks.Group?,
    val index: Int,
    val selected: Boolean
)

private fun fmtTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val s = ms / 1000
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

private fun qualityLabel(f: Format): String {
    val res = when {
        f.height > 0 -> "${f.height}p"
        f.width > 0 -> "${f.width}×${f.height}"
        else -> "جودة"
    }
    val br = if (f.bitrate > 0) " • %.1f Mbps".format(f.bitrate / 1_000_000f) else ""
    return res + br
}

/** باندويث مشترك بين كل جلسات التشغيل حتى لا يبدأ ABR من الصفر كل قناة. */
private object SharedBandwidth {
    @Volatile private var meter: DefaultBandwidthMeter? = null
    fun get(ctx: Context): DefaultBandwidthMeter = meter ?: synchronized(this) {
        meter ?: DefaultBandwidthMeter.Builder(ctx.applicationContext)
            .setResetOnNetworkTypeChange(false)
            .build().also { meter = it }
    }
}

/**
 * سياسة أخطاء تحميل مصنّفة: 401/403/404/410 فورية (لا إعادة)،
 * والأخطاء العابرة حتى 10 محاولات بتراجع تصاعدي.
 */
private class SatoufiLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(10) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val e = loadErrorInfo.exception
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException &&
                cause.responseCode in intArrayOf(401, 403, 404, 410)
            ) return C.TIME_UNSET
            cause = cause.cause
        }
        val backoff = (1000L shl loadErrorInfo.errorCount.coerceIn(0, 3)).coerceAtMost(8000L)
        return backoff
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 10
}

/** ترويسات HTTP الحالية (UA الإعدادات + ترويسات القناة) تُحدّث قبل كل تحميل. */
private class HttpHolder(val factory: DefaultHttpDataSource.Factory)

private fun buildPlayer(
    ctx: Context, store: Store, trackSelector: DefaultTrackSelector,
    full: Boolean, isLive: Boolean, httpHolder: HttpHolder
): ExoPlayer {
    val prof = bufferProfile(store.bufferMode(), isLive)
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            prof.minBufferMs, prof.maxBufferMs,
            prof.bufferForPlaybackMs, prof.bufferForPlaybackAfterRebufferMs
        )
        // سقف بايتات فعلي ضد نفاد الذاكرة (الأولوية للحجم لا للزمن)
        .setTargetBufferBytes(prof.targetBufferBytes)
        .setPrioritizeTimeOverSizeThresholds(false)
        .setBackBuffer(prof.backBufferMs, true)
        .build()
    val mediaSourceFactory = DefaultMediaSourceFactory(httpHolder.factory)
        .setLoadErrorHandlingPolicy(SatoufiLoadErrorPolicy())
    val builder = if (full) {
        val renderers = DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        if (store.decoderMode() == 1) {
            // تفضيل فك التشفير البرمجي عند مشاكل العتادي؛ الفشل هنا لا يقتل التطبيق
            renderers.setMediaCodecSelector(MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                runCatching {
                    MediaCodecUtil.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                        .sortedByDescending { it.softwareOnly || !it.hardwareAccelerated }
                }.getOrElse { emptyList() }
            })
        }
        ExoPlayer.Builder(ctx, renderers)
    } else {
        ExoPlayer.Builder(ctx)
    }
    return builder
        .setLoadControl(loadControl)
        .setTrackSelector(trackSelector)
        .setMediaSourceFactory(mediaSourceFactory)
        .setBandwidthMeter(SharedBandwidth.get(ctx))
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true
        )
        .setHandleAudioBecomingNoisy(true)
        // WAKE_MODE_NETWORK يتطلب WAKE_LOCK + CHANGE_WIFI_STATE (موجودة في المانيفست).
        // في الوضع الأساسي نتخلى عنه تمامًا حتى لا ينهار التطبيق إن رفضه الجهاز.
        .setWakeMode(if (full) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE)
        .build()
}

private fun mimeForUrl(url: String): String? {
    val u = url.lowercase().substringBefore('?').substringBefore('|')
    return when {
        u.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
        u.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
        u.endsWith(".mp4") || u.endsWith(".m4v") -> MimeTypes.VIDEO_MP4
        u.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
        u.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
        else -> null // .ts وروابط بلا امتداد: دع Media3 يستنتج، والبديل عند الفشل
    }
}

@Composable
fun PlayerScreen(
    item: Item, store: Store, playlist: List<Item> = emptyList(),
    epgFetcher: (suspend (Item) -> List<EpgProgram>)? = null,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val isLivePlaylist = item.section == Section.LIVE && playlist.size > 1
    var currentIndex by remember(item.id) {
        mutableIntStateOf(playlist.indexOfFirst { it.id == item.id && it.streamUrl == item.streamUrl }.coerceAtLeast(0))
    }
    var previousIndex by remember(item.id) { mutableIntStateOf(-1) }
    val safeIndex = if (playlist.isEmpty()) 0 else currentIndex.coerceIn(0, playlist.lastIndex)
    val currentItem = if (isLivePlaylist) playlist[safeIndex] else item
    val isLive = currentItem.section == Section.LIVE

    var controlsVisible by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(PlayerMenu.NONE) }
    var resizeIdx by remember { mutableIntStateOf(store.resizeMode().coerceIn(0, ResizeOptions.lastIndex)) }
    var orientationMode by remember { mutableIntStateOf(store.orientationMode()) }
    var speed by remember { mutableFloatStateOf(1f) }
    var isPlaying by remember { mutableStateOf(true) }
    var buffering by remember { mutableStateOf(true) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var bufferedMs by remember { mutableLongStateOf(0L) }
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var reconnecting by remember { mutableStateOf(false) }
    var attempts by remember { mutableIntStateOf(0) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var resumeOverride by remember { mutableLongStateOf(-1L) }
    var tracks by remember { mutableStateOf<Tracks?>(null) }
    var qualityManual by remember { mutableStateOf(false) }
    var currentQuality by remember { mutableStateOf("") }
    var gestureHint by remember { mutableStateOf<String?>(null) }
    var inPip by remember { mutableStateOf(false) }
    var altMimeTried by remember { mutableStateOf(false) }
    var useAltMime by remember { mutableStateOf(false) }
    var lastError by remember { mutableStateOf("") }
    var droppedFrames by remember { mutableIntStateOf(0) }
    var epgNow by remember { mutableStateOf<EpgProgram?>(null) }
    var epgNext by remember { mutableStateOf<EpgProgram?>(null) }
    val playFocus = remember { FocusRequester() }
    val rootFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    // الاتجاه + ملء الشاشة الغامر + إبقاء الشاشة مضيئة
    DisposableEffect(Unit) {
        val prevOrientation = activity?.requestedOrientation
        runCatching {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val controller = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            runCatching {
                activity?.requestedOrientation = prevOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
                    ?.show(WindowInsetsCompat.Type.systemBars())
                activity?.window?.let { w ->
                    w.attributes = w.attributes.apply { screenBrightness = -1f }
                }
            }
        }
    }
    LaunchedEffect(orientationMode) {
        runCatching {
            activity?.requestedOrientation = when (orientationMode) {
                1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                2 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            }
        }
    }

    val trackSelector = remember {
        // ABR محافظ: رفع الجودة بعد 15ث استقرار، خفض بعد 25ث، هامش باندويث 0.6
        DefaultTrackSelector(ctx, AdaptiveTrackSelection.Factory(15000, 25000, 25000, 0.6f)).apply {
            val dm = ctx.resources.displayMetrics
            val longEdge = maxOf(dm.widthPixels, dm.heightPixels)
            val (maxW, maxH) = when (store.maxQuality()) {
                1 -> 1920 to 1080
                2 -> 3840 to 2160
                else -> if (longEdge > 1920) 3840 to 2160 else 1920 to 1080
            }
            parameters = buildUponParameters()
                .setMaxVideoSize(maxW, maxH)
                .setExceedVideoConstraintsIfNecessary(true)
                .setPreferredAudioLanguage("ar")
                .setPreferredTextLanguage("ar")
                .build()
        }
    }
    val httpHolder = remember {
        HttpHolder(
            DefaultHttpDataSource.Factory()
                .setUserAgent(store.userAgent())
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10000)
                .setReadTimeoutMs(if (item.section == Section.LIVE) 10000 else 20000)
                .setDefaultRequestProperties(mapOf("Accept" to "*/*"))
        )
    }

    val player = remember {
        // تهيئة آمنة: أي فشل في المكونات الاختيارية (WakeLock/decoder/renderers)
        // يرجع لمشغّل أساسي بدل انهيار التطبيق عند فتح قناة.
        runCatching { buildPlayer(ctx, store, trackSelector, true, item.section == Section.LIVE, httpHolder) }
            .getOrElse { buildPlayer(ctx, store, trackSelector, false, item.section == Section.LIVE, httpHolder) }
    }

    fun loadCurrent(resumeMs: Long) {
        runCatching {
            // ترويسات القناة (M3U) فوق الافتراضية؛ User-Agent القناة يطغى إن وُجد
            val props = mutableMapOf("Accept" to "*/*")
            currentItem.headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", true)) props[k] = v
            }
            httpHolder.factory
                .setUserAgent(
                    currentItem.headers.entries
                        .firstOrNull { it.key.equals("User-Agent", true) }?.value
                        ?: store.userAgent()
                )
                .setDefaultRequestProperties(props)
            val builder = MediaItem.Builder()
                .setUri(currentItem.streamUrl)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(currentItem.name).build())
            val mime = mimeForUrl(currentItem.streamUrl)
            when {
                // بديل واحد عند فشل الصيغة: إن كان HLS صريحًا جرّب الاستنتاج، والعكس
                useAltMime && mime == MimeTypes.APPLICATION_M3U8 -> { /* بلا mime */ }
                useAltMime && mime == null && isLive -> builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                mime != null -> builder.setMimeType(mime)
            }
            if (isLive) {
                builder.setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        // هدف ~15ث يناسب مقاطع 6ث؛ سرعة مرنة لملاحقة الحافة دون تثبيت 1.0
                        .setTargetOffsetMs(15000)
                        .setMinOffsetMs(8000)
                        .setMaxOffsetMs(45000)
                        .setMinPlaybackSpeed(0.97f)
                        .setMaxPlaybackSpeed(1.03f)
                        .build()
                )
            }
            player.setMediaItem(builder.build())
            if (!isLive && resumeMs > 5000) player.seekTo(resumeMs)
            if (!isLive) player.setPlaybackSpeed(speed)
            player.playWhenReady = true
            player.prepare()
        }.onFailure {
            reconnecting = false
            errorMsg = "تعذّر بدء التشغيل. تأكد من الإنترنت وصحة الحساب ثم حاول مجددًا."
        }
    }

    fun reconnect(reason: String) {
        if (attempts >= MAX_RECONNECT_ATTEMPTS) {
            errorMsg = "تعذّر تشغيل البث. تأكد من الإنترنت وصحة الحساب ثم حاول مجددًا."
            reconnecting = false
            return
        }
        attempts++
        reconnecting = true
        errorMsg = "$reason… إعادة اتصال ($attempts/$MAX_RECONNECT_ATTEMPTS)"
        resumeOverride = if (isLive) -1 else runCatching { player.currentPosition }.getOrDefault(-1L)
        reloadNonce++
    }

    /** تصنيف خطأ التشغيل: شبكة=إعادة، صلاحية/صيغة=رسالة فورية أو بديل واحد. */
    fun handlePlayerError(e: PlaybackException) {
        lastError = "${e.errorCodeName} (${e.errorCode})"
        var httpCode = 0
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) httpCode = cause.responseCode
            cause = cause.cause
        }
        when {
            e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                runCatching { player.seekToDefaultPosition(); player.prepare(); player.play() }
            }
            httpCode == 401 || httpCode == 403 ||
                e.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> {
                reconnecting = false
                errorMsg = "رفض السيرفر التشغيل (صلاحية/اشتراك). تأكد من حسابك أو جرّب قناة أخرى."
            }
            httpCode == 404 || httpCode == 410 ||
                e.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> {
                reconnecting = false
                errorMsg = "هذا البث غير موجود على السيرفر حاليًا. جرّب قناة أخرى أو حدّث القائمة."
            }
            e.errorCode in intArrayOf(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
            ) -> {
                if (!altMimeTried) {
                    altMimeTried = true; useAltMime = true
                    reconnect("صيغة البث غير واضحة، أجرّب طريقة أخرى")
                } else {
                    reconnecting = false
                    errorMsg = "صيغة هذا البث غير مدعومة أو تالفة على السيرفر."
                }
            }
            e.errorCode in intArrayOf(
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
            ) -> {
                reconnecting = false
                errorMsg = "جهازك لا يدعم ترميز هذا البث. جرّب جودة أقل أو فعّل فك التشفير البرمجي من الإعدادات."
            }
            else -> reconnect("انقطع البث")
        }
    }

    // التحميل الأول وتبديل القناة وإعادة الاتصال
    LaunchedEffect(currentItem.streamUrl, reloadNonce) {
        if (reloadNonce > 0) delay(reconnectBackoffMs(attempts))
        val resume = when {
            resumeOverride >= 0 -> resumeOverride
            else -> store.progressFor(currentItem.key())
        }
        resumeOverride = -1
        loadCurrent(resume)
    }
    LaunchedEffect(currentIndex) {
        attempts = 0; errorMsg = null; reconnecting = false; qualityManual = false
        altMimeTried = false; useAltMime = false
        // مسح تجاوزات المسارات عند تبديل القناة حتى لا ترث القناة الجديدة جودة/ترجمة قديمة
        runCatching {
            trackSelector.parameters = trackSelector.parameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
        }
        if (currentItem.section == Section.LIVE) store.addRecentChannel(currentItem)
    }

    // EPG الآن/التالي عند فتح القناة (عند الطلب فقط، مع كاش في طبقة البيانات)
    LaunchedEffect(currentItem.key()) {
        epgNow = null; epgNext = null
        val fetcher = epgFetcher
        if (fetcher != null && currentItem.section == Section.LIVE) {
            runCatching { fetcher(currentItem) }.getOrNull()?.let { programs ->
                val (now, next) = epgNowNext(programs, System.currentTimeMillis() / 1000)
                epgNow = now; epgNext = next
            }
        }
    }

    // أحدث قيم للمستمع حتى لا يعمل بقناة/حالة قديمة بعد تبديل القناة
    val latestItem by rememberUpdatedState(currentItem)
    val latestIsLive by rememberUpdatedState(isLive)
    val latestOnError by rememberUpdatedState<(PlaybackException) -> Unit>({ handlePlayerError(it) })
    val latestReconnect by rememberUpdatedState<(String) -> Unit>({ reconnect(it) })

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                runCatching {
                    buffering = state == Player.STATE_BUFFERING
                    if (state == Player.STATE_READY) {
                        // لا تصفير للعداد هنا؛ النبض يصفّره بعد تشغيل مستقر فقط
                        if (errorMsg?.contains("إعادة اتصال") == true) errorMsg = null
                        reconnecting = false
                    }
                    if (state == Player.STATE_ENDED) {
                        if (latestIsLive) latestReconnect("انتهى البث المباشر فجأة")
                        else store.clearProgress(latestItem.key())
                    }
                }
            }
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onTracksChanged(t: Tracks) { tracks = t }
            override fun onPlayerError(e: PlaybackException) {
                runCatching { latestOnError(e) }
                    .onFailure {
                        reconnecting = false
                        errorMsg = "تعذّر تشغيل البث. تأكد من الإنترنت وصحة الحساب ثم حاول مجددًا."
                    }
            }
        }
        val analytics = object : AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime, droppedFramesCount: Int, elapsedMs: Long
            ) {
                droppedFrames += droppedFramesCount
            }
        }
        player.addListener(listener)
        runCatching { player.addAnalyticsListener(analytics) }
        onDispose {
            runCatching {
                store.saveProgress(latestItem, player.currentPosition, player.duration.coerceAtLeast(0))
            }
            runCatching { player.removeListener(listener) }
            runCatching { player.removeAnalyticsListener(analytics) }
            runCatching { player.release() }
        }
    }

    // دورة الحياة: إيقاف عند الخلفية (إلا PiP)، واستئناف عند العودة إن كان يعمل
    DisposableEffect(activity) {
        val act = activity
        var wasPlaying = false
        val observer = LifecycleEventObserver { _, event ->
            runCatching {
                when (event) {
                    Lifecycle.Event.ON_STOP -> {
                        val pip = Build.VERSION.SDK_INT >= 26 && act?.isInPictureInPictureMode == true
                        if (!pip) {
                            wasPlaying = player.isPlaying || player.playWhenReady
                            store.saveProgress(latestItem, player.currentPosition, player.duration.coerceAtLeast(0))
                            player.pause()
                        }
                    }
                    Lifecycle.Event.ON_START -> {
                        if (wasPlaying) { player.play(); wasPlaying = false }
                    }
                    else -> {}
                }
            }
        }
        (act as? androidx.activity.ComponentActivity)?.lifecycle?.addObserver(observer)
        onDispose {
            (act as? androidx.activity.ComponentActivity)?.lifecycle?.removeObserver(observer)
        }
    }

    // نبض: الموضع + مراقبة التجمد/التخزين الطويل + PiP + حفظ التقدم
    LaunchedEffect(player, currentItem.streamUrl) {
        var bufferingSince = 0L
        var lastPos = -1L
        var frozenTicks = 0
        var saveTicks = 0
        var stableSince = 0L
        var reconnectSince = 0L
        while (true) {
            delay(500)
            // أي خطأ عابر في قراءة حالة المشغّل لا يقتل التطبيق
            runCatching {
            positionMs = player.currentPosition.coerceAtLeast(0)
            durationMs = player.duration.coerceAtLeast(0)
            bufferedMs = player.bufferedPosition.coerceAtLeast(0)
            isPlaying = player.isPlaying
            player.videoFormat?.let { f ->
                currentQuality = if (f.height > 0) "${f.height}p" else ""
            }
            if (Build.VERSION.SDK_INT >= 26) {
                inPip = activity?.isInPictureInPictureMode == true
            }
            val now = System.currentTimeMillis()
            // تشغيل مستقر متواصل 45ث يصفّر عداد إعادة الاتصال (لا كل READY)
            if (player.isPlaying && player.playbackState == Player.STATE_READY) {
                if (stableSince == 0L) stableSince = now
                else if (shouldResetReconnectAttempts(now - stableSince)) {
                    attempts = 0; stableSince = now
                }
            } else stableSince = 0
            // مراقب التجمّد يعمل حتى أثناء إعادة الاتصال بمهلة قصوى إجمالية
            if (reconnecting) {
                if (reconnectSince == 0L) reconnectSince = now
                else if (now - reconnectSince > 90000) {
                    reconnectSince = 0; reconnecting = false
                    errorMsg = "تعذّر تشغيل البث بعد محاولات متكررة. تأكد من الإنترنت وصحة الحساب ثم حاول مجددًا."
                }
            } else reconnectSince = 0
            if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                if (bufferingSince == 0L) bufferingSince = now
                else if (now - bufferingSince > 15000 && !reconnecting) {
                    bufferingSince = 0
                    reconnect("البث متجمد")
                }
            } else bufferingSince = 0
            if (player.isPlaying && player.playbackState == Player.STATE_READY) {
                if (positionMs == lastPos && !isLive) {
                    frozenTicks++
                    if (frozenTicks >= 16 && !reconnecting) { frozenTicks = 0; reconnect("توقف التشغيل") }
                } else frozenTicks = 0
            }
            lastPos = positionMs
            if (++saveTicks >= 10) {
                saveTicks = 0
                store.saveProgress(currentItem, player.currentPosition, player.duration.coerceAtLeast(0))
            }
            }
        }
    }

    // إخفاء التحكم تلقائيًا
    LaunchedEffect(controlsVisible, isPlaying, menu, locked) {
        if (controlsVisible && isPlaying && menu == PlayerMenu.NONE && !locked) {
            delay(4000)
            controlsVisible = false
        }
    }
    LaunchedEffect(gestureHint) {
        if (gestureHint != null) { delay(900); gestureHint = null }
    }
    LaunchedEffect(Unit) { runCatching { rootFocus.requestFocus() } }

    fun seekBy(deltaMs: Long) {
        if (isLive) return
        val target = (player.currentPosition + deltaMs).coerceIn(0, durationMs.coerceAtLeast(0))
        runCatching { player.seekTo(target) }
        gestureHint = if (deltaMs > 0) "+10 ثوانٍ" else "-10 ثوانٍ"
    }
    fun switchChannel(delta: Int) {
        if (!isLivePlaylist) return
        runCatching {
            store.saveProgress(currentItem, player.currentPosition, player.duration.coerceAtLeast(0))
        }
        previousIndex = safeIndex
        currentIndex = (safeIndex + delta + playlist.size) % playlist.size
        controlsVisible = true
    }
    fun lastChannel() {
        if (!isLivePlaylist || previousIndex !in playlist.indices || previousIndex == safeIndex) return
        val target = previousIndex
        previousIndex = safeIndex
        currentIndex = target
        controlsVisible = true
    }
    fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26 && activity != null) {
            runCatching {
                activity.enterPictureInPictureMode(
                    PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
                )
            }
        }
    }
    // PiP تلقائي عند مغادرة التطبيق أثناء التشغيل (حيث يدعم الجهاز)
    val latestPipAction by rememberUpdatedState {
        if (store.autoPip() && (player.isPlaying || player.playWhenReady)) enterPip()
    }
    DisposableEffect(activity) {
        val main = activity as? MainActivity
        main?.pipCallback = { latestPipAction() }
        onDispose { if (main?.pipCallback != null) main.pipCallback = null }
    }

    val resize = ResizeOptions[resizeIdx]

    // ريموت Android TV: أي مفتاح يُظهر التحكم؛ عند الإخفاء الأسهم/OK تتحكم مباشرة،
    // وعند الإظهار تتنقل الأسهم بين الأزرار. مفاتيح الوسائط/القنوات تعمل دائمًا.
    fun handleRemoteKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean {
        val native = event.nativeKeyEvent
        if (native.action != KeyEvent.ACTION_DOWN) return false
        val code = native.keyCode
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) return false
        if (locked) { controlsVisible = true; return code != KeyEvent.KEYCODE_VOLUME_UP &&
            code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_MUTE }
        val wasVisible = controlsVisible
        controlsVisible = true
        when (code) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE -> return false
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (player.isPlaying) player.pause() else player.play(); return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> { player.pause(); return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (isLivePlaylist) switchChannel(1) else seekBy(10000); return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (isLivePlaylist) switchChannel(-1) else seekBy(-10000); return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(30000); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-30000); return true }
            KeyEvent.KEYCODE_LAST_CHANNEL -> { lastChannel(); return true }
        }
        if (wasVisible && menu == PlayerMenu.NONE) return false // تنقّل D-pad بين الأزرار
        if (menu != PlayerMenu.NONE) return false
        return when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> {
                if (player.isPlaying) player.pause() else player.play(); true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isLivePlaylist) switchChannel(-1) else seekBy(-10000); true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isLivePlaylist) switchChannel(1) else seekBy(10000); true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isLivePlaylist) switchChannel(-1); true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isLivePlaylist) switchChannel(1); true
            }
            else -> false
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(rootFocus)
            .onPreviewKeyEvent { handleRemoteKey(it) }
            .focusable()
    ) {
        // سطح الفيديو
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val videoModifier = if (resize.forcedRatio != null) {
                Modifier.fillMaxWidth().aspectRatio(resize.forcedRatio)
            } else Modifier.fillMaxSize()
            AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        this.player = player
                        useController = false
                        resizeMode = resize.mode
                        keepScreenOn = true
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                },
                update = { it.player = player; it.resizeMode = resize.mode },
                modifier = videoModifier
            )
        }

        // طبقة اللمس: نقرة للتحكم، نقرة مزدوجة للتقديم/الترجيع
        if (!locked && !inPip) {
            Box(
                Modifier.fillMaxSize().pointerInput(isLive) {
                    detectTapGestures(
                        onTap = { controlsVisible = !controlsVisible },
                        onDoubleTap = { offset ->
                            when {
                                isLive -> controlsVisible = !controlsVisible
                                offset.x < size.width * 0.4f -> seekBy(-10000)
                                offset.x > size.width * 0.6f -> seekBy(10000)
                                else -> if (player.isPlaying) player.pause() else player.play()
                            }
                            controlsVisible = true
                        }
                    )
                }
            )
            // سحب عمودي: يسار = سطوع، يمين = صوت
            Row(Modifier.fillMaxSize().padding(vertical = 90.dp)) {
                Box(
                    Modifier.weight(1f).fillMaxHeight().pointerInput(Unit) {
                        detectVerticalDragGestures { change, dragAmount ->
                            change.consume()
                            val win = activity?.window ?: return@detectVerticalDragGestures
                            val cur = if (win.attributes.screenBrightness < 0) 0.5f
                                else win.attributes.screenBrightness
                            val next = (cur - dragAmount / size.height).coerceIn(0.01f, 1f)
                            win.attributes = win.attributes.apply { screenBrightness = next }
                            gestureHint = "السطوع ${(next * 100).toInt()}%"
                        }
                    }
                )
                Spacer(Modifier.weight(2f))
                Box(
                    Modifier.weight(1f).fillMaxHeight().pointerInput(Unit) {
                        detectVerticalDragGestures { change, dragAmount ->
                            change.consume()
                            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                            val step = (-dragAmount / size.height * max * 1.5f).toInt()
                                .let { if (it == 0) (if (dragAmount < 0) 1 else -1) else it }
                            val next = (cur + step).coerceIn(0, max)
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                            gestureHint = "الصوت ${(next * 100 / max.coerceAtLeast(1))}%"
                        }
                    }
                )
            }
        }

        // مؤشر الإيماءات
        gestureHint?.let { hint ->
            Box(
                Modifier.align(Alignment.Center).clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.65f)).padding(horizontal = 22.dp, vertical = 12.dp)
            ) { Text(hint, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
        }

        if (buffering && errorMsg == null && !inPip) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = AccentOrange, modifier = Modifier.size(52.dp), strokeWidth = 4.dp)
                Spacer(Modifier.height(10.dp))
                Text("جارٍ التحميل…", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp)
            }
        }

        // قفل الشاشة
        if (locked && !inPip) {
            IconButton(
                onClick = { locked = false; controlsVisible = true },
                modifier = Modifier.align(Alignment.BottomStart).padding(18.dp)
                    .clip(CircleShape).background(Color.Black.copy(alpha = 0.55f))
            ) { Icon(Icons.Filled.Lock, "فتح القفل", tint = Color.White) }
        }

        // واجهة التحكم
        AnimatedVisibility(
            visible = controlsVisible && !locked && !inPip,
            enter = fadeIn(), exit = fadeOut()
        ) {
            Box(Modifier.fillMaxSize()) {
                // الشريط العلوي
                Row(
                    Modifier.fillMaxWidth().align(Alignment.TopCenter)
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, "رجوع", tint = Color.White)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(currentItem.name, color = Color.White, fontWeight = FontWeight.Bold,
                            fontSize = 17.sp, maxLines = 1)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isLive) {
                                Box(Modifier.clip(RoundedCornerShape(4.dp)).background(DS.Live)
                                    .padding(horizontal = 6.dp, vertical = 1.dp)) {
                                    Text("مباشر", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            if (currentQuality.isNotEmpty()) {
                                Text(currentQuality + if (qualityManual) "" else " • تلقائي",
                                    color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                            }
                        }
                        if (epgNow != null || epgNext != null) {
                            Text(
                                listOfNotNull(
                                    epgNow?.let { "الآن: ${it.title}" },
                                    epgNext?.let { "التالي: ${it.title}" }
                                ).joinToString("  •  "),
                                color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp, maxLines = 1
                            )
                        }
                    }
                    IconButton(onClick = { menu = PlayerMenu.QUALITY }) {
                        Icon(Icons.Filled.HighQuality, "الجودة", tint = Color.White)
                    }
                    IconButton(onClick = { menu = PlayerMenu.ASPECT }) {
                        Icon(Icons.Filled.AspectRatio, "أبعاد العرض", tint = Color.White)
                    }
                    IconButton(onClick = {
                        orientationMode = (orientationMode + 1) % 3
                        store.setOrientationMode(orientationMode)
                        gestureHint = when (orientationMode) { 1 -> "أفقي"; 2 -> "طولي"; else -> "اتجاه تلقائي" }
                    }) {
                        Icon(Icons.Filled.ScreenRotation, "الاتجاه", tint = Color.White)
                    }
                    if (Build.VERSION.SDK_INT >= 26) {
                        IconButton(onClick = { enterPip() }) {
                            Icon(Icons.Filled.PictureInPictureAlt, "صورة داخل صورة", tint = Color.White)
                        }
                    }
                    IconButton(onClick = { menu = PlayerMenu.INFO }) {
                        Icon(Icons.Filled.Info, "معلومات البث", tint = Color.White)
                    }
                    IconButton(onClick = { locked = true; controlsVisible = false }) {
                        Icon(Icons.Filled.LockOpen, "قفل الشاشة", tint = Color.White)
                    }
                }

                // أزرار الوسط
                Row(
                    Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    if (isLivePlaylist) {
                        CircleControl(Icons.Filled.SkipPrevious, "القناة السابقة", 52) { switchChannel(-1) }
                    } else if (!isLive) {
                        CircleControl(Icons.Filled.Replay10, "ترجيع 10 ثوانٍ", 52) { seekBy(-10000) }
                    }
                    IconButton(
                        onClick = { if (player.isPlaying) player.pause() else player.play() },
                        modifier = Modifier.size(76.dp).clip(CircleShape)
                            .background(AccentOrange).focusRequester(playFocus).focusable()
                    ) {
                        Icon(
                            if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            if (isPlaying) "إيقاف" else "تشغيل",
                            tint = Color.White, modifier = Modifier.size(44.dp)
                        )
                    }
                    if (isLivePlaylist) {
                        CircleControl(Icons.Filled.SkipNext, "القناة التالية", 52) { switchChannel(1) }
                    } else if (!isLive) {
                        CircleControl(Icons.Filled.Forward10, "تقديم 10 ثوانٍ", 52) { seekBy(10000) }
                    }
                }

                // الشريط السفلي
                Column(
                    Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    if (!isLive && durationMs > 0) {
                        val shown = scrubbing ?: positionMs.toFloat()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(fmtTime(shown.toLong()), color = Color.White, fontSize = 13.sp)
                            Slider(
                                value = shown.coerceIn(0f, durationMs.toFloat()),
                                onValueChange = { scrubbing = it },
                                onValueChangeFinished = {
                                    scrubbing?.let { player.seekTo(it.toLong()) }
                                    scrubbing = null
                                },
                                valueRange = 0f..durationMs.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = AccentOrange, activeTrackColor = AccentOrange,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.35f)
                                ),
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                            )
                            Text(fmtTime(durationMs), color = Color.White, fontSize = 13.sp)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isLive) {
                                TextButton(onClick = { player.seekToDefaultPosition(); player.play() }) {
                                    Text("العودة للبث المباشر", color = AccentOrange, fontWeight = FontWeight.Bold)
                                }
                                if (isLivePlaylist && previousIndex in playlist.indices) {
                                    TextButton(onClick = { lastChannel() }) {
                                        Icon(Icons.Filled.SwapHoriz, null, tint = Color.White, modifier = Modifier.size(20.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("آخر قناة", color = Color.White)
                                    }
                                }
                            } else {
                                TextButton(onClick = { menu = PlayerMenu.SPEED }) {
                                    Icon(Icons.Filled.Speed, null, tint = Color.White, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("${speed}×", color = Color.White)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { menu = PlayerMenu.AUDIO }) {
                                Icon(Icons.Filled.Audiotrack, "الصوت", tint = Color.White)
                            }
                            IconButton(onClick = { menu = PlayerMenu.SUBS }) {
                                Icon(Icons.Filled.Subtitles, "الترجمة", tint = Color.White)
                            }
                            TextButton(onClick = {
                                resizeIdx = (resizeIdx + 1) % ResizeOptions.size
                                store.setResizeMode(resizeIdx)
                                gestureHint = ResizeOptions[resizeIdx].label
                            }) {
                                Icon(Icons.Filled.Fullscreen, null, tint = Color.White, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(ResizeOptions[resizeIdx].label, color = Color.White, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }

        // رسالة الخطأ / إعادة الاتصال
        errorMsg?.let { msg ->
            Column(
                Modifier.align(Alignment.Center).clip(RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.78f)).padding(26.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (reconnecting) {
                    CircularProgressIndicator(color = AccentOrange)
                    Spacer(Modifier.height(12.dp))
                }
                Text(msg, color = Color.White, fontSize = 16.sp)
                if (!reconnecting) {
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                attempts = 0; altMimeTried = false; useAltMime = false
                                errorMsg = null; reconnect("إعادة المحاولة")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AccentOrange)
                        ) { Text("إعادة المحاولة") }
                        OutlinedButton(onClick = onBack) { Text("رجوع", color = Color.White) }
                    }
                }
            }
        }
    }

    // قوائم الخيارات
    when (menu) {
        PlayerMenu.NONE -> {}
        PlayerMenu.ASPECT -> OptionDialog(
            title = "أبعاد العرض",
            options = ResizeOptions.mapIndexed { i, o -> TrackOption(o.label, null, i, i == resizeIdx) },
            onDismiss = { menu = PlayerMenu.NONE }
        ) { opt ->
            resizeIdx = opt.index; store.setResizeMode(resizeIdx); menu = PlayerMenu.NONE
        }
        PlayerMenu.SPEED -> OptionDialog(
            title = "سرعة التشغيل",
            options = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).mapIndexed { i, s ->
                TrackOption("${s}×", null, i, s == speed)
            },
            onDismiss = { menu = PlayerMenu.NONE }
        ) { opt ->
            speed = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)[opt.index]
            player.setPlaybackSpeed(speed); menu = PlayerMenu.NONE
        }
        PlayerMenu.QUALITY -> {
            val opts = mutableListOf(TrackOption("تلقائي (حسب النت)", null, -1, !qualityManual))
            tracks?.groups?.filter { it.type == C.TRACK_TYPE_VIDEO }?.forEach { g ->
                for (i in 0 until g.length) {
                    if (g.isTrackSupported(i)) {
                        opts.add(TrackOption(qualityLabel(g.getTrackFormat(i)), g, i, qualityManual && g.isTrackSelected(i)))
                    }
                }
            }
            OptionDialog("جودة الفيديو", opts, onDismiss = { menu = PlayerMenu.NONE }) { opt ->
                val b = trackSelector.parameters.buildUpon()
                if (opt.group == null) {
                    b.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    qualityManual = false
                } else {
                    b.setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.index))
                    qualityManual = true
                }
                trackSelector.parameters = b.build()
                menu = PlayerMenu.NONE
            }
        }
        PlayerMenu.AUDIO -> {
            val opts = mutableListOf<TrackOption>()
            tracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO }?.forEach { g ->
                for (i in 0 until g.length) {
                    if (g.isTrackSupported(i)) {
                        val f = g.getTrackFormat(i)
                        val label = listOfNotNull(
                            f.label, f.language?.uppercase(),
                            if (f.channelCount > 0) "${f.channelCount} قنوات" else null,
                            if (f.bitrate > 0) "${f.bitrate / 1000} kbps" else null
                        ).joinToString(" • ").ifBlank { "مسار صوتي ${opts.size + 1}" }
                        opts.add(TrackOption(label, g, i, g.isTrackSelected(i)))
                    }
                }
            }
            OptionDialog("مسار الصوت", opts, emptyText = "لا توجد مسارات صوتية متعددة",
                onDismiss = { menu = PlayerMenu.NONE }) { opt ->
                opt.group?.let { g ->
                    trackSelector.parameters = trackSelector.parameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, opt.index)).build()
                }
                menu = PlayerMenu.NONE
            }
        }
        PlayerMenu.SUBS -> {
            val textDisabled = trackSelector.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            val opts = mutableListOf(TrackOption("إيقاف الترجمة", null, -1, textDisabled))
            tracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT }?.forEach { g ->
                for (i in 0 until g.length) {
                    if (g.isTrackSupported(i)) {
                        val f = g.getTrackFormat(i)
                        val label = listOfNotNull(f.label, f.language?.uppercase())
                            .joinToString(" • ").ifBlank { "ترجمة ${opts.size}" }
                        opts.add(TrackOption(label, g, i, !textDisabled && g.isTrackSelected(i)))
                    }
                }
            }
            OptionDialog("الترجمة", opts, onDismiss = { menu = PlayerMenu.NONE }) { opt ->
                val b = trackSelector.parameters.buildUpon()
                if (opt.group == null) {
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                } else {
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.index))
                }
                trackSelector.parameters = b.build()
                menu = PlayerMenu.NONE
            }
        }
        PlayerMenu.INFO -> {
            val vf = player.videoFormat
            val af = player.audioFormat
            val lines = listOfNotNull(
                currentItem.name,
                vf?.let { "الفيديو: ${it.width}×${it.height}" +
                    (if (it.frameRate > 0) " • ${it.frameRate.toInt()}fps" else "") +
                    (if (it.bitrate > 0) " • %.1f Mbps".format(it.bitrate / 1_000_000f) else "") +
                    (it.codecs?.let { c -> " • $c" } ?: "") },
                af?.let { "الصوت: " + listOfNotNull(it.language?.uppercase(),
                    if (it.channelCount > 0) "${it.channelCount} قنوات" else null,
                    if (it.bitrate > 0) "${it.bitrate / 1000} kbps" else null,
                    it.codecs).joinToString(" • ") },
                "المخزن المؤقت: ${fmtTime((bufferedMs - positionMs).coerceAtLeast(0))}",
                "تقدير سرعة النت: %.1f Mbps".format(
                    runCatching { SharedBandwidth.get(ctx).bitrateEstimate }.getOrDefault(0L) / 1_000_000f
                ),
                "وضع البفر: " + when (store.bufferMode()) { 0 -> "سريع"; 2 -> "مستقر"; else -> "متوازن" } +
                    " • فك التشفير: " + if (store.decoderMode() == 1) "برمجي مفضّل" else "عتادي/تلقائي",
                "إطارات ساقطة: $droppedFrames",
                if (lastError.isNotBlank()) "آخر خطأ: $lastError" else null,
                "أبعاد العرض: ${ResizeOptions[resizeIdx].label}",
                if (isLive) "بث مباشر" else "الموضع: ${fmtTime(positionMs)} / ${fmtTime(durationMs)}"
            )
            AlertDialog(
                onDismissRequest = { menu = PlayerMenu.NONE },
                title = { Text("معلومات البث") },
                text = { Column { lines.forEach { Text(it, modifier = Modifier.padding(vertical = 2.dp)) } } },
                confirmButton = {
                    TextButton(onClick = { menu = PlayerMenu.NONE }) { Text("إغلاق") }
                }
            )
        }
    }
}

@Composable
private fun CircleControl(icon: ImageVector, desc: String, sizeDp: Int, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(sizeDp.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))
    ) {
        Icon(icon, desc, tint = Color.White, modifier = Modifier.size((sizeDp * 0.55).dp))
    }
}

@Composable
private fun OptionDialog(
    title: String,
    options: List<TrackOption>,
    emptyText: String = "لا توجد خيارات متاحة",
    onDismiss: () -> Unit,
    onPick: (TrackOption) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                if (options.isEmpty()) Text(emptyText)
                options.forEach { opt ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .clickable { onPick(opt) }.focusable()
                            .padding(horizontal = 12.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(opt.label, modifier = Modifier.weight(1f),
                            fontWeight = if (opt.selected) FontWeight.Bold else FontWeight.Normal)
                        if (opt.selected) Icon(Icons.Filled.Check, null, tint = AccentOrange)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("إغلاق") }
        }
    )
}
