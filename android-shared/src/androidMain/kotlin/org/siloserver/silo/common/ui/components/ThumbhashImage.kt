package org.siloserver.silo.common.ui.components

import android.util.Base64
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.CrossfadePainter
import coil3.compose.asPainter
import coil3.compose.rememberAsyncImagePainter
import coil3.compose.rememberConstraintsSizeResolver
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.decode.DataSource
import coil3.network.HttpException
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.images.ArtworkRetryPolicy
import org.siloserver.silo.common.ui.LocalDescribedAsWhole
import org.siloserver.silo.common.ui.PlainImage
import org.siloserver.silo.common.ui.plainClipToBounds
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val DefaultPlaceholderColor = Color(0xFF1A1D27)

/**
 * Optional feed-scoped gate for presenting newly decoded full-size artwork.
 * The value is a [State] so a scrolling container can provide one stable object
 * without recomposing its entire subtree whenever motion starts or stops.
 */
val LocalImagePresentationDeferral = staticCompositionLocalOf<State<Boolean>?> { null }

/**
 * Provides [LocalImagePresentationDeferral] to [content] from
 * [scrollableState]'s motion, OR-combined with any deferral already in scope —
 * so a horizontal row nested in a vertical feed defers while either axis is
 * moving. Wrap the scroll container whose cells render [ThumbhashImage]s;
 * requests and decodes keep running during the gesture, only the first
 * presentation of freshly decoded artwork waits for the scroll to settle
 * (memory-cache hits still present immediately, keeping scroll-back instant).
 *
 * [scrollableState] MUST be the same instance driving the wrapped container
 * (`state = ...` on the LazyRow/LazyColumn/grid, or the `verticalScroll`
 * ScrollState). Passing a state no container drives compiles fine but the
 * gate never opens/closes — deferral silently does nothing.
 */
@Composable
fun DeferImagePresentationWhileScrolling(
    scrollableState: ScrollableState,
    content: @Composable () -> Unit,
) {
    val parent = LocalImagePresentationDeferral.current
    val combined = remember(scrollableState, parent) {
        derivedStateOf { parent?.value == true || scrollableState.isScrollInProgress }
    }
    CompositionLocalProvider(LocalImagePresentationDeferral provides combined, content = content)
}

/**
 * Process-wide cache of decoded ThumbHash placeholders, keyed by base64 hash.
 * Decoded placeholders are tiny (≤32×32 ARGB) but the decode is a per-pixel
 * cosine pass; caching keeps fast scrolling (and scroll-back) off that path.
 * Thread-safe ([LruCache] is internally synchronized).
 */
private val ThumbhashPainterCache = LruCache<String, BitmapPainter>(256)

private fun decodeThumbhashPainter(hash: String): BitmapPainter? =
    runCatching { ThumbHash.toImageBitmap(Base64.decode(hash, Base64.DEFAULT)) }
        .getOrNull()
        ?.let { BitmapPainter(it) }

/**
 * Async image with an instant ThumbHash blur-up placeholder.
 *
 * Decodes [thumbhash] (a tiny base64-encoded ThumbHash) into a small bitmap and
 * shows it immediately, crossfading to the full network image as it loads — so
 * posters/backdrops blur up instead of popping in from a flat color. The
 * ThumbHash stays up when the image fails to load, and a failure that can pass
 * is tried again while the image is on screen ([ArtworkRetryPolicy]). Falls
 * back to a neutral placeholder when no thumbhash is supplied or decoding fails.
 *
 * @param url The remote image URL to load.
 * @param thumbhash Base64-encoded ThumbHash for the instant blurred preview.
 * @param contentDescription Accessibility description for the image.
 * @param modifier Compose modifier.
 * @param contentScale How the image content should be scaled.
 * @param transparent When true, skip the opaque placeholder fill (e.g. logos).
 * @param decodeSizePx Optional max decode size (px). Caps bitmap memory where
 *   full resolution would be wasted — e.g. a heavily-blurred full-screen
 *   backdrop. Null lets Coil size to the layout bounds.
 * @param crossfadeMillis Duration of the ThumbHash-to-image fade. Surfaces
 *   with a coordinated transition can supply their shared timing token.
 * @param onSuccess Optional signal that the full image has decoded. Useful for
 *   keeping a semantic fallback visible until transparent artwork is ready.
 * @param cacheKey Overrides the memory/disk cache key, which otherwise defaults
 *   to [url]. Needed when the URL is not stable for the same bytes — a
 *   presigned profile-avatar URL re-signs its query on every fetch, so keying
 *   by the URL would miss the cache every time. Must still be unique per image.
 * @param onError Optional signal that the fetch or decode failed, so the caller
 *   can retire the URL and fall back rather than leave an empty box. Called for
 *   the first failure of a URL, not again for each retry.
 * @param onMissing Also called when the server reports HTTP 404 or 410.
 * @param defaultArtwork For posters, covers and stills: when the image is
 *   missing or fails to load and there is no ThumbHash, show [DefaultArtwork]
 *   with this kind's mark instead of the flat placeholder. Null keeps the
 *   flat placeholder.
 */
