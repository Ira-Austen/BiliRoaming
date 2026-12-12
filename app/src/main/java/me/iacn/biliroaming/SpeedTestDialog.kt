@file:Suppress("DEPRECATION")

package me.iacn.biliroaming

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import kotlinx.coroutines.*
import me.iacn.biliroaming.network.BiliRoamingApi
import me.iacn.biliroaming.network.BiliRoamingApi.getPlayUrl
import me.iacn.biliroaming.network.BiliRoamingApi.mainlandTestParams
import me.iacn.biliroaming.network.BiliRoamingApi.overseaTestParams
import me.iacn.biliroaming.utils.*
import me.iacn.biliroaming.utils.UposReplaceHelper.PREF_CUSTOM_UPOS_HOST
import me.iacn.biliroaming.utils.UposReplaceHelper.fetchPublicTestStreamUrl
import me.iacn.biliroaming.utils.UposReplaceHelper.parseCustomUposHosts
import me.iacn.biliroaming.utils.UposReplaceHelper.probeUposNode
import me.iacn.biliroaming.utils.UposReplaceHelper.shortHostName
import me.iacn.biliroaming.utils.UposReplaceHelper.showUposToast
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class SpeedTestResult(
    val name: String,
    val value: String,
    var speed: String,
    val isCustom: Boolean = false
)

class SpeedTestAdapter(context: Context) : ArrayAdapter<SpeedTestResult>(context, 0) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        return (convertView ?: context.inflateLayout(R.layout.cdn_speedtest_item)).apply {
            getItem(position)?.let { item ->
                findViewById<TextView>(R.id.upos_name).text = item.name
                findViewById<TextView>(R.id.upos_speed).text =
                    if (item.speed.toLongOrNull() != null)
                        XposedInit.moduleRes.getString(R.string.speed_formatter, item.speed)
                    else
                        item.speed
            }
        }
    }

    private fun rank(speed: String): Int = when {
        (speed.toLongOrNull() ?: 0L) > 0L -> 0
        speed == "..." -> 1
        speed.startsWith("302") -> 2
        else -> 3
    }

    fun sort() = sort { a, b ->
        val ra = rank(a.speed)
        val rb = rank(b.speed)
        if (ra != rb) {
            ra - rb
        } else if (ra == 0) {
            val aSpeed = a.speed.toLongOrNull() ?: 0L
            val bSpeed = b.speed.toLongOrNull() ?: 0L
            bSpeed.compareTo(aSpeed)
        } else {
            0
        }
    }
}

