package me.iacn.biliroaming.hook

import android.net.Uri
import me.iacn.biliroaming.utils.Log
import me.iacn.biliroaming.utils.UposReplaceHelper.currentActiveHosts
import me.iacn.biliroaming.utils.UposReplaceHelper.enableAutoSelectUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.enableLivePcdnBlock
import me.iacn.biliroaming.utils.UposReplaceHelper.enablePcdnBlock
import me.iacn.biliroaming.utils.UposReplaceHelper.enableUposReplace
import me.iacn.biliroaming.utils.UposReplaceHelper.forceUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.gotchaRegex
import me.iacn.biliroaming.utils.UposReplaceHelper.hookTf
import me.iacn.biliroaming.utils.UposReplaceHelper.initVideoUposList
import me.iacn.biliroaming.utils.UposReplaceHelper.isNeedReplaceVideoUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.isOverseaUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.isPCdnUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.liveUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.replaceUpos
import me.iacn.biliroaming.utils.UposReplaceHelper.startAutoSelectIfEnabled
import me.iacn.biliroaming.utils.from
import me.iacn.biliroaming.utils.getObjectFieldOrNull
import me.iacn.biliroaming.utils.getObjectFieldOrNullAs
import me.iacn.biliroaming.utils.hookBeforeConstructor
import me.iacn.biliroaming.utils.hookBeforeMethod
import me.iacn.biliroaming.utils.setObjectField


class UposReplaceHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        if (!enableUposReplace || !(forceUpos || enablePcdnBlock || enableLivePcdnBlock || enableAutoSelectUpos)) return
        Log.d("startHook: UposReplaceHook")
        hookTf(mClassLoader)
        startAutoSelectIfEnabled()
        "tv.danmaku.ijk.media.player.IjkMediaAsset\$MediaAssertSegment\$Builder".from(mClassLoader)
            ?.run {
                hookBeforeConstructor(String::class.java, Int::class.javaPrimitiveType) { param ->
                    val baseUrl = param.args[0] as String
                    if (baseUrl.contains("live-bvc")) {
                        if (enableLivePcdnBlock && !baseUrl.contains(gotchaRegex)) {
                            param.args[0] = baseUrl.replaceUpos(liveUpos)
                        }
                    } else if (baseUrl.isNeedReplaceVideoUpos()) {
                        param.args[0] = baseUrl.replaceUpos()
                    } else if ((enablePcdnBlock || forceUpos || enableAutoSelectUpos) && baseUrl.startsWith("http") && !baseUrl.isPCdnUpos()) {
                        param.args[0] = baseUrl.replaceUpos(needReplace = false)
                    }
                    Log.d("UposReplace baseUrl: ${Uri.parse(baseUrl).encodedAuthority} -> ${Uri.parse(param.args[0] as String).encodedAuthority}")
                }

                if (!(enablePcdnBlock || forceUpos || enableAutoSelectUpos)) return@run
                hookBeforeMethod("setBackupUrls", MutableCollection::class.java) { param ->
                    val mediaAssertSegment = param.thisObject.getObjectFieldOrNull("target")
                    val baseUrl =
                        mediaAssertSegment?.getObjectFieldOrNullAs<String>("url").orEmpty()
                    if (baseUrl.isEmpty() || baseUrl.contains("live-bvc")) return@hookBeforeMethod
                    val backupUrls = (param.args[0] as? Collection<*>).orEmpty()
                        .filterIsInstance<String>().filterNot { it.isPCdnUpos() }
                    if (backupUrls.any { it.contains("live-bvc") }) return@hookBeforeMethod
                    reconstructBackupUposList(
                        baseUrl, backupUrls, mediaAssertSegment
                    )?.let {
                        Log.d("UposReplace backups: ${it.map { u -> Uri.parse(u).encodedAuthority }}")
                        param.args[0] = it
                    }
                }
            }
    }

    override fun lateInitHook() {
        initVideoUposList()
    }

    private fun reconstructBackupUposList(
        baseUrl: String, backupUrls: List<String>, mediaAssertSegment: Any?
    ): List<String>? {
        val hosts = currentActiveHosts()
        if (hosts.isEmpty()) return null
        val rawUrl = backupUrls.firstOrNull() ?: baseUrl
        if (baseUrl.isPCdnUpos()) {
            if (backupUrls.isEmpty()) return null
            mediaAssertSegment?.setObjectField("url", rawUrl.replaceUpos(hosts.first()))
            val backup = hosts.getOrNull(1)?.let {
                rawUrl.replaceUpos(it, enableAutoSelectUpos || rawUrl.isOverseaUpos())
            }
            return listOfNotNull(backup, baseUrl)
        }
        val baseHost = Uri.parse(baseUrl).encodedAuthority
        return hosts.filter { it != baseHost }.take(2).map { rawUrl.replaceUpos(it) }
    }
}
