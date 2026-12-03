package com.vimalinx.zcremoteshell.cache

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.vimalinx.zcremoteshell.model.CacheStats
import com.vimalinx.zcremoteshell.model.RevalidateOutcome
import com.vimalinx.zcremoteshell.security.OfficialLinkParser
import com.vimalinx.zcremoteshell.security.UrlSafetyGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Hardened, space-efficient local disk cache engine for ZCode Remote SPA:
 * - Strict no-redirect OkHttp client locked to https://zcode.z.ai with UrlSafetyGuard.safeDns.
 * - Transparent on-disk GZIP compression for compressible JS/CSS/JSON/SVG/WASM assets with
 *   streaming GZIPInputStream decompression (cuts disk footprint by ~70-75% with zero RAM spikes).
 * - One-time background migration compresses legacy uncompressed .bin entries in-place.
 * - Tight 32 MiB LRU cap (20 MiB prune target) + 14-day stale asset/HTML TTL eviction + no-store
 *   response header preventing duplicate WebView HTTP cache writes.
 * - Bounded striped locks (64 stripes), POSIX atomic rename, IOException fail-safe fallback,
 *   and strict response size caps (2 MiB HTML / 24 MiB single asset).
 */
class AssetCacheEngine(
    context: Context,
    private val isSwrEnabled: () -> Boolean,
    private val onUpdateStaged: (cacheKey: String, prefetchedCount: Int) -> Unit,
) {
    private val appContext = context.applicationContext
    private val rootDir = File(appContext.cacheDir, "remote_shell_cache_v1")
    private val assetsDir = File(rootDir, "immutable").apply { mkdirs() }
    private val htmlDir = File(rootDir, "html").apply { mkdirs() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lockStripes = Array(64) { Any() }
    private val revalidatingKeys = ConcurrentHashMap<String, AtomicBoolean>()
    private val pruning = AtomicBoolean(false)
    private val lastPruneElapsedMs = AtomicLong(0L)
    private val bypassNextHtmlLoad = AtomicBoolean(false)

    private val assetHits = AtomicLong(0L)
    private val assetMisses = AtomicLong(0L)
    private val htmlHits = AtomicLong(0L)

    @Volatile
    private var lastRevalidateStatus: String = "尚未检查"

    @Volatile
    private var lastActiveHtmlKey: String = "v4_latest"

    @Volatile
    private var lastActiveRevalidateUrl: String = "${OfficialLinkParser.OFFICIAL_ORIGIN}/remote/v4"

    @Volatile
    private var pendingUpdateKey: String? = null

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(UrlSafetyGuard.safeDns)
        .cookieJar(OfficialHostCookieJar())
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
            val url = chain.request().url.toString()
            if (!UrlSafetyGuard.isSafeUrl(url, requireHttps = true, allowedHosts = ALLOWED_HOSTS)) {
                throw IOException("Blocked disallowed outbound URL")
            }
            chain.proceed(chain.request())
        }
        .build()

    init {
        // Compress legacy uncompressed .bin entries & sweep stale/expired cache in background
        scope.launch {
            migrateLegacyUncompressedAssets()
            runPruneMaintenance()
        }
    }

    fun requestBypassNextHtmlLoad() {
        bypassNextHtmlLoad.set(true)
    }

    fun shouldIntercept(request: WebResourceRequest): WebResourceResponse? {
        if (!"GET".equals(request.method, ignoreCase = true)) return null
        val uri = request.url ?: return null
        if (!UrlSafetyGuard.isSafeUrl(uri.toString(), requireHttps = true, allowedHosts = ALLOWED_HOSTS)) {
            return null
        }

        // Do not intercept byte-range requests
        if (request.requestHeaders?.keys?.any { it.equals("Range", ignoreCase = true) } == true) {
            return null
        }

        val path = uri.path.orEmpty()
        if (containsUnsafePathSegment(path)) return null

        if (IMMUTABLE_ASSET_REGEX.matches(path)) {
            return interceptImmutableAsset(uri)
        }

        if (request.isForMainFrame) {
            val match = REMOTE_ENTRY_REGEX.matchEntire(path)
            if (match != null) {
                if (isOAuthCallbackUri(uri)) return null
                val versionSegment = match.groupValues[1]
                val appVersion = sanitizeAppVersion(uri.getQueryParameter("app_version"))
                return interceptEntryHtml(versionSegment, appVersion, uri)
            }
        }
        return null
    }

    private fun interceptImmutableAsset(uri: Uri): WebResourceResponse? {
        val canonicalUrl = uri.toString()
        val key = sha256Hex(canonicalUrl)
        val gzFile = File(assetsDir, "$key.gz")
        val binFile = File(assetsDir, "$key.bin")
        val metaFile = File(assetsDir, "$key.meta")

        openCachedAssetIfPresent(gzFile, binFile, metaFile, "HIT")?.let {
            assetHits.incrementAndGet()
            return it
        }

        synchronized(stripeFor(key)) {
            openCachedAssetIfPresent(gzFile, binFile, metaFile, "HIT-COALESCED")?.let {
                assetHits.incrementAndGet()
                return it
            }

            return try {
                val fetched = fetchAndStoreAssetLocked(canonicalUrl, uri.path.orEmpty(), gzFile, binFile, metaFile)
                    ?: return null
                assetMisses.incrementAndGet()
                schedulePruneIfNeeded()
                val stream = openStoredStream(gzFile, binFile, fetched.gzipped) ?: return null
                buildAssetResponse(
                    stream = stream,
                    mimeType = fetched.mimeType,
                    encoding = fetched.encoding,
                    cacheStatus = if (fetched.gzipped) "MISS-STORED-GZ" else "MISS-STORED",
                )
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun interceptEntryHtml(
        versionSegment: String,
        appVersion: String?,
        requestUri: Uri,
    ): WebResourceResponse? {
        val htmlKey = buildHtmlKey(versionSegment, appVersion)
        val revalidateUrl = buildRevalidateUrl(versionSegment, appVersion)
        lastActiveHtmlKey = htmlKey
        lastActiveRevalidateUrl = revalidateUrl

        val bypassOnce = bypassNextHtmlLoad.getAndSet(false)
        val htmlFile = File(htmlDir, "$htmlKey.html")
        val metaFile = File(htmlDir, "$htmlKey.meta")

        synchronized(stripeFor("html:$htmlKey")) {
            val stagedHtmlFile = File(htmlDir, "$htmlKey.staged.html")
            if (stagedHtmlFile.isFile && stagedHtmlFile.length() > 0L) {
                promoteStagedHtmlLocked(htmlKey)
            }

            if (!bypassOnce && isSwrEnabled() && htmlFile.isFile && htmlFile.length() > 0L && metaFile.isFile) {
                val htmlBytes = runCatching { htmlFile.readBytes() }.getOrNull()
                if (htmlBytes != null && hasCoreEntryAssetsCached(String(htmlBytes, StandardCharsets.UTF_8))) {
                    htmlHits.incrementAndGet()
                    touchIfOld(htmlFile)
                    scope.launch { revalidateKey(htmlKey, revalidateUrl) }
                    return buildHtmlResponse(htmlBytes, "HTML-SWR-HIT")
                }
            }
        }

        // Cold load, SWR disabled, or explicit user forced refresh
        return try {
            val fetchUrl = requestUri.toString()
            if (!UrlSafetyGuard.isSafeUrl(fetchUrl, requireHttps = true, allowedHosts = ALLOWED_HOSTS)) {
                return null
            }
            val req = Request.Builder()
                .url(fetchUrl)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Cache-Control", "no-cache")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code != 200 || resp.priorResponse != null) return null
                val contentType = resp.header("Content-Type").orEmpty()
                if (!contentType.contains("text/html", ignoreCase = true)) return null
                val bodyBytes = readBoundedBytes(resp.body, MAX_HTML_BYTES) ?: return null
                if (bodyBytes.isEmpty()) return null

                val sha = sha256Hex(bodyBytes)
                val lastMod = resp.header("Last-Modified").orEmpty()
                synchronized(stripeFor("html:$htmlKey")) {
                    writeAtomic(metaFile, "$sha\n$lastMod\n${System.currentTimeMillis()}".toByteArray(StandardCharsets.UTF_8))
                    writeAtomic(htmlFile, bodyBytes)
                }
                lastRevalidateStatus = "实时载入 (${formatClockNow()})"
                if (pendingUpdateKey == htmlKey) pendingUpdateKey = null
                buildHtmlResponse(bodyBytes, "HTML-LIVE-STORED")
            }
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun revalidateNow(): RevalidateOutcome = withContext(Dispatchers.IO) {
        revalidateKey(lastActiveHtmlKey, lastActiveRevalidateUrl)
    }

    private suspend fun revalidateKey(htmlKey: String, revalidateUrl: String): RevalidateOutcome {
        if (!UrlSafetyGuard.isSafeUrl(revalidateUrl, requireHttps = true, allowedHosts = ALLOWED_HOSTS)) {
            return RevalidateOutcome.Failed("unsafe_url")
        }
        val flag = revalidatingKeys.computeIfAbsent(htmlKey) { AtomicBoolean(false) }
        if (!flag.compareAndSet(false, true)) {
            return RevalidateOutcome.UpToDate
        }
        return try {
            val htmlFile = File(htmlDir, "$htmlKey.html")
            val metaFile = File(htmlDir, "$htmlKey.meta")
            val existingMeta = synchronized(stripeFor("html:$htmlKey")) { readHtmlMeta(metaFile) }

            val req = Request.Builder()
                .url(revalidateUrl)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Cache-Control", "no-cache")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (resp.code != 200 || resp.priorResponse != null) {
                    val reason = "HTTP ${resp.code}"
                    lastRevalidateStatus = "检查失败 ($reason)"
                    return RevalidateOutcome.Failed(reason)
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (!contentType.contains("text/html", ignoreCase = true)) {
                    lastRevalidateStatus = "检查失败 (非 HTML)"
                    return RevalidateOutcome.Failed("non_html")
                }
                val newBytes = readBoundedBytes(resp.body, MAX_HTML_BYTES)
                if (newBytes == null || newBytes.isEmpty()) {
                    lastRevalidateStatus = "检查失败 (空或超大响应)"
                    return RevalidateOutcome.Failed("empty")
                }
                val newSha = sha256Hex(newBytes)
                val newLastMod = resp.header("Last-Modified").orEmpty()

                if (existingMeta != null && existingMeta.sha256 == newSha && htmlFile.isFile) {
                    lastRevalidateStatus = "已是最新 (${formatClockNow()})"
                    return RevalidateOutcome.UpToDate
                }

                val newHtmlText = String(newBytes, StandardCharsets.UTF_8)
                val assetPaths = extractReferencedAssetPaths(newHtmlText)
                val prefetched = prefetchMissingAssets(assetPaths)

                synchronized(stripeFor("html:$htmlKey")) {
                    val stagedMetaFile = File(htmlDir, "$htmlKey.staged.meta")
                    val stagedHtmlFile = File(htmlDir, "$htmlKey.staged.html")
                    // Write meta before html so promote never sees html without matching meta
                    writeAtomic(
                        stagedMetaFile,
                        "$newSha\n$newLastMod\n${System.currentTimeMillis()}".toByteArray(StandardCharsets.UTF_8),
                    )
                    writeAtomic(stagedHtmlFile, newBytes)

                    if (!htmlFile.isFile) {
                        promoteStagedHtmlLocked(htmlKey)
                        lastRevalidateStatus = "已缓存初始版本 (${formatClockNow()})"
                        return RevalidateOutcome.UpToDate
                    }
                }

                pendingUpdateKey = htmlKey
                lastRevalidateStatus = "发现新版本，已预热 $prefetched 个资源 (${formatClockNow()})"
                onUpdateStaged(htmlKey, prefetched)
                RevalidateOutcome.UpdateStaged(prefetched)
            }
        } catch (t: Throwable) {
            val reason = t.javaClass.simpleName
            lastRevalidateStatus = "检查失败 ($reason)"
            RevalidateOutcome.Failed(reason)
        } finally {
            flag.set(false)
        }
    }

    fun applyPendingUpdate(): Boolean {
        val key = pendingUpdateKey ?: lastActiveHtmlKey
        val promoted = synchronized(stripeFor("html:$key")) {
            promoteStagedHtmlLocked(key)
        }
        if (promoted) {
            schedulePruneIfNeeded(force = true)
        }
        return promoted
    }

    suspend fun clearAllAsync() = withContext(Dispatchers.IO) {
        clearAll()
    }

    fun clearAll() {
        assetsDir.listFiles()?.forEach { file ->
            val key = file.name.substringBefore('.')
            synchronized(stripeFor(key)) { file.delete() }
        }
        htmlDir.listFiles()?.forEach { file ->
            val key = file.name.substringBefore('.')
            synchronized(stripeFor("html:$key")) { file.delete() }
        }
        assetHits.set(0L)
        assetMisses.set(0L)
        htmlHits.set(0L)
        pendingUpdateKey = null
        lastRevalidateStatus = "缓存已清空 (${formatClockNow()})"
    }

    suspend fun getStatsAsync(): CacheStats = withContext(Dispatchers.IO) {
        getStats()
    }

    fun getStats(): CacheStats {
        val assetFiles = assetsDir.listFiles()?.filter { it.name.endsWith(".gz") || it.name.endsWith(".bin") }.orEmpty()
        val compressedCount = assetFiles.count { it.name.endsWith(".gz") }
        val htmlFiles = htmlDir.listFiles().orEmpty()
        val diskBytes = assetFiles.sumOf { it.length() } + htmlFiles.sumOf { it.length() }
        val totalAppCache = computeDirBytes(appContext.cacheDir).coerceAtLeast(diskBytes)
        val activeHtmlFile = File(htmlDir, "$lastActiveHtmlKey.html")
        val meta = readHtmlMeta(File(htmlDir, "$lastActiveHtmlKey.meta"))
        return CacheStats(
            assetHitCount = assetHits.get(),
            assetMissCount = assetMisses.get(),
            htmlCacheHits = htmlHits.get(),
            diskBytes = diskBytes,
            totalAppCacheBytes = totalAppCache,
            assetEntryCount = assetFiles.size,
            compressedEntryCount = compressedCount,
            hasCachedHtml = activeHtmlFile.isFile || htmlFiles.any { it.name.endsWith(".html") },
            lastHtmlModified = meta?.lastModified?.ifBlank { null },
            lastRevalidateStatus = lastRevalidateStatus,
            pendingUpdateAvailable = pendingUpdateKey != null,
        )
    }

    private fun promoteStagedHtmlLocked(htmlKey: String): Boolean {
        val stagedHtml = File(htmlDir, "$htmlKey.staged.html")
        val stagedMeta = File(htmlDir, "$htmlKey.staged.meta")
        if (!stagedHtml.isFile) return false
        val targetHtml = File(htmlDir, "$htmlKey.html")
        val targetMeta = File(htmlDir, "$htmlKey.meta")
        if (stagedMeta.isFile) {
            stagedMeta.renameTo(targetMeta)
        }
        val moved = stagedHtml.renameTo(targetHtml)
        if (moved && pendingUpdateKey == htmlKey) {
            pendingUpdateKey = null
            lastRevalidateStatus = "已应用新版本 (${formatClockNow()})"
        }
        return moved
    }

    private fun openCachedAssetIfPresent(
        gzFile: File,
        binFile: File,
        metaFile: File,
        cacheStatus: String,
    ): WebResourceResponse? {
        if (!metaFile.isFile) return null
        val meta = readAssetMeta(metaFile) ?: return null
        val useGzip = gzFile.isFile && gzFile.length() > 0L
        val targetFile = if (useGzip) gzFile else binFile
        if (!targetFile.isFile || targetFile.length() <= 0L) return null

        val stream = openStoredStream(gzFile, binFile, useGzip)
        if (stream == null) {
            // Corrupt gzip header or vanished file: clean up so caller re-fetches cleanly
            runCatching { targetFile.delete() }
            return null
        }
        touchIfOld(targetFile)
        return buildAssetResponse(stream, meta.mimeType, meta.encoding, cacheStatus)
    }

    private fun openStoredStream(gzFile: File, binFile: File, gzipped: Boolean): InputStream? {
        return try {
            if (gzipped) {
                GZIPInputStream(BufferedInputStream(FileInputStream(gzFile), STREAM_BUFFER_BYTES), STREAM_BUFFER_BYTES)
            } else {
                BufferedInputStream(FileInputStream(binFile), STREAM_BUFFER_BYTES)
            }
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun prefetchMissingAssets(paths: List<String>): Int = withContext(Dispatchers.IO) {
        if (paths.isEmpty()) return@withContext 0
        val semaphore = Semaphore(4)
        val jobs = paths.map { path ->
            async {
                semaphore.withPermit {
                    if (containsUnsafePathSegment(path)) return@withPermit 0
                    val fullUrl = "${OfficialLinkParser.OFFICIAL_ORIGIN}$path"
                    if (!UrlSafetyGuard.isSafeUrl(fullUrl, requireHttps = true, allowedHosts = ALLOWED_HOSTS)) {
                        return@withPermit 0
                    }
                    val key = sha256Hex(fullUrl)
                    val gzFile = File(assetsDir, "$key.gz")
                    val binFile = File(assetsDir, "$key.bin")
                    val metaFile = File(assetsDir, "$key.meta")
                    if (hasAssetFiles(gzFile, binFile, metaFile)) {
                        return@withPermit 0
                    }
                    synchronized(stripeFor(key)) {
                        if (hasAssetFiles(gzFile, binFile, metaFile)) return@synchronized 0
                        try {
                            if (fetchAndStoreAssetLocked(fullUrl, path, gzFile, binFile, metaFile) != null) 1 else 0
                        } catch (_: Throwable) {
                            0
                        }
                    }
                }
            }
        }
        val count = jobs.awaitAll().sum()
        schedulePruneIfNeeded()
        count
    }

    private fun fetchAndStoreAssetLocked(
        fullUrl: String,
        path: String,
        gzFile: File,
        binFile: File,
        metaFile: File,
    ): AssetMeta? {
        if (!UrlSafetyGuard.isSafeUrl(fullUrl, requireHttps = true, allowedHosts = ALLOWED_HOSTS)) {
            return null
        }
        val req = Request.Builder().url(fullUrl).build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200 || resp.priorResponse != null) return null
            val bytes = readBoundedBytes(resp.body, MAX_ASSET_BYTES) ?: return null
            if (bytes.isEmpty()) return null
            val contentType = resp.header("Content-Type")
            val (mimeType, encoding) = resolveMimeAndEncoding(contentType, path)
            val (storedBytes, gzipped) = compressForDiskIfWorthwhile(bytes, mimeType)
            val meta = AssetMeta(mimeType = mimeType, encoding = encoding, gzipped = gzipped)
            val codecTag = if (gzipped) "gzip" else "raw"
            writeAtomic(metaFile, "${meta.mimeType}\n${meta.encoding.orEmpty()}\n$codecTag".toByteArray(StandardCharsets.UTF_8))
            if (gzipped) {
                writeAtomic(gzFile, storedBytes)
                if (binFile.exists()) binFile.delete()
            } else {
                writeAtomic(binFile, storedBytes)
                if (gzFile.exists()) gzFile.delete()
            }
            return meta
        }
    }

    /**
     * One-time background migration compressing legacy uncompressed `.bin` modules into `.gz`
     * without re-downloading from the network (shrinks existing ~18 MB JS cache to ~4-5 MB).
     */
    private fun migrateLegacyUncompressedAssets() {
        val legacyBins = assetsDir.listFiles()?.filter { it.name.endsWith(".bin") && it.length() >= MIN_COMPRESS_BYTES }
            ?: return
        for (binFile in legacyBins) {
            val key = binFile.name.removeSuffix(".bin")
            val gzFile = File(assetsDir, "$key.gz")
            val metaFile = File(assetsDir, "$key.meta")
            synchronized(stripeFor(key)) {
                if (!binFile.isFile || !metaFile.isFile) return@synchronized
                if (gzFile.isFile && gzFile.length() > 0L) {
                    binFile.delete()
                    return@synchronized
                }
                val meta = readAssetMeta(metaFile) ?: return@synchronized
                if (!isCompressibleMime(meta.mimeType)) return@synchronized
                val rawBytes = runCatching { binFile.readBytes() }.getOrNull() ?: return@synchronized
                val (compressed, worthIt) = compressForDiskIfWorthwhile(rawBytes, meta.mimeType)
                if (!worthIt) return@synchronized
                runCatching {
                    val mtime = binFile.lastModified()
                    writeAtomic(metaFile, "${meta.mimeType}\n${meta.encoding.orEmpty()}\ngzip".toByteArray(StandardCharsets.UTF_8))
                    writeAtomic(gzFile, compressed)
                    if (mtime > 0L) gzFile.setLastModified(mtime)
                    binFile.delete()
                }
            }
        }
    }

    private fun hasCoreEntryAssetsCached(html: String): Boolean {
        val scriptMatch = ENTRY_SCRIPT_REGEX.find(html) ?: return false
        val scriptPath = scriptMatch.groupValues[1]
        if (!isAssetCached(scriptPath)) return false
        val cssMatch = ENTRY_CSS_REGEX.find(html)
        if (cssMatch != null && !isAssetCached(cssMatch.groupValues[1])) {
            return false
        }
        return true
    }

    private fun isAssetCached(path: String): Boolean {
        val fullUrl = "${OfficialLinkParser.OFFICIAL_ORIGIN}$path"
        val key = sha256Hex(fullUrl)
        return hasAssetFiles(
            File(assetsDir, "$key.gz"),
            File(assetsDir, "$key.bin"),
            File(assetsDir, "$key.meta"),
        )
    }

    private fun hasAssetFiles(gzFile: File, binFile: File, metaFile: File): Boolean {
        if (!metaFile.isFile) return false
        return (gzFile.isFile && gzFile.length() > 0L) || (binFile.isFile && binFile.length() > 0L)
    }

    private fun extractReferencedAssetPaths(html: String): List<String> {
        return ASSET_URL_IN_HTML_REGEX.findAll(html)
            .map { it.groupValues[1] }
            .filterNot { containsUnsafePathSegment(it) }
            .distinct()
            .toList()
    }

    private fun collectProtectedActiveAssetKeys(): Set<String> {
        val protected = HashSet<String>()
        val activeHtmlFile = File(htmlDir, "$lastActiveHtmlKey.html")
        if (activeHtmlFile.isFile) {
            val html = runCatching { activeHtmlFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            if (!html.isNullOrBlank()) {
                for (path in extractReferencedAssetPaths(html)) {
                    protected.add(sha256Hex("${OfficialLinkParser.OFFICIAL_ORIGIN}$path"))
                }
            }
        }
        return protected
    }

    private fun containsUnsafePathSegment(rawPath: String): Boolean {
        val pathOnly = rawPath.substringBefore('#').substringBefore('?')
        val lower = pathOnly.lowercase(Locale.ROOT)
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("\\")) {
            return true
        }
        return pathOnly.split('/').any { it == "." || it == ".." }
    }

    private fun isOAuthCallbackUri(uri: Uri): Boolean {
        val names = uri.queryParameterNames
        return names.contains("code") ||
            names.contains("authCode") ||
            names.contains("state") ||
            names.contains("error")
    }

    private fun sanitizeAppVersion(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 32) return null
        return if (APP_VERSION_REGEX.matches(trimmed)) trimmed else null
    }

    private fun buildHtmlKey(versionSegment: String, appVersion: String?): String {
        val suffix = appVersion ?: "latest"
        return "${versionSegment}_$suffix"
    }

    private fun buildRevalidateUrl(versionSegment: String, appVersion: String?): String {
        val base = "${OfficialLinkParser.OFFICIAL_ORIGIN}/remote/$versionSegment"
        return if (appVersion != null) "$base?app_version=$appVersion" else base
    }

    private fun buildAssetResponse(
        stream: InputStream,
        mimeType: String,
        encoding: String?,
        cacheStatus: String,
    ): WebResourceResponse {
        // Tell Chromium not to duplicate disk-served immutable assets inside WebView HTTP Cache
        val headers = mapOf(
            "Access-Control-Allow-Origin" to OfficialLinkParser.OFFICIAL_ORIGIN,
            "Vary" to "Origin",
            "Cache-Control" to "private, max-age=0, no-store",
            "X-ZCode-Shell-Cache" to cacheStatus,
        )
        return WebResourceResponse(mimeType, encoding, 200, "OK", headers, stream)
    }

    private fun buildHtmlResponse(bytes: ByteArray, cacheStatus: String): WebResourceResponse {
        val headers = mapOf(
            "Cache-Control" to "no-cache, no-store, must-revalidate",
            "X-ZCode-Shell-Cache" to cacheStatus,
        )
        return WebResourceResponse("text/html", "utf-8", 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun schedulePruneIfNeeded(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPruneElapsedMs.get() < PRUNE_MIN_INTERVAL_MS) return
        if (!pruning.compareAndSet(false, true)) return
        scope.launch {
            try {
                runPruneMaintenance()
            } finally {
                pruning.set(false)
            }
        }
    }

    private fun runPruneMaintenance() {
        lastPruneElapsedMs.set(SystemClock.elapsedRealtime())
        val nowWall = System.currentTimeMillis()

        // 1. Sweep orphaned .tmp files left by interrupted writes
        assetsDir.listFiles()?.filter { it.name.endsWith(".tmp") && nowWall - it.lastModified() > 60_000L }
            ?.forEach { it.delete() }
        htmlDir.listFiles()?.filter { it.name.endsWith(".tmp") && nowWall - it.lastModified() > 60_000L }
            ?.forEach { it.delete() }

        // 2. Sweep abandoned old-version entry HTML caches older than 14 days
        htmlDir.listFiles()?.forEach { file ->
            val key = file.name.substringBefore('.')
            if (key != lastActiveHtmlKey && nowWall - file.lastModified() > STALE_ENTRY_TTL_MS) {
                synchronized(stripeFor("html:$key")) { file.delete() }
            }
        }

        // 3. Sweep stale assets untouched for > 14 days (skipping active entry HTML's direct refs)
        val protectedKeys = collectProtectedActiveAssetKeys()
        val dataFiles = assetsDir.listFiles()?.filter { it.name.endsWith(".gz") || it.name.endsWith(".bin") }
            ?: return
        val remaining = ArrayList<File>(dataFiles.size)
        for (file in dataFiles) {
            val key = file.name.substringBefore('.')
            if (key !in protectedKeys && nowWall - file.lastModified() > STALE_ENTRY_TTL_MS) {
                synchronized(stripeFor(key)) {
                    file.delete()
                    File(assetsDir, "$key.meta").delete()
                }
            } else {
                remaining.add(file)
            }
        }

        // 4. Enforce tight 32 MiB LRU ceiling (prune down to 20 MiB target)
        var total = remaining.sumOf { it.length() }
        if (total <= MAX_ASSET_CACHE_BYTES) return
        val sortedOldest = remaining.sortedBy { it.lastModified() }
        for (file in sortedOldest) {
            if (total <= PRUNE_TARGET_BYTES) break
            val key = file.name.substringBefore('.')
            if (key in protectedKeys) continue
            synchronized(stripeFor(key)) {
                val size = file.length()
                val meta = File(assetsDir, "$key.meta")
                if (file.delete()) {
                    meta.delete()
                    total -= size
                }
            }
        }
    }

    private fun computeDirBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.add(child)
                } else {
                    sum += child.length()
                }
            }
        }
        return sum
    }

    private fun readBoundedBytes(body: ResponseBody?, maxBytes: Long): ByteArray? {
        if (body == null) return null
        val declared = body.contentLength()
        if (declared > maxBytes) return null
        body.byteStream().use { input ->
            val out = ByteArrayOutputStream(declared.coerceIn(1024L, 65_536L).toInt())
            val buf = ByteArray(16_384)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun resolveMimeAndEncoding(contentTypeHeader: String?, path: String): Pair<String, String?> {
        val cleaned = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val mime = when {
            cleaned.isNotEmpty() && cleaned != "application/octet-stream" && cleaned != "text/plain" -> cleaned
            path.endsWith(".js", true) || path.endsWith(".mjs", true) -> "application/javascript"
            path.endsWith(".css", true) -> "text/css"
            path.endsWith(".svg", true) -> "image/svg+xml"
            path.endsWith(".json", true) -> "application/json"
            path.endsWith(".wasm", true) -> "application/wasm"
            path.endsWith(".woff2", true) -> "font/woff2"
            path.endsWith(".woff", true) -> "font/woff"
            path.endsWith(".ttf", true) -> "font/ttf"
            path.endsWith(".png", true) -> "image/png"
            path.endsWith(".webp", true) -> "image/webp"
            path.endsWith(".jpg", true) || path.endsWith(".jpeg", true) -> "image/jpeg"
            else -> cleaned.ifEmpty { "application/octet-stream" }
        }
        val isText = mime.startsWith("text/") ||
            mime.contains("javascript") ||
            mime.contains("json") ||
            mime.contains("svg") ||
            mime.contains("xml")
        return mime to if (isText) "utf-8" else null
    }

    private fun readAssetMeta(file: File): AssetMeta? {
        return try {
            val lines = file.readLines(StandardCharsets.UTF_8)
            if (lines.isEmpty() || lines[0].isBlank()) return null
            val encoding = lines.getOrNull(1)?.ifBlank { null }
            val gzipped = lines.getOrNull(2)?.trim().equals("gzip", ignoreCase = true)
            AssetMeta(mimeType = lines[0].trim(), encoding = encoding, gzipped = gzipped)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readHtmlMeta(file: File): HtmlMeta? {
        if (!file.isFile) return null
        return try {
            val lines = file.readLines(StandardCharsets.UTF_8)
            if (lines.isEmpty()) return null
            HtmlMeta(
                sha256 = lines[0].trim(),
                lastModified = lines.getOrNull(1).orEmpty().trim(),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        try {
            tmp.writeBytes(bytes)
            // POSIX atomic overwrite (never pre-delete target!)
            if (!tmp.renameTo(target)) {
                throw IOException("Atomic rename failed for ${target.name}")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun stripeFor(key: String): Any = lockStripes[(key.hashCode() and 0x7FFFFFFF) % lockStripes.size]

    private fun touchIfOld(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > TOUCH_THROTTLE_MS) {
            file.setLastModified(now)
        }
    }

    private fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(HEX_CHARS[(b.toInt() ushr 4) and 0xF])
                append(HEX_CHARS[b.toInt() and 0xF])
            }
        }
    }

    private fun formatClockNow(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    private data class AssetMeta(val mimeType: String, val encoding: String?, val gzipped: Boolean)
    private data class HtmlMeta(val sha256: String, val lastModified: String)

    private class OfficialHostCookieJar : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (!OfficialLinkParser.OFFICIAL_HOST.equals(url.host, ignoreCase = true)) return
            runCatching {
                val manager = CookieManager.getInstance()
                val urlStr = url.toString()
                for (cookie in cookies) {
                    manager.setCookie(urlStr, cookie.toString())
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (!OfficialLinkParser.OFFICIAL_HOST.equals(url.host, ignoreCase = true)) return emptyList()
            val raw = runCatching { CookieManager.getInstance().getCookie(url.toString()) }.getOrNull()
                ?: return emptyList()
            return raw.split(';').mapNotNull { pair ->
                val trimmed = pair.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                Cookie.parse(url, trimmed)
            }
        }
    }

    companion object {
        private val ALLOWED_HOSTS = setOf(OfficialLinkParser.OFFICIAL_HOST)
        private val IMMUTABLE_ASSET_REGEX = Regex("^/remote/v\\d+/(?:[^/]+/)?assets/.+$")
        private val REMOTE_ENTRY_REGEX = Regex("^/remote/(v\\d+)/?$")
        private val APP_VERSION_REGEX = Regex("^[0-9A-Za-z._-]+$")
        private val ENTRY_SCRIPT_REGEX = Regex("""<script[^>]+src=["'](/remote/v\d+/(?:[^"']+/)?assets/[^"']+\.js)["']""")
        private val ENTRY_CSS_REGEX = Regex("""<link[^>]+href=["'](/remote/v\d+/(?:[^"']+/)?assets/[^"']+\.css)["']""")
        private val ASSET_URL_IN_HTML_REGEX = Regex("""(?:src|href)=["'](/remote/v\d+/(?:[^"']+/)?assets/[^"']+)["']""")
        private const val MAX_HTML_BYTES = 2L * 1024L * 1024L
        private const val MAX_ASSET_BYTES = 24L * 1024L * 1024L
        private const val MAX_ASSET_CACHE_BYTES = 32L * 1024L * 1024L
        private const val PRUNE_TARGET_BYTES = 20L * 1024L * 1024L
        private const val STALE_ENTRY_TTL_MS = 14L * 24L * 60L * 60L * 1000L
        private const val PRUNE_MIN_INTERVAL_MS = 30L * 1000L
        private const val TOUCH_THROTTLE_MS = 6L * 60L * 60L * 1000L
        private const val MIN_COMPRESS_BYTES = 1024L
        private const val STREAM_BUFFER_BYTES = 16_384
        private const val HEX_CHARS = "0123456789abcdef"

        fun isCompressibleMime(mimeType: String): Boolean {
            val lower = mimeType.lowercase(Locale.ROOT)
            return lower.startsWith("text/") ||
                lower.contains("javascript") ||
                lower.contains("json") ||
                lower.contains("svg") ||
                lower.contains("xml") ||
                lower.contains("wasm") ||
                lower == "font/ttf"
        }

        /**
         * Compresses compressible assets using GZIP only when savings exceed 10%.
         * Returns `(bytesToStore, isGzipped)`.
         */
        fun compressForDiskIfWorthwhile(raw: ByteArray, mimeType: String): Pair<ByteArray, Boolean> {
            if (raw.size < MIN_COMPRESS_BYTES || !isCompressibleMime(mimeType)) {
                return raw to false
            }
            return try {
                val out = ByteArrayOutputStream((raw.size / 3).coerceAtLeast(256))
                GZIPOutputStream(out).use { gz -> gz.write(raw) }
                val compressed = out.toByteArray()
                if (compressed.size < (raw.size * 9L) / 10L) {
                    compressed to true
                } else {
                    raw to false
                }
            } catch (_: Throwable) {
                raw to false
            }
        }
    }
}