@Composable
fun ThumbhashImage(
    url: String?,
    thumbhash: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    /** Where a non-filling ([ContentScale.Fit]) image sits inside its bounds. */
    alignment: Alignment = Alignment.Center,
    transparent: Boolean = false,
    decodeSizePx: Int? = null,
    crossfadeMillis: Int = 300,
    onSuccess: (() -> Unit)? = null,
    cacheKey: String? = null,
    onError: (() -> Unit)? = null,
    /** Applied to the loaded image only — used by the blurred page backdrop. */
    colorFilter: ColorFilter? = null,
    defaultArtwork: DefaultArtworkKind? = null,
    /**
     * When [url] changes, keeps drawing the image the previous URL loaded,
     * while it is still in the memory cache, until the new one is ready,
     * instead of dropping back to the ThumbHash. A detail hero uses it to
     * keep the opening card's artwork while the full-size image loads.
     */
    holdPreviousImage: Boolean = false,
    onMissing: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val deferPresentationWhile = LocalImagePresentationDeferral.current
    val requestKey = cacheKey ?: url
    var loadedKey by remember { mutableStateOf<String?>(null) }
    val heldImage = remember(requestKey) {
        // Only while another image is on its way: a URL withdrawn on
        // purpose (a spoiler-hidden still) must not leave the old pixels up.
        loadedKey?.takeIf { holdPreviousImage && !url.isNullOrBlank() && it != requestKey }
            ?.let { context.imageLoader.memoryCache?.get(MemoryCache.Key(it))?.image?.asPainter(context) }
    }
    val rememberLoaded = { if (holdPreviousImage) loadedKey = requestKey }

    // Cached placeholders resolve synchronously (instant on scroll-back); a cold
    // hash decodes off the composition thread and blurs up a frame later, so the
    // per-cell cosine decode never blocks scrolling.
    val cachedPlaceholder = remember(thumbhash) {
        thumbhash?.takeIf { it.isNotBlank() }?.let { ThumbhashPainterCache.get(it) }
    }
    // Set when a nonblank ThumbHash fails to decode, so the image can fall back
    // to the default artwork rather than wait on a placeholder that never comes.
    var thumbhashUnusable by remember(thumbhash) { mutableStateOf(false) }
    // Plain `val` (not `by`) so the null-checked `placeholder` smart-casts below.
    val thumbhashPlaceholder = produceState(initialValue = cachedPlaceholder, thumbhash, cachedPlaceholder) {
        if (cachedPlaceholder != null) return@produceState
        val hash = thumbhash?.takeIf { it.isNotBlank() } ?: run {
            value = null
            return@produceState
        }
        val decoded = withContext(Dispatchers.Default) { decodeThumbhashPainter(hash) }
        if (decoded != null) ThumbhashPainterCache.put(hash, decoded) else thumbhashUnusable = true
        value = decoded
    }.value
    val placeholder = heldImage ?: thumbhashPlaceholder
    val hasUsableThumbhash = !thumbhash.isNullOrBlank() && !thumbhashUnusable

    if (url.isNullOrBlank()) {
        when {
            placeholder != null -> Image(
                painter = placeholder,
                contentDescription = contentDescription,
                contentScale = contentScale,
                modifier = modifier,
            )
            // Waits on a ThumbHash still decoding, so it doesn't flash the
            // default artwork first.
            defaultArtwork != null && !hasUsableThumbhash ->
                DefaultArtwork(defaultArtwork, modifier = modifier, contentDescription = contentDescription)
            !transparent -> Box(modifier = modifier.background(DefaultPlaceholderColor))
        }
        return
    }

    val retry = rememberArtworkRetry(url)
    // A failed load keeps the ThumbHash; only without one does a poster fall
    // back to the default artwork, once no retry is on its way.
    val failedArtwork = defaultArtwork?.takeIf { retry.failed && !hasUsableThumbhash }
    val reportError: (AsyncImagePainter.State.Error) -> Unit = { error ->
        val isFirstFailure = retry.onFailure(error.result.throwable)
        when ((error.result.throwable as? HttpException)?.response?.code) {
            404, 410 -> onMissing?.invoke()
        }
        if (isFirstFailure) onError?.invoke()
    }

    val model = remember(url, decodeSizePx, cacheKey) {
        ImageRequest.Builder(context)
            .data(url)
            // Faded in here instead; see [fadingSinceNow].
            .crossfade(false)
            .apply { decodeSizePx?.let { size(it) } }
            .apply {
                cacheKey?.let {
                    memoryCacheKey(it)
                    diskCacheKey(it)
                }
            }
            .build()
    }

    if (deferPresentationWhile == null) {
        if (failedArtwork != null) {
            DefaultArtwork(failedArtwork, modifier = modifier, contentDescription = contentDescription)
            return
        }
        // Coil doesn't load an equal request again, so a retry is a new image.
        key(retry.attempt) {
        ArtworkImage(
            model = model,
            contentDescription = contentDescription,
            contentScale = contentScale,
            alignment = alignment,
            placeholder = placeholder,
            fadeMillis = crossfadeMillis,
            colorFilter = colorFilter,
            onSuccess = {
                retry.onSuccess()
                rememberLoaded()
                onSuccess?.invoke()
            },
            onError = reportError,
            modifier = when {
                transparent || placeholder != null -> modifier
                else -> modifier.background(DefaultPlaceholderColor)
            },
        )
        }
        return
    }

    // This branch performs its own reveal: a cover underneath, and a draw gate
    // that opens once. The image must NOT also fade in by itself. With no
    // thumbhash to stand in (hero backdrops and title logos frequently have
    // none) it would dissolve up from the page behind it. Instead it fades in
    // over the cover, which stays drawn until the fade completes.
    //
    // Keep request/decode/cache work moving during a fling, but do not ask the
    // renderer to import a newly completed hardware bitmap until the feed is
    // idle. drawWithContent is important here: merely covering the AsyncImage
    // with its placeholder would still draw (and upload) the bitmap underneath.
    // Once committed, the artwork stays committed through later gestures.
    var fullImageReady by remember(url) { mutableStateOf(false) }
    var fullImagePresented by remember(url) { mutableStateOf(false) }
    val requestedAtNanos = remember(url) { System.nanoTime() }
    val revealAlpha = remember(url) { Animatable(0f) }
    val revealComplete by remember(revealAlpha) { derivedStateOf { revealAlpha.value >= 1f } }
    val currentOnSuccess by rememberUpdatedState(onSuccess)
    val presentFullImage = {
        if (!fullImagePresented) {
            fullImagePresented = true
            currentOnSuccess?.invoke()
        }
    }

    LaunchedEffect(url, deferPresentationWhile, fullImageReady) {
        if (!fullImageReady || fullImagePresented) return@LaunchedEffect
        snapshotFlow { deferPresentationWhile.value }.first { isMoving -> !isMoving }
        presentFullImage()
    }

    LaunchedEffect(url, fullImagePresented) {
        if (!fullImagePresented || revealComplete) return@LaunchedEffect
        // Artwork that resolves before the cover has been seen (a memory-cache
        // hit on scroll-back) appears at once, as it always has. Anything the
        // viewer waited on fades in instead of cutting over.
        val waitedNanos = System.nanoTime() - requestedAtNanos
        if (crossfadeMillis <= 0 || waitedNanos < InstantRevealWindowNanos) {
            revealAlpha.snapTo(1f)
        } else {
            revealAlpha.animateTo(1f, tween(crossfadeMillis))
        }
    }

    Box(modifier = modifier) {
        if (!revealComplete) {
            when {
                placeholder != null -> Image(
                    painter = placeholder,
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
                )
                failedArtwork != null -> DefaultArtwork(failedArtwork, modifier = Modifier.fillMaxSize())
                !transparent -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(DefaultPlaceholderColor),
                )
            }
        }

        key(retry.attempt) {
        ArtworkImage(
            model = model,
            contentDescription = contentDescription,
            contentScale = contentScale,
            alignment = alignment,
            // Matches the cover above, so the swap at the gate is pixel-identical
            // when a thumbhash exists.
            placeholder = placeholder,
            fadeMillis = 0,
            colorFilter = colorFilter,
            onSuccess = { state ->
                retry.onSuccess()
                rememberLoaded()
                fullImageReady = true
                if (
                    state.result.dataSource == DataSource.MEMORY_CACHE ||
                    !deferPresentationWhile.value
                ) {
                    presentFullImage()
                }
            },
            onError = reportError,
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (revealComplete) {
                        Modifier
                    } else {
                        // ModulateAlpha fades the single bitmap draw without an
                        // offscreen layer.
                        Modifier.graphicsLayer {
                            alpha = revealAlpha.value
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                    },
                )
                .drawWithContent {
                    if (fullImagePresented) drawContent()
                },
        )
        }
    }
}

