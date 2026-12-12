package me.iacn.biliroaming.utils

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.R
import me.iacn.biliroaming.UGCPlayViewReply
import me.iacn.biliroaming.XposedInit
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class UposProbeResult(
    val code: Int,
    val speedKBps: Long,
    val redirectHost: String? = null
)

object UposReplaceHelper {
    private val aliHost = string(R.string.ali_host)
    private val estgossHost = string(R.string.estgoss_host)
    private val coso1Host = string(R.string.coso1_host)
    private val hwbHost = string(R.string.hwb_host)
    private val tfHwHost = string(R.string.tf_hw_host)
    private val tfTxHost = string(R.string.tf_tx_host)
    private val aliovHost = string(R.string.aliov_host)
    private val hkBcacheHost = string(R.string.hk_bcache_host)

    const val PREF_CUSTOM_UPOS_HOST = "custom_upos_host"
    const val PREF_AUTO_SELECT_UPOS = "auto_select_upos"

    val isLocatedCn by lazy {
        (runCatchingOrNull { XposedInit.country.get(5L, TimeUnit.SECONDS) } ?: "cn") == "cn"
    }

    val forceUpos = sPrefs.getBoolean("force_upos", false)
    val enablePcdnBlock = sPrefs.getBoolean("block_pcdn", false)
    val enableLivePcdnBlock = sPrefs.getBoolean("block_pcdn_live", false)
    val enableAutoSelectUpos = sPrefs.getBoolean(PREF_AUTO_SELECT_UPOS, false)

    @Volatile
    var lastAutoSelectSummary: String? = null
        private set

    private val initStarted = AtomicBoolean(false)
    private lateinit var videoUposList: CompletableFuture<List<String>>
    private val customVideoUposList = parseCustomUposHosts(sPrefs.getString(PREF_CUSTOM_UPOS_HOST, null))
    private val mainVideoUpos =
        customVideoUposList.firstOrNull()
            ?: sPrefs.getString("upos_host", null)
            ?: if (isLocatedCn) hwbHost else aliovHost
    private val extraVideoUposList = when {
        mainVideoUpos.contains("ali") || mainVideoUpos.contains("estgoss") ->
            listOf(hwbHost, coso1Host)
        mainVideoUpos.contains("cos") ->
            listOf(hwbHost, estgossHost)
        mainVideoUpos.contains("hw") || mainVideoUpos.contains("08") || mainVideoUpos.contains("-tf-") ->
            listOf(coso1Host, estgossHost)
        else ->
            if (isLocatedCn) listOf(hwbHost, coso1Host) else listOf(aliHost, hkBcacheHost)
    }
    private val videoUposBase by lazy {
        runCatchingOrNull { videoUposList.get(500L, TimeUnit.MILLISECONDS) }?.firstOrNull()
            ?: mainVideoUpos
    }
    val videoUposBackups by lazy {
        runCatchingOrNull { videoUposList.get(500L, TimeUnit.MILLISECONDS) }
            ?.takeIf { it.size >= 3 }?.subList(1, 3)
            ?: (customVideoUposList.drop(1) + extraVideoUposList).distinct().take(2)
    }

    fun currentActiveHosts(): List<String> {
        val list = if (::videoUposList.isInitialized && videoUposList.isDone) {
            runCatchingOrNull { videoUposList.getNow(null) }
        } else null
        return (list ?: (customVideoUposList + listOf(mainVideoUpos) + extraVideoUposList))
            .filter { it != "\$1" }
            .distinct()
            .take(3)
    }

    fun videoUposBackupsFor(excludeHost: String?): List<String> {
        val candidates = runCatchingOrNull { videoUposList.get(500L, TimeUnit.MILLISECONDS) }
            ?: (customVideoUposList + listOf(mainVideoUpos) + extraVideoUposList)
        val filtered = candidates.filter { it != excludeHost && it != "\$1" }.distinct()
        return if (filtered.size >= 2) filtered.take(2) else videoUposBackups
    }

    const val liveUpos = "c1--cn-gotcha01.bilivideo.com"

    val enableUposReplace = (mainVideoUpos != "\$1")

    private val overseaVideoUposRegex by lazy {
        Regex("""(akamai|(ali|hw|cos)\w*ov|hk-eq-bcache|bstar1)""")
    }
    private val urlBwRegex by lazy { Regex("""(bw=[^&]*)""") }
    private val ipPCdnRegex by lazy { Regex("""^https?://\d{1,3}\.\d{1,3}""") }
    val gotchaRegex by lazy { Regex("""https?://\w*--\w*-gotcha\d*\.bilivideo""") }

