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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardened local disk cache engine for ZCode Remote SPA:
 * - Strict no-redirect OkHttp client locked to https://zcode.z.ai with UrlSafetyGuard.safeDns.
 * - Bounded striped locks (64 stripes), POSIX atomic rename, IOException fail-safe fallback,
 *   and strict response size caps (2 MiB HTML / 24 MiB asset).
 * - Entry HTML keyed by (versionSegment, app_version) with SWR revalidation & one-shot manual bypass.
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
        val binFile = File(assetsDir, "$key.bin")
        val metaFile = File(assetsDir, "$key.meta")

        openCachedAssetIfPresent(binFile, metaFile, "HIT")?.let {
            assetHits.incrementAndGet()
            touchIfOld(binFile)
            return it
        }

        synchronized(stripeFor(key)) {
            openCachedAssetIfPresent(binFile, metaFile, "HIT-COALESCED")?.let {
                assetHits.incrementAndGet()
                return it
            }

            return try {
                val fetched = fetchAndStoreAssetLocked(canonicalUrl, uri.path.orEmpty(), binFile, metaFile)
                    ?: return null
                assetMisses.incrementAndGet()
                schedulePruneIfNeeded()
                buildAssetResponse(
                    stream = FileInputStream(binFile),
                    mimeType = fetched.mimeType,
                    encoding = fetched.encoding,
                    cacheStatus = "MISS-STORED",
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
        return synchronized(stripeFor("html:$key")) {
            promoteStagedHtmlLocked(key)
        }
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
        val assetFiles = assetsDir.listFiles()?.filter { it.name.endsWith(".bin") }.orEmpty()
        val htmlFiles = htmlDir.listFiles().orEmpty()
        val diskBytes = assetFiles.sumOf { it.length() } + htmlFiles.sumOf { it.length() }
        val activeHtmlFile = File(htmlDir, "$lastActiveHtmlKey.html")
        val meta = readHtmlMeta(File(htmlDir, "$lastActiveHtmlKey.meta"))
        return CacheStats(
            assetHitCount = assetHits.get(),
            assetMissCount = assetMisses.get(),
            htmlCacheHits = htmlHits.get(),
            diskBytes = diskBytes,
            assetEntryCount = assetFiles.size,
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
        binFile: File,
        metaFile: File,
        cacheStatus: String,
    ): WebResourceResponse? {
        if (!binFile.isFile || binFile.length() <= 0L || !metaFile.isFile) return null
        val meta = readAssetMeta(metaFile) ?: return null
        val stream = try {
            FileInputStream(binFile)
        } catch (_: IOException) {
            return null
        }
        return buildAssetResponse(stream, meta.mimeType, meta.encoding, cacheStatus)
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
                    val binFile = File(assetsDir, "$key.bin")
                    val metaFile = File(assetsDir, "$key.meta")
                    if (binFile.isFile && binFile.length() > 0L && metaFile.isFile) {
                        return@withPermit 0
                    }
                    synchronized(stripeFor(key)) {
                        if (binFile.isFile && binFile.length() > 0L && metaFile.isFile) return@synchronized 0
                        try {
                            if (fetchAndStoreAssetLocked(fullUrl, path, binFile, metaFile) != null) 1 else 0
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
            val meta = AssetMeta(mimeType = mimeType, encoding = encoding)
            // Write meta before bin atomically
            writeAtomic(metaFile, "${meta.mimeType}\n${meta.encoding.orEmpty()}".toByteArray(StandardCharsets.UTF_8))
            writeAtomic(binFile, bytes)
            return meta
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
        val bin = File(assetsDir, "$key.bin")
        val meta = File(assetsDir, "$key.meta")
        return bin.isFile && bin.length() > 0L && meta.isFile
    }

    private fun extractReferencedAssetPaths(html: String): List<String> {
        return ASSET_URL_IN_HTML_REGEX.findAll(html)
            .map { it.groupValues[1] }
            .filterNot { containsUnsafePathSegment(it) }
            .distinct()
            .toList()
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
        stream: FileInputStream,
        mimeType: String,
        encoding: String?,
        cacheStatus: String,
    ): WebResourceResponse {
        val headers = mapOf(
            "Access-Control-Allow-Origin" to OfficialLinkParser.OFFICIAL_ORIGIN,
            "Vary" to "Origin",
            "Cache-Control" to "public, max-age=31536000, immutable",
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

    private fun schedulePruneIfNeeded() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPruneElapsedMs.get() < PRUNE_MIN_INTERVAL_MS) return
        if (!pruning.compareAndSet(false, true)) return
        scope.launch {
            try {
                lastPruneElapsedMs.set(SystemClock.elapsedRealtime())
                // Sweep any orphaned .tmp files left by interrupted writes
                assetsDir.listFiles()?.filter { it.name.endsWith(".tmp") && System.currentTimeMillis() - it.lastModified() > 60_000L }
                    ?.forEach { it.delete() }
                htmlDir.listFiles()?.filter { it.name.endsWith(".tmp") && System.currentTimeMillis() - it.lastModified() > 60_000L }
                    ?.forEach { it.delete() }

                val bins = assetsDir.listFiles()?.filter { it.name.endsWith(".bin") } ?: return@launch
                var total = bins.sumOf { it.length() }
                if (total <= MAX_ASSET_CACHE_BYTES) return@launch
                val sortedOldest = bins.sortedBy { it.lastModified() }
                for (file in sortedOldest) {
                    if (total <= PRUNE_TARGET_BYTES) break
                    val key = file.name.removeSuffix(".bin")
                    synchronized(stripeFor(key)) {
                        val size = file.length()
                        val meta = File(assetsDir, "$key.meta")
                        if (file.delete()) {
                            meta.delete()
                            total -= size
                        }
                    }
                }
            } finally {
                pruning.set(false)
            }
        }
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
            AssetMeta(mimeType = lines[0].trim(), encoding = encoding)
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

    private data class AssetMeta(val mimeType: String, val encoding: String?)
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
        private const val MAX_ASSET_CACHE_BYTES = 128L * 1024L * 1024L
        private const val PRUNE_TARGET_BYTES = 96L * 1024L * 1024L
        private const val PRUNE_MIN_INTERVAL_MS = 30L * 1000L
        private const val TOUCH_THROTTLE_MS = 6L * 60L * 60L * 1000L
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
