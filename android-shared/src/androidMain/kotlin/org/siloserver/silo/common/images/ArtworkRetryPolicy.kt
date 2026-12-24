package org.siloserver.silo.common.images

import android.graphics.ImageDecoder
import android.os.Build
import coil3.network.HttpException
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * When artwork that failed to load while on screen is worth asking for again.
 *
 * A dropped connection or a server that is briefly unavailable is tried again
 * after 2, 5 and 15 seconds, and after that when the screen comes back to the
 * front. 401, 404 and 429 are never retried: the server answers an expired
 * artwork signature with 404, so only a new URL from a reload fixes it.
 */
internal object ArtworkRetryPolicy {
    private val delays = listOf(2.seconds, 5.seconds, 15.seconds)
    private val retryableStatusCodes = setOf(408, 500, 502, 503, 504)

    /** The wait after [failures] failures in a row, or null to stop until the screen returns. */
    fun delayAfter(failures: Int): Duration? = delays.getOrNull(failures - 1)

    /** Whether a later attempt can plausibly get past [error]. */
    fun isRetryable(error: Throwable): Boolean = when (error) {
        is HttpException -> error.response.code in retryableStatusCodes
        // An untrusted certificate stays untrusted.
        is SSLHandshakeException, is SSLPeerUnverifiedException -> false
        // Android reports a broken image as an IOException too, and it stays broken.
        is IOException -> Build.VERSION.SDK_INT < Build.VERSION_CODES.P || error !is ImageDecoder.DecodeException
        else -> false
    }
}