/**
 * [AsyncImage], except inside something that describes itself as a whole
 * ([LocalDescribedAsWhole]): there the picture is only drawn, where Coil's own
 * would still be an element to accessibility services.
 */
@Composable
private fun ArtworkImage(
    model: ImageRequest,
    contentDescription: String?,
    contentScale: ContentScale,
    alignment: Alignment,
    /** Also stands in after a failed load (offline, expired URL), so the blur-up never gives way to an empty box. */
    placeholder: Painter?,
    /** How long an image that had to be waited for takes to fade in, or 0. */
    fadeMillis: Int,
    colorFilter: ColorFilter?,
    onSuccess: (AsyncImagePainter.State.Success) -> Unit,
    onError: (AsyncImagePainter.State.Error) -> Unit,
    modifier: Modifier,
) {
    val look = { state: AsyncImagePainter.State ->
        when (state) {
            is AsyncImagePainter.State.Empty -> state
            is AsyncImagePainter.State.Loading -> state.copy(painter = placeholder ?: state.painter)
            is AsyncImagePainter.State.Error -> state.copy(painter = placeholder ?: state.painter)
            is AsyncImagePainter.State.Success ->
                if (fadeMillis <= 0 || state.result.dataSource == DataSource.MEMORY_CACHE) {
                    state
                } else {
                    state.copy(painter = state.painter.fadingSinceNow(placeholder, contentScale, fadeMillis))
                }
        }
    }
    val onState = { state: AsyncImagePainter.State ->
        when (state) {
            is AsyncImagePainter.State.Success -> onSuccess(state)
            is AsyncImagePainter.State.Error -> onError(state)
            else -> Unit
        }
    }
    if (!LocalDescribedAsWhole.current) {
        AsyncImage(
            model = model,
            contentDescription = contentDescription,
            contentScale = contentScale,
            alignment = alignment,
            transform = look,
            onState = onState,
            colorFilter = colorFilter,
            modifier = modifier,
        )
        return
    }
    val size = rememberConstraintsSizeResolver()
    val sized = remember(model, size) {
        if (model.defined.sizeResolver == null) model.newBuilder().size(size).build() else model
    }
    val painter = rememberAsyncImagePainter(
        model = sized,
        transform = look,
        onState = onState,
        contentScale = contentScale,
    )
    PlainImage(
        painter = painter,
        modifier = modifier.then(size).plainClipToBounds(),
        alignment = alignment,
        contentScale = contentScale,
        colorFilter = colorFilter,
    )
}

