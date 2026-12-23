package me.iacn.biliroaming.hook

import android.os.Bundle
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*

class VideoPageSwitchHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    override fun startHook() {
        val biliVideoDetailClass =
            "tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail".findClassOrNull(mClassLoader)
                ?: return
        val pageClass =
            "tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail\$Page".findClassOrNull(mClassLoader)
                ?: return
        val ugcSeasonField = runCatchingOrNull {
            biliVideoDetailClass.getDeclaredField("ugcSeason").apply { isAccessible = true }
        } ?: return
        val pageListField = runCatchingOrNull {
            biliVideoDetailClass.getDeclaredField("mPageList").apply { isAccessible = true }
        } ?: return

        fun withHiddenSeasonIfMultiPage(detail: Any?, block: () -> Any?): Any? {
            if (detail == null) return block()
            val season = ugcSeasonField.get(detail) ?: return block()
            val pages = pageListField.get(detail) as? List<*>
            if (pages == null || pages.size <= 1) return block()
            ugcSeasonField.set(detail, null)
            return try {
                block()
            } finally {
                ugcSeasonField.set(detail, season)
            }
        }

        val videoDetailsActivityClass =
            instance.videoDetailsActivityName.findClassOrNull(mClassLoader)
        val switchPageMethod = videoDetailsActivityClass?.declaredMethods?.firstOrNull {
            it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == pageClass &&
                it.returnType == Void.TYPE
        }
        val detailField = videoDetailsActivityClass?.declaredFields?.firstOrNull {
            it.type == biliVideoDetailClass
        }?.apply { isAccessible = true }
        if (switchPageMethod != null && detailField != null) {
            switchPageMethod.replaceMethod { param ->
                val detail = detailField.get(param.thisObject)
                withHiddenSeasonIfMultiPage(detail) {
                    param.invokeOriginalMethod()
                }
            }
        }

        val dataSourceClass = instance.videoDataSourceClass
        val setDataMethodName = instance.videoDataSourceSetData()
        if (dataSourceClass != null && !setDataMethodName.isNullOrEmpty()) {
            dataSourceClass.replaceMethod(
                setDataMethodName,
                biliVideoDetailClass,
                Bundle::class.java
            ) { param ->
                withHiddenSeasonIfMultiPage(param.args[0]) {
                    param.invokeOriginalMethod()
                }
            }
        }
    }
}
