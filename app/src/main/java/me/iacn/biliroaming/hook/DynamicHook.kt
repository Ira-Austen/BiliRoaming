package me.iacn.biliroaming.hook

import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.utils.*
import java.util.Collections
import java.util.WeakHashMap

class DynamicHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    private data class DynCommentInfo(
        val dynType: Long,
        val businessId: Long,
        val dynId: Long,
    )

    private val dynCommentInfoMap = Collections.synchronizedMap(WeakHashMap<Any, DynCommentInfo>())

    private val dynamicMossV1 by Weak { "com.bapis.bilibili.app.dynamic.v1.DynamicMoss" from mClassLoader }
    private val dynamicMossV2 by Weak { "com.bapis.bilibili.app.dynamic.v2.DynamicMoss" from mClassLoader }

    private val purifyTypes = run {
        sPrefs.getStringSet("customize_dynamic_type", null)
            ?.map { it.toInt() }.orEmpty()
    }
    private val purifyContents = run {
        sPrefs.getStringSet("customize_dynamic_keyword_content", null).orEmpty()
    }
    private val purifyContentRegexes by lazy { purifyContents.map { it.toRegex() } }
    private val contentRegexMode = sPrefs.getBoolean("dynamic_content_regex_mode", false)
    private val purifyUpNames = run {
        sPrefs.getStringSet("customize_dynamic_keyword_upname", null).orEmpty()
    }
    private val purifyUidList = run {
        sPrefs.getStringSet("customize_dynamic_keyword_uid", null)
            ?.mapNotNull { it.toLongOrNull() }.orEmpty()
    }
    private val removeTopicOfAll = sPrefs.getBoolean("customize_dynamic_all_rm_topic", false)
    private val removeUpOfAll = sPrefs.getBoolean("customize_dynamic_all_rm_up", false)
    private val removeLiveOfAll = sPrefs.getBoolean("customize_dynamic_all_rm_live", false)
    private val removeUpOfVideo = sPrefs.getBoolean("customize_dynamic_video_rm_up", false)
    private val preferVideoTab = sPrefs.getBoolean("prefer_video_tab", false)
    private val filterApplyToVideo = sPrefs.getBoolean("filter_apply_to_video", false)
    private val rmBlocked = sPrefs.getBoolean("customize_dynamic_rm_blocked", false)
    private val rmAdLink = sPrefs.getBoolean("customize_dynamic_rm_ad_link", false)

    private val needFilterDynamic = purifyTypes.isNotEmpty() || purifyContents.isNotEmpty()
            || purifyUpNames.isNotEmpty() || purifyUidList.isNotEmpty() || rmBlocked

    override fun startHook() {
        fixDynamicDetailComment()
        val hidden = sPrefs.getBoolean("hidden", false)
        if (hidden && (needFilterDynamic || removeTopicOfAll || removeUpOfAll || removeLiveOfAll)) {
            dynamicMossV2?.hookBeforeMethod(
                "dynAll",
                "com.bapis.bilibili.app.dynamic.v2.DynAllReq",
                instance.mossResponseHandlerClass
            ) { param ->
                param.args[1] = param.args[1].mossResponseHandlerProxy { reply ->
                    reply ?: return@mossResponseHandlerProxy
                    Log.d("upList: ${reply.callMethod("getUpList")}")
                    if (removeTopicOfAll)
                        reply.callMethod("clearTopicList")
                    if (removeUpOfAll || removeLiveOfAll) {
                        reply.callMethod("getUpList")?.runCatching UpList@{
                            val upList = this@UpList
                            val firstList =
                                upList.callMethodAs("getListList") ?: emptyList<Any>()
                            val secondList =
                                upList.callMethodAs("getListSecondList") ?: emptyList<Any>()
                            val allUpItems = firstList + secondList
                            val newItems = allUpItems.filter { item ->
                                val liveState = item.callMethodAs<Int>("getLiveStateValue")
                                val isLive = liveState > 0
                                when {
                                    removeUpOfAll && removeLiveOfAll -> false
                                    removeUpOfAll -> isLive
                                    else -> !isLive
                                }
                            }.onEachIndexed { index, item ->
                                item.callMethod("setPos", index + 1L)
                            }
                            upList.callMethod("clearList")
                            upList.callMethod("clearListSecond")
                            upList.callMethod("addAllList", newItems)
                        }?.onFailure { Log.e(it) }
                    }
                    if (needFilterDynamic)
                        filterDynamic(reply)
                }
            }
        }
        if (hidden && ((filterApplyToVideo && needFilterDynamic) || removeUpOfVideo)) {
            dynamicMossV2?.hookBeforeMethod(
                "dynVideo",
                "com.bapis.bilibili.app.dynamic.v2.DynVideoReq",
                instance.mossResponseHandlerClass
            ) {
                it.args[1] = it.args[1].mossResponseHandlerProxy { result ->
                    result?.let {
                        if (removeUpOfVideo)
                            it.callMethod("clearVideoUpList")
                        if (filterApplyToVideo && needFilterDynamic)
                            filterDynamic(it)
                    }
                }
            }
        }
        if (hidden && preferVideoTab) {
            dynamicMossV2?.hookBeforeMethod(
                "dynTab",
                "com.bapis.bilibili.app.dynamic.v2.DynTabReq",
                instance.mossResponseHandlerClass
            ) {
                it.args[1] = it.args[1].mossResponseHandlerReplaceProxy { reply ->
                    reply?.callMethod("ensureScreenTabIsMutable")
                    reply?.callMethodAs<MutableList<Any>>("getScreenTabList")?.map {
                        it.callMethod(
                            "setDefaultTab",
                            it.callMethodAs<String>("getName") == "video"
                        )
                    }
                    reply
                }
            }
            dynamicMossV1?.hookAfterMethod(
                if (instance.useNewMossFunc) "executeDynRed" else "dynRed",
                "com.bapis.bilibili.app.dynamic.v1.DynRedReq"
            ) { param ->
                param.result?.callMethod("setDefaultTab", "video")
            }
        }
    }

    private fun filterDynamic(reply: Any) {
        val dynamicList = reply.callMethod("getDynamicList") ?: return
        dynamicList.callMethod("ensureListIsMutable")
        val contentList = dynamicList.callMethodAs<MutableList<Any>>("getListList")
        val idxList = mutableSetOf<Int>()
        for ((idx, e) in contentList.withIndex()) {
            if (purifyTypes.isNotEmpty()) {
                val cardType = e.callMethodAs<Int>("getCardTypeValue")
                if (purifyTypes.contains(cardType)) {
                    idxList.add(idx)
                    continue
                }
            }

            val extend = e.callMethod("getExtend") ?: continue
            if (rmBlocked
                && extend.callMethodOrNull("hasOnlyFansProperty") == true
                && extend.callMethod("getOnlyFansProperty")?.callMethod("getHasPrivilege") == false
            ) {
                idxList.add(idx)
                continue
            }

            if (rmAdLink || purifyContents.isNotEmpty()) {
                val moduleList = e.callMethodAs<List<Any>>("getModulesList")
                if (rmAdLink && moduleList.any {
                        it.callMethodOrNull("hasModuleAdditional") == true
                                && it.callMethod("getModuleAdditional")
                            ?.callMethod("getTypeValue").let {
                                it == 2 || it == 6
                            } // additional_type_goods, additional_type_up_rcmd
                    }) {
                    idxList.add(idx)
                    continue
                }
                val modulesText = moduleList.joinToString(separator = "") {
                    it.callMethod("getModuleDesc")
                        ?.callMethodAs<String>("getText").orEmpty()
                }
                if (modulesText.isNotEmpty() && if (contentRegexMode)
                        purifyContentRegexes.any { modulesText.contains(it) }
                    else purifyContents.any { modulesText.contains(it) }
                ) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyContents.isNotEmpty()) {
                val contentOrig = extend
                    .callMethodAs<List<Any>>("getOrigDescList")
                    .joinToString(separator = "") {
                        it.callMethodAs<String>("getOrigText")
                    }
                if (contentOrig.isNotEmpty() && if (contentRegexMode)
                        purifyContentRegexes.any { contentOrig.contains(it) }
                    else purifyContents.any { contentOrig.contains(it) }
                ) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyContents.isNotEmpty()) {
                val content = extend
                    .callMethodAs<List<Any>>("getDescList")
                    .joinToString(separator = "") {
                        it.callMethodAs<String>("getOrigText")
                    }
                if (content.isNotEmpty() && if (contentRegexMode)
                        purifyContentRegexes.any { content.contains(it) }
                    else purifyContents.any { content.contains(it) }
                ) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyUpNames.isNotEmpty()) {
                val origName = extend.callMethodAs<String>("getOrigName")
                if (origName.isNotEmpty() && purifyUpNames.any { origName == it }) {
                    idxList.add(idx)
                    continue
                }
            }

            if (purifyUidList.isNotEmpty()) {
                val uid = extend.callMethodAs<Long>("getUid")
                if (uid > 0L && purifyUidList.any { uid == it }) {
                    idxList.add(idx)
                    continue
                }
            }
        }
        idxList.reversed().forEach {
            contentList.removeAt(it)
        }
    }

    private fun fixDynamicDetailComment() {
        val viewModelClass =
            "com.bilibili.bplus.followinglist.detail.DynamicDetailViewModel".findClassOrNull(mClassLoader)
                ?: return
        val dynDetailReplyClass =
            "com.bapis.bilibili.app.dynamic.v2.DynDetailReply".findClassOrNull(mClassLoader)
                ?: return
        val fragmentActivityClass =
            "androidx.fragment.app.FragmentActivity".findClassOrNull(mClassLoader)
                ?: return

        val parseDataMethod = viewModelClass.declaredMethods.firstOrNull {
            it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == dynDetailReplyClass &&
                List::class.java.isAssignableFrom(it.returnType)
        } ?: return

        val createCommentPageMethod = viewModelClass.declaredMethods.firstOrNull {
            it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == fragmentActivityClass &&
                it.returnType != Void.TYPE
        } ?: return

        parseDataMethod.hookAfterMethod { param ->
            val reply = param.args[0] ?: return@hookAfterMethod
            val extend = reply.callMethodOrNull("getItem")?.callMethodOrNull("getExtend")
                ?: return@hookAfterMethod
            val dynType = extend.callMethodOrNullAs<Long>("getDynType") ?: 0L
            val businessId = extend.callMethodOrNullAs<String>("getBusinessId")?.toLongOrNull() ?: 0L
            val dynId = extend.callMethodOrNullAs<String>("getDynIdStr")?.toLongOrNull() ?: 0L
            dynCommentInfoMap[param.thisObject] = DynCommentInfo(dynType, businessId, dynId)
        }

        createCommentPageMethod.hookAfterMethod { param ->
            val commentPage = param.result ?: return@hookAfterMethod
            val activity = param.args[0] ?: return@hookAfterMethod
            val getOidMethod = commentPage.javaClass.declaredMethods.firstOrNull {
                it.parameterTypes.isEmpty() && it.returnType == Long::class.javaPrimitiveType
            } ?: return@hookAfterMethod
            val currentOid = runCatchingOrNull { getOidMethod.invoke(commentPage) as? Long }
                ?: return@hookAfterMethod
            if (currentOid > 0L) return@hookAfterMethod

            val info = dynCommentInfoMap[param.thisObject] ?: return@hookAfterMethod
            val (fixedOid, isDraw, isVideo) = when {
                info.dynType == 2L && info.businessId > 0L -> Triple(info.businessId, true, false)
                info.dynType == 8L && info.businessId > 0L -> Triple(info.businessId, false, true)
                info.dynId > 0L -> Triple(info.dynId, false, false)
                info.businessId > 0L -> Triple(info.businessId, false, false)
                else -> return@hookAfterMethod
            }
            val ctor = commentPage.javaClass.constructors.firstOrNull {
                it.parameterTypes.size == 6 &&
                    it.parameterTypes[0] == fragmentActivityClass &&
                    it.parameterTypes[1] == Long::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[3] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[4] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[5] == Int::class.javaPrimitiveType
            } ?: return@hookAfterMethod

            val cardType = info.dynType.toInt().takeIf { it > 0 } ?: -1
            val fixedPage = runCatchingOrNull {
                ctor.newInstance(activity, fixedOid, isDraw, isVideo, -1, cardType)
            } ?: return@hookAfterMethod
            Log.d("Fixed dynamic comment oid: dynType=${info.dynType}, businessId=${info.businessId}, dynId=${info.dynId} -> oid=$fixedOid, isDraw=$isDraw")
            param.result = fixedPage
        }
    }
}
