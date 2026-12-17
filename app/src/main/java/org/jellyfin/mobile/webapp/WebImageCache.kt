package org.jellyfin.mobile.webapp

import android.content.Context
import android.net.Uri
import android.util.LruCache
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.core.net.toUri
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Crow's Nest: two-tier local cache (24 MB RAM LRU + 256 MB persistent TV disk cache) for Jellyfin
 * images, posters, logos, and icons.
 *
 * - URLs carrying a Jellyfin `tag=` query parameter are content-addressed: whenever artwork changes
 *   on the server, Jellyfin emits a new `tag`. These are cached immutably in RAM + TV flash and
 *   served in <1 ms with zero network round-trips.
 * - Untagged images/icons/fonts are cached on TV flash and use HTTP ETag / Last-Modified
 *   revalidation so they only check for updates instead of re-downloading every time.
 * - Requests normalize `Accept` (preferring compact WebP) and strip `Vary` on cached assets so
 *   `<img>`, CSS `background-image`, and `fetch()` all share one unified cache entry.
 */
class WebImageCache(
    context: Context,
    baseClient: OkHttpClient,
    serverHostname: String,
) {
    private class RamEntry(
        val bytes: ByteArray,
        val mimeType: String,
        val charset: String?,
    )

    private val serverUri: Uri? = runCatching { serverHostname.trimEnd('/').toUri() }.getOrNull()

    private val ramCache = object : LruCache<String, RamEntry>(RAM_CACHE_BYTES) {
        override fun sizeOf(key: String, value: RamEntry): Int = value.bytes.size
    }

    private val client: OkHttpClient = baseClient.newBuilder()
        .cache(Cache(File(context.cacheDir, CACHE_DIR_NAME), CACHE_SIZE_BYTES))
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 16
        })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val req = chain.request()
            val res = chain.proceed(req)
            if (!res.isSuccessful) return@addNetworkInterceptor res

            val reqPath = req.url.encodedPath.lowercase(Locale.ROOT)
            val isImmutable = !req.url.queryParameter("tag").isNullOrEmpty() ||
                isVersionedStaticBundle(reqPath, req.url.encodedQuery)
            val builder = res.newBuilder()
                .removeHeader("Pragma")
                .removeHeader("Vary")

            if (isImmutable) {
                builder.header("Cache-Control", IMMUTABLE_CACHE_CONTROL)
            } else {
                val cc = res.header("Cache-Control").orEmpty()
                if (cc.isEmpty() || cc.contains("no-store", ignoreCase = true)) {
                    builder.header("Cache-Control", REVALIDATE_CACHE_CONTROL)
                }
            }
            builder.build()
        }
        .build()

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val uri = request.url
        val server = serverUri ?: return null
        if (!uri.host.equals(server.host, ignoreCase = true) || effectivePort(uri) != effectivePort(server)) {
            return null
        }

        val path = uri.path?.lowercase(Locale.ROOT) ?: return null
        val isVersionedBundle = isVersionedStaticBundle(path, uri.query)
        if (!isCacheableAsset(path) && !isVersionedBundle) return null

        val urlStr = uri.toString()
        val hasTag = !uri.getQueryParameter("tag").isNullOrEmpty()
        val isImmutable = hasTag || isVersionedBundle

        // Tier 1: instant RAM hit for immutable tagged images (<0.5 ms, zero flash I/O)
        if (hasTag) {
            ramCache.get(urlStr)?.let { hit ->
                val headers = HashMap<String, String>(3)
                headers["Cache-Control"] = IMMUTABLE_CACHE_CONTROL
                request.requestHeaders["Origin"]?.let { headers["Access-Control-Allow-Origin"] = it }
                headers["X-CrowsNest-Cache"] = "RAM"
                return WebResourceResponse(
                    hit.mimeType,
                    hit.charset,
                    200,
                    "OK",
                    headers,
                    ByteArrayInputStream(hit.bytes),
                )
            }
        }

        val reqBuilder = Request.Builder().url(urlStr)

        // Normalize Accept for images so <img>, CSS background-image, and fetch() all hit one cache entry
        // and consistently receive compact WebP from Jellyfin.
        if (path.contains("/images/")) {
            reqBuilder.header("Accept", IMAGE_ACCEPT_HEADER)
        } else {
            request.requestHeaders["Accept"]?.let { reqBuilder.header("Accept", it) }
        }
        request.requestHeaders["Authorization"]?.let { reqBuilder.header("Authorization", it) }

        if (isImmutable) {
            reqBuilder.cacheControl(
                CacheControl.Builder()
                    .maxAge(365, TimeUnit.DAYS)
                    .maxStale(365, TimeUnit.DAYS)
                    .build(),
            )
        }

        return try {
            val response = client.newCall(reqBuilder.build()).execute()
            if (!response.isSuccessful) {
                response.close()
                return null
            }

            val body = response.body ?: run {
                response.close()
                return null
            }
            val contentType = body.contentType()
            val mimeType = contentType?.let { "${it.type}/${it.subtype}" } ?: guessMimeType(path)
            val charset = contentType?.charset()?.name()
            val cacheHit = response.networkResponse == null

            val headers = HashMap<String, String>(5)
            if (isImmutable) {
                headers["Cache-Control"] = IMMUTABLE_CACHE_CONTROL
            } else {
                response.header("Cache-Control")?.let { headers["Cache-Control"] = it }
                response.header("ETag")?.let { headers["ETag"] = it }
            }
            val corsOrigin = response.header("Access-Control-Allow-Origin")
                ?: request.requestHeaders["Origin"]
            if (corsOrigin != null) {
                headers["Access-Control-Allow-Origin"] = corsOrigin
            }
            headers["X-CrowsNest-Cache"] = if (cacheHit) "DISK" else "MISS"

            // Populate RAM LRU for tagged images up to 512 KB so repeat visits skip flash I/O too
            val contentLength = body.contentLength()
            if (hasTag && contentLength in 1..MAX_RAM_ENTRY_BYTES) {
                val bytes = response.use { body.bytes() }
                if (bytes.size <= MAX_RAM_ENTRY_BYTES) {
                    ramCache.put(urlStr, RamEntry(bytes, mimeType, charset))
                }
                return WebResourceResponse(
                    mimeType,
                    charset,
                    response.code,
                    response.message.ifEmpty { "OK" },
                    headers,
                    ByteArrayInputStream(bytes),
                )
            }

            WebResourceResponse(
                mimeType,
                charset,
                response.code,
                response.message.ifEmpty { "OK" },
                headers,
                body.byteStream(),
            )
        } catch (e: Exception) {
            Timber.d(e, "WebImageCache fallback for %s", uri)
            null
        }
    }

    private fun isCacheableAsset(path: String): Boolean {
        if (path.contains("/images/")) return true
        return path.endsWith(".png") ||
            path.endsWith(".jpg") ||
            path.endsWith(".jpeg") ||
            path.endsWith(".webp") ||
            path.endsWith(".svg") ||
            path.endsWith(".ico") ||
            path.endsWith(".woff2") ||
            path.endsWith(".woff")
    }

    /**
     * Content-hashed / versioned web bundles (webpack chunks, Jellyfin bundles, plugin bundles with ?v=).
     * Never matches index.html, JavaScriptInjector scripts, or live API endpoints.
     */
    private fun isVersionedStaticBundle(path: String, query: String?): Boolean {
        // Scripts and styles are left to the WebView's own HTTP cache: responses supplied through
        // shouldInterceptRequest never get V8's compiled-code cache, so every launch recompiled all of
        // jellyfin-web (~1 s for the main bundle alone on the TV box).
        if (!CACHE_WEB_BUNDLES) return false
        if (path.contains("/javascriptinjector/") || path.endsWith(".html")) return false
        if (!(path.endsWith(".js") || path.endsWith(".css"))) return false
        val hasQuery = !query.isNullOrEmpty()
        if (path.startsWith("/web/")) {
            return hasQuery || path.contains(".chunk.") || path.contains(".bundle.")
        }
        if (path.startsWith("/jellyfinenhanced/") && hasQuery) return true
        return false
    }

    private fun effectivePort(uri: Uri): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    private fun guessMimeType(path: String): String = when {
        path.endsWith(".js") -> "application/javascript"
        path.endsWith(".css") -> "text/css"
        path.endsWith(".webp") -> "image/webp"
        path.endsWith(".png") -> "image/png"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".ico") -> "image/x-icon"
        path.endsWith(".woff2") -> "font/woff2"
        path.endsWith(".woff") -> "font/woff"
        else -> "image/jpeg"
    }

    companion object {
        private const val CACHE_WEB_BUNDLES = false
        private const val CACHE_DIR_NAME = "web_images"
        private const val CACHE_SIZE_BYTES = 320L * 1024L * 1024L
        private const val RAM_CACHE_BYTES = 24 * 1024 * 1024
        private const val MAX_RAM_ENTRY_BYTES = 512 * 1024
        private const val IMMUTABLE_CACHE_CONTROL = "public, max-age=31536000, immutable"
        private const val REVALIDATE_CACHE_CONTROL = "public, max-age=300, must-revalidate"
        private const val IMAGE_ACCEPT_HEADER = "image/webp,image/png,image/jpeg,image/*;q=0.8"
    }
}