/**
 * This image fading in over [placeholder] from the moment it loaded. Coil's own
 * fade starts when the image is first drawn: artwork that loaded ahead of being
 * scrolled to then faded in as it arrived, a whole row of it at once.
 */
private fun Painter.fadingSinceNow(placeholder: Painter?, contentScale: ContentScale, millis: Int): Painter {
    val loadedAt: TimeMark = TimeSource.Monotonic.markNow()
    return CrossfadePainter(
        start = placeholder,
        end = this,
        contentScale = contentScale,
        duration = millis.milliseconds,
        timeSource = object : TimeSource {
            override fun markNow() = loadedAt
        },
    )
}

/** One image URL's failures while it is on screen, and the attempt being shown. */
private class ArtworkRetryState {
    var attempt by mutableIntStateOf(0)
        private set

    /** The last failure when it is worth another try; each one restarts the wait. */
    var pending by mutableStateOf<Failure?>(null)
        private set

    /** The load failed and nothing is on its way to replace it. */
    var failed by mutableStateOf(false)
        private set

    private var failures = 0
    private var reported = false

    class Failure(val wait: Duration?)

    /** Records a failed load; true for the URL's first one. */
    fun onFailure(error: Throwable): Boolean {
        failures++
        pending = if (ArtworkRetryPolicy.isRetryable(error)) Failure(ArtworkRetryPolicy.delayAfter(failures)) else null
        failed = pending?.wait == null
        val isFirst = !reported
        reported = true
        return isFirst
    }

    fun onSuccess() {
        failures = 0
        pending = null
        failed = false
    }

    /** Loads again; a screen that came back to the front starts the waits over. */
    fun retry(startOver: Boolean) {
        if (startOver) failures = 0
        pending = null
        failed = false
        attempt++
    }
}

/**
 * Tries [url] again after a failure that can pass: after a growing wait while
 * the screen is in front, and at once when it comes back to the front. An image
 * that loads costs only the remembered state.
 */
@Composable
private fun rememberArtworkRetry(url: String): ArtworkRetryState {
    val state = remember(url) { ArtworkRetryState() }
    val failure = state.pending ?: return state
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, failure) {
        // A failure while the screen was away counts as before its return.
        var cameBack = !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (cameBack) {
                state.retry(startOver = true)
            } else {
                cameBack = true
                failure.wait?.let {
                    delay(it)
                    state.retry(startOver = false)
                }
            }
        }
    }
    return state
}

/** A result this soon after the request was never visibly waited on. */
private const val InstantRevealWindowNanos = 100_000_000L