class SpeedTestDialog(
    activity: Activity,
    private val prefs: SharedPreferences,
    private val onSelected: (() -> Unit)? = null
) : AlertDialog.Builder(activity) {
    private val scope = MainScope()
    private val speedTestDispatcher = Executors.newFixedThreadPool(3).asCoroutineDispatcher()

    private val view = ListView(activity)
    private val adapter = SpeedTestAdapter(activity)

    init {
        view.adapter = adapter

        view.addHeaderView(context.inflateLayout(R.layout.cdn_speedtest_item).apply {
            findViewById<TextView>(R.id.upos_name).text = XposedInit.moduleRes.getString(R.string.upos)
            findViewById<TextView>(R.id.upos_speed).text = XposedInit.moduleRes.getString(R.string.speed)
        }, null, false)

        view.setPadding(16.dp, 10.dp, 16.dp, 10.dp)

        setView(view)

        setPositiveButton("关闭", null)

        setNeutralButton("设为前三主备") { _, _ ->
            val top3 = (0 until adapter.count)
                .mapNotNull { adapter.getItem(it) }
                .filter { it.value != "\$1" && (it.speed.toLongOrNull() ?: 0L) > 0L }
                .take(3)
            if (top3.isEmpty()) {
                showUposToast("暂无可用测速结果，请等待测速完成")
                return@setNeutralButton
            }
            val serverValues = XposedInit.moduleRes.getStringArray(R.array.upos_values)
            prefs.edit().apply {
                putString(PREF_CUSTOM_UPOS_HOST, top3.joinToString("\n") { it.value })
                if (top3.first().value in serverValues) {
                    putString("upos_host", top3.first().value)
                }
            }.apply()
            onSelected?.invoke()
            val names = top3.joinToString(" / ") { shortHostName(it.value) }
            showUposToast("已设为主备三路：$names（重启生效）")
        }

        setOnDismissListener {
            scope.cancel()
            speedTestDispatcher.close()
        }

        view.setOnItemClickListener { _, _, pos, _ ->
            val item = adapter.getItem(pos - 1/*headerView*/)
                ?: return@setOnItemClickListener
            Log.d("Use UPOS Server ${item.name}: ${item.value}")
            prefs.edit().apply {
                if (item.isCustom) {
                    putString(PREF_CUSTOM_UPOS_HOST, item.value)
                } else {
                    remove(PREF_CUSTOM_UPOS_HOST)
                    putString("upos_host", item.value)
                }
            }.apply()
            onSelected?.invoke()
            showUposToast("已启用 UPOS 服务器：${item.name}（重启生效）")
        }

        setTitle("CDN 测速")
    }

    override fun show(): AlertDialog {
        val dialog = super.show()
        scope.launch {
            dialog.setTitle("正在测速……")
            val url = getTestUrl() ?: run {
                dialog.setTitle("测速失败")
                return@launch
            }
            val entries = XposedInit.moduleRes.getStringArray(R.array.upos_entries)
            val values = XposedInit.moduleRes.getStringArray(R.array.upos_values)
            val targets = entries.zip(values).map { (name, value) ->
                SpeedTestResult(name, value, "...")
            }.toMutableList()
            val customHosts = parseCustomUposHosts(prefs.getString(PREF_CUSTOM_UPOS_HOST, null))
            customHosts.reversed().forEach { host ->
                if (targets.none { it.value == host }) {
                    targets.add(0, SpeedTestResult("自定义（$host）", host, "...", isCustom = true))
                }
            }
            targets.forEach { adapter.add(it) }
            adapter.sort()
            targets.map { item ->
                launch {
                    item.speed = speedTest(item.value, url)
                    adapter.sort()
                }
            }.joinAll()
            dialog.setTitle("测速完成")
        }
        return dialog
    }

    private suspend fun speedTest(upos: String, rawUrl: String): String =
        withContext(speedTestDispatcher) {
            val result = probeUposNode(upos, rawUrl, maxBytes = 1024 * 1024, timeoutMs = 4500)
            when {
                result.code in 300..399 -> {
                    val host = result.redirectHost.orEmpty()
                    if (host.isNotEmpty() && !host.endsWith("bilivideo.com")) "302劫持" else "302跳转"
                }
                result.code in 200..299 && result.speedKBps > 0L -> result.speedKBps.toString()
                result.code == -1 -> "超时/失败"
                else -> "不可用(${result.code})"
            }
        }

    private suspend fun getTestUrl(): String? = withContext(speedTestDispatcher) {
        fetchPublicTestStreamUrl() ?: try {
            withTimeout(5000) {
                val cn = runCatchingOrNull { XposedInit.country.get(5L, TimeUnit.SECONDS) } == "cn"
                val json = if (cn) {
                    getPlayUrl(overseaTestParams, arrayOf("hk", "tw"))
                } else getPlayUrl(mainlandTestParams, arrayOf("cn"))
                json?.toJSONObject()?.optJSONObject("dash")?.getJSONArray("audio")
                    ?.asSequence<org.json.JSONObject>()
                    ?.minWithOrNull { a, b -> a.optInt("bandwidth") - b.optInt("bandwidth") }
                    ?.optString("base_url")?.replace("https", "http")
            }
        } catch (e: BiliRoamingApi.CustomServerException) {
            Log.w("请求解析服务器发生错误: ${e.message}")
            null
        } catch (e: Throwable) {
            null
        }
    }
}