    fun sanitizeUposHost(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val cleaned = trimmed
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore("/")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() && !it.contains(" ") }
    }

    fun parseCustomUposHosts(raw: String?): List<String> =
        raw.orEmpty()
            .split(',', '，', '\n', '\r', ';', ' ')
            .mapNotNull { sanitizeUposHost(it) }
            .distinct()
            .take(3)

    fun shortHostName(host: String): String =
        host.removePrefix("upos-sz-mirror")
            .removePrefix("upos-sz-")
            .removePrefix("upos-tf-all-")
            .removeSuffix(".bilivideo.com")
            .let { if (host.startsWith("upos-tf-all-")) "tf_$it" else it }

    fun startAutoSelectIfEnabled() {
        if (!(enableAutoSelectUpos && enableUposReplace)) return
        if (!initStarted.compareAndSet(false, true)) return
        Log.d("startAutoSelectIfEnabled: main=$mainVideoUpos")
        val baseList = buildBaseList()
        val future = CompletableFuture<List<String>>()
        videoUposList = future
        Thread({
            try {
                val candidates = (customVideoUposList + listOf(
                    mainVideoUpos, tfHwHost, tfTxHost, hwbHost, coso1Host, estgossHost, aliHost
                )).filter { it != "\$1" && !it.isPCdnUpos() }.distinct().take(7)
                val selected = resolveAutoSelectedUpos(candidates)
                val merged = if (selected.isNotEmpty()) (selected + baseList).distinct() else baseList
                Log.d("initVideoUposList (auto): $merged")
                future.complete(merged)
            } catch (t: Throwable) {
                Log.e(t)
                future.complete(baseList)
            }
        }, "BiliRoaming-UposInit").apply { isDaemon = true }.start()
    }

    private fun buildBaseList(): MutableList<String> = mutableListOf<String>().apply {
        addAll(customVideoUposList)
        if (enableUposReplace && mainVideoUpos !in this) add(mainVideoUpos)
        addAll(extraVideoUposList.filter { it !in this })
    }

    fun initVideoUposList(mClassLoader: ClassLoader) {
        if (!initStarted.compareAndSet(false, true)) return
        val baseList = buildBaseList()
        if (customVideoUposList.size >= 3) {
            Log.d("initVideoUposList (custom3): $baseList")
            videoUposList = CompletableFuture.completedFuture(baseList)
            return
        }
        Log.d("initVideoUposList (late) start: main=$mainVideoUpos")
        val future = CompletableFuture<List<String>>()
        videoUposList = future
        Thread({
            try {
                val bCacheRegex = Regex("""cn-.*\.bilivideo""")
                // Only called from lateInitHook (after Application.onCreate & ConfigManager init)
                val playViewReply = runCatching {
                    CompletableFuture.supplyAsync {
                        instance.playViewReqClass?.new()?.apply {
                            callMethod("setAid", 355749246L)
                            callMethod("setCid", 1115447032L)
                            callMethod("setQn", 127L)
                            callMethod("setFnval", 4048)
                            callMethod("setFourk", true)
                            callMethod("setForceHost", 2)
                        }?.let { playViewReqUgc ->
                            instance.playURLMossClass?.new()?.callMethod("playView", playViewReqUgc)
                                ?.callMethodAs<ByteArray>("toByteArray")?.let {
                                    UGCPlayViewReply.parseFrom(it)
                                }
                        }
                    }.get(3000L, TimeUnit.MILLISECONDS)
                }.onFailure { Log.d("initVideoUposList playView skipped: $it") }.getOrNull()

                val officialList = playViewReply?.videoInfo?.let { info ->
                    mutableListOf<String>().apply {
                        info.streamListList?.forEach { stream ->
                            if (stream.dashVideo.baseUrl.isNotEmpty()) add(stream.dashVideo.baseUrl)
                            addAll(stream.dashVideo.backupUrlList)
                        }
                        info.dashAudioList?.forEach { dashItem ->
                            if (dashItem.baseUrl.isNotEmpty()) add(dashItem.baseUrl)
                            addAll(dashItem.backupUrlList)
                        }
                    }
                }?.mapNotNull { Uri.parse(it).encodedAuthority }?.distinct()
                    ?.filter { !it.isPCdnUpos() }.orEmpty()

                val finalList = mutableListOf<String>().apply {
                    addAll(customVideoUposList)
                    if (enableUposReplace && mainVideoUpos !in this) add(mainVideoUpos)
                    val nonBCache = officialList.filter { !it.contains(bCacheRegex) }
                    addAll((nonBCache.ifEmpty { officialList }).filter { it !in this })
                    addAll(extraVideoUposList.filter { it !in this })
                }
                Log.d("initVideoUposList: $finalList")
                future.complete(finalList)
            } catch (t: Throwable) {
                Log.e(t)
                future.complete(baseList)
            }
        }, "BiliRoaming-UposInit").apply { isDaemon = true }.start()
    }

    fun awaitInitComplete(timeoutMs: Long = 5000L) {
        if (::videoUposList.isInitialized && !videoUposList.isDone) {
            runCatchingOrNull { videoUposList.get(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    fun showUposToast(msg: String, delayMs: Long = 0L) {
        Log.w(msg)
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            runCatchingOrNull {
                val toast = Toast.makeText(currentContext, "哔哩漫游：$msg", Toast.LENGTH_LONG)
                toast.show()
                handler.postDelayed({ runCatchingOrNull { toast.cancel() } }, 2500L)
            }
        }, delayMs)
    }

    private fun resolveAutoSelectedUpos(candidates: List<String>): List<String> {
        val testUrl = fetchPublicTestStreamUrl()
        Log.d("autoSelectUpos testUrl ready=${testUrl != null}")
        if (testUrl == null) {
            lastAutoSelectSummary = "本次冷启动测速失败（无法获取测试流），已使用默认配置"
            showUposToast("自动择优 UPOS：获取测试流失败，已回退默认节点", delayMs = 1200L)
            return emptyList()
        }
        val pool = Executors.newFixedThreadPool(candidates.size.coerceAtLeast(1))
        val deadline = System.currentTimeMillis() + 3500L
        val results = try {
            val futures = candidates.map { host ->
                host to pool.submit(Callable {
                    probeUposNode(host, testUrl, maxBytes = 128 * 1024, timeoutMs = 2500)
                })
            }
            futures.map { (host, f) ->
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                val res = runCatchingOrNull { f.get(remaining, TimeUnit.MILLISECONDS) }
                    ?: UposProbeResult(-1, 0L, null)
                host to res
            }
        } finally {
            pool.shutdownNow()
        }
        val ranked = results
            .filter { (_, r) -> r.code in 200..299 && r.redirectHost == null && r.speedKBps > 0 }
            .sortedByDescending { (_, r) -> r.speedKBps }
        val hijackedCount = results.count { (_, r) -> r.code in 300..399 }
        Log.d("autoSelectUpos probe: ${results.joinToString { (h, r) -> "$h=${r.code}/${r.speedKBps}KB/s${r.redirectHost?.let { "->302:$it" }.orEmpty()}" }}")
        val top3 = ranked.take(3)
        if (top3.isNotEmpty()) {
            val detail = top3.joinToString(" / ") { (h, r) -> "${shortHostName(h)}(${r.speedKBps}KB/s)" }
            val extra = if (hijackedCount > 0) "，已过滤${hijackedCount}个302节点" else ""
            lastAutoSelectSummary = "本次冷启动择优：$detail$extra"
            showUposToast("自动择优 UPOS：$detail", delayMs = 1200L)
        } else {
            lastAutoSelectSummary = "本次冷启动测速无可用直连节点，已回退默认配置"
            showUposToast("自动择优 UPOS：无可用直连节点，已回退默认配置", delayMs = 1200L)
        }
        return top3.map { it.first }
    }

    fun fetchPublicTestStreamUrl(): String? = runCatching {
        val conn = (URL("https://api.bilibili.com/x/player/playurl?avid=170001&cid=279786&qn=80&fnval=16")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Referer", "https://www.bilibili.com")
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val dash = JSONObject(body).optJSONObject("data")?.optJSONObject("dash")
                ?: return@runCatching null
            val streams = dash.optJSONArray("video") ?: dash.optJSONArray("audio")
                ?: return@runCatching null
            for (i in 0 until streams.length()) {
                val item = streams.optJSONObject(i) ?: continue
                val url = item.optString("baseUrl").ifEmpty { item.optString("base_url") }
                if (url.startsWith("http")) return@runCatching url
            }
            null
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.d("fetchPublicTestStreamUrl failed: $it") }.getOrNull()

    fun probeUposNode(
        upos: String,
        rawUrl: String,
        maxBytes: Int = 1024 * 1024,
        timeoutMs: Int = 4500
    ): UposProbeResult {
        var conn: HttpURLConnection? = null
        return try {
            val targetUrl = if (upos == "\$1") {
                rawUrl.replaceUpos(needReplace = false)
            } else {
                rawUrl.replaceUpos(upos = upos, needReplace = true)
            }
            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Range", "bytes=0-${maxBytes - 1}")
                setRequestProperty("Referer", "https://www.bilibili.com")
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                val redirectHost = loc?.let { runCatchingOrNull { Uri.parse(it).host } } ?: "unknown"
                return UposProbeResult(code, 0L, redirectHost)
            }
            if (code !in 200..299) {
                return UposProbeResult(code, 0L, null)
            }
            val buffer = ByteArray(8192)
            var totalBytes = 0L
            val start = System.currentTimeMillis()
            conn.inputStream.use { stream ->
                while (totalBytes < maxBytes) {
                    if (System.currentTimeMillis() - start > timeoutMs) break
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    totalBytes += read
                }
            }
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val speedKBps = (totalBytes * 1000L / elapsed) / 1024L
            UposProbeResult(code, speedKBps, null)
        } catch (e: Throwable) {
            UposProbeResult(-1, 0L, null)
        } finally {
            conn?.disconnect()
        }
    }

    fun String.isPCdnUpos() =
        contains("szbdyd.com") || contains(".mcdn.bilivideo") || contains(ipPCdnRegex)

    fun String.isOverseaUpos() = isLocatedCn == contains(overseaVideoUposRegex)

    fun String.isNeedReplaceVideoUpos() =
        if (contains(".mcdn.bilivideo") || contains(ipPCdnRegex)) {
            // IP:Port type PCDN currently only exists in Live and Thai Video.
            // Cannot simply replace IP:Port or 'mcdn.bilivideo' like PCDN's host
            false
        } else {
            // only 'szbdyd.com' like PCDN can be replace
            ((forceUpos || enableAutoSelectUpos) && startsWith("http")) ||
                (enablePcdnBlock && contains("szbdyd.com")) ||
                isOverseaUpos()
        }

    fun String.replaceUpos(
        upos: String = videoUposBase, needReplace: Boolean = true
    ): String {
        fun String.replaceUposBw(): String = replace(urlBwRegex, "bw=1280000")

        return if (needReplace) {
            val uri = Uri.parse(this)
            val newUpos = uri.getQueryParameter("xy_usource") ?: upos
            uri.replaceUpos(newUpos).toString().replaceUposBw()
        } else replaceUposBw()
    }

    fun Uri.replaceUpos(upos: String): Uri = buildUpon().authority(upos).build()

    fun hookTf(mClassLoader: ClassLoader) {
        if (!(enablePcdnBlock || forceUpos || enableAutoSelectUpos)) return
        // fake grpc TF header then only reply with mirror type playurl
        val hookedRuntimeHelper = "com.bilibili.lib.moss.utils.RuntimeHelper".from(mClassLoader)
            ?.hookAfterMethod("tf") { param ->
                val result = param.result
                if (result.callMethodOrNullAs<Int>("getNumber") != 0) return@hookAfterMethod
                result.javaClass.callStaticMethodOrNull("forNumber", 1)?.let {
                    param.result = it
                }
            } != null
        if (hookedRuntimeHelper) return

        // Older versions (e.g. v6.56.0) build Network header via Network.Builder.setTf()
        val tfTypeClass = "com.bapis.bilibili.metadata.network.TFType".from(mClassLoader) ?: return
        val uCard = tfTypeClass.callStaticMethodOrNull("forNumber", 1) ?: return
        "com.bapis.bilibili.metadata.network.Network\$Builder".from(mClassLoader)?.run {
            hookBeforeMethod("setTf", tfTypeClass) { param ->
                val tf = param.args[0]
                if (tf == null || tf.callMethodOrNullAs<Int>("getNumber") == 0) {
                    param.args[0] = uCard
                }
            }
            hookBeforeMethod("setTfValue", Int::class.javaPrimitiveType) { param ->
                if (param.args[0] == 0) {
                    param.args[0] = 1
                }
            }
            Log.d("hookTf: hooked Network.Builder.setTf")
        }
    }

    private fun string(resId: Int) = XposedInit.moduleRes.getString(resId)
}
