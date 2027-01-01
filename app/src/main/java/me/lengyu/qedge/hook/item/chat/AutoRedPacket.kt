package me.lengyu.qedge.hook.item.chat

import android.app.Activity
import android.app.Dialog
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernel.nativeinterface.WalletElement
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import me.lengyu.qedge.hook.annotation.HookItemAnnotation
import me.lengyu.qedge.hook.api.OnReceiveMsg
import me.lengyu.qedge.hook.base.BaseSwitchHookItem
import me.lengyu.qedge.utils.HostInfo
import me.lengyu.qedge.utils.LogUtils
import me.lengyu.qedge.utils.ModuleConfig
import me.lengyu.qedge.utils.ReflectUtils
import me.lengyu.qedge.utils.Toasts
import me.lengyu.qedge.utils.hook.hookAfter
import me.lengyu.qedge.utils.qq.MsgTool
import me.lengyu.qedge.utils.qq.QQCurrentEnv
import java.lang.ref.WeakReference
import java.util.WeakHashMap

@HookItemAnnotation(value = "自动抢红包", category = "item", tag = "自动抢红包", process = "Main",
    desc = "普通红包、拼手气红包、自动跳转聊天、后台尝试拉起、延迟、回复和黑名单")
object AutoRedPacket : BaseSwitchHookItem() {
    const val ENABLE = "red_packet_enable"
    const val STATUS = "red_packet_last_status"
    const val HISTORY = "red_packet_status_history"
    const val API_RECEIVE = "red_packet_api_receive"
    const val AUTO_JUMP = "red_packet_auto_jump"
    const val BACKGROUND_JUMP = "red_packet_background_jump"
    const val NORMAL = "red_packet_normal"
    const val FAILURE = "red_packet_failure"
    const val DELAY = "red_packet_delay_ms"
    const val REPLY_ENABLE = "red_packet_reply_enable"
    const val REPLY = "red_packet_reply"
    const val GROUPS = "red_packet_blocked_groups"
    const val SENDERS = "red_packet_blocked_senders"
    private const val TAG = "AutoRedPacket"
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val ledger = RedPacketLedger()
    private val bindings = WeakHashMap<ViewGroup, String>()
    private val pending = ArrayList<Attempt>()
    private var active: Attempt? = null
    private var sinceSeconds = 0L
    private var failureToastAt = -5000L
    private var enabledBefore = false
    private var unavailable = false

    private class Attempt(
        val key: String, val account: String, val record: MsgRecord, val bill: String,
        var kind: RedPacketRules.Kind, val readyAt: Long,
        var root: WeakReference<ViewGroup>? = null, var vb: WeakReference<Any>? = null
    ) {
        val apiMode = ModuleConfig.getBoolean(API_RECEIVE, false)
        var apiFlow: QqRedPacketFlow? = null
        var apiResult: QqRedPacketFlow.Result? = null
        var waitingForChat = false
        var jumpStarted = false
        var jumpDeferred = false
        var bubbleOpened = false
        var bubbleTapSent = false
        var bubbleUpConsumed: Boolean? = null
        var releaseTouch: Runnable? = null
        var cancelTouch: (() -> Unit)? = null
        var settleUntil = 0L
        var chatDeadline = 0L
        var deadline = 0L
        var queryPending = false
        var queryStarted = 0L
        var openAttempts = 0
        var lastOpenAt = 0L
        var sourceActivity: WeakReference<Activity>? = null
        var resumedActivity: WeakReference<Activity>? = null
        val dialogs = ArrayList<WeakReference<Dialog>>()
        var buttonLogged = false
        var windowLogged = false
        var receivingController: WeakReference<Any>? = null
        var clickedNativeButton: WeakReference<View>? = null
        var walletActivity: WeakReference<Activity>? = null
        var walletDialog: WeakReference<Dialog>? = null
    }

    @JvmStatic fun enabled(): Boolean = ModuleConfig.getBoolean(ENABLE, false)

    @JvmStatic fun settingsChanged() {
        handler.post {
            enabledBefore = enabled()
            if (enabledBefore && unavailable && !ModuleConfig.getBoolean(API_RECEIVE, false)) failure("当前 QQ 版本未找到红包聊天气泡入口")
            sinceSeconds = System.currentTimeMillis() / 1000 + 1
            pending.clear()
            handler.removeCallbacks(drainTask)
            active?.let { finish(it, null) }
        }
    }

    override fun onInit(): Boolean = HostInfo.isQQ

    override fun onHook() {
        val method = ReflectUtils.hostClassLoader?.let(RepeatMsg::getBubbleBindMethod)
        sinceSeconds = System.currentTimeMillis() / 1000 + 1
        enabledBefore = enabled()
        if (method == null) {
            unavailable = true
            if (enabled() && !ModuleConfig.getBoolean(API_RECEIVE, false)) failure("当前 QQ 未找到红包聊天气泡入口")
        } else {
            try {
                method.hookAfter(this) { param ->
                    val vb = param.thisObject ?: return@hookAfter
                    handler.post { safe { bind(vb) } }
                }
            } catch (error: Throwable) {
                unavailable = true
                if (!ModuleConfig.getBoolean(API_RECEIVE, false)) failure("聊天气泡 Hook 安装失败：${error.javaClass.simpleName}")
            }
        }
        if (!unavailable) status("聊天气泡 Hook 已安装，等待新红包")
        try {
            OnReceiveMsg.registerListener { message ->
                val record = message as? MsgRecord ?: return@registerListener
                if (record.elements?.any { it.walletElement != null } != true) return@registerListener
                val receivedAt = SystemClock.uptimeMillis()
                val account = QQCurrentEnv.getCurrentUin().orEmpty()
                handler.post { safe {
                    if (account.isNotBlank() && account == QQCurrentEnv.getCurrentUin()) receive(record, receivedAt)
                } }
            }
        } catch (error: Throwable) {
            failure("收消息监听注册失败，当前聊天领取仍可使用：${error.javaClass.simpleName}")
        }
        try {
            Instrumentation::class.java.getDeclaredMethod("callActivityOnResume", Activity::class.java).hookAfter(this) { param ->
                val activity = param.args[0] as Activity
                val a = active ?: return@hookAfter
                if (SystemClock.uptimeMillis() < a.deadline) {
                    a.resumedActivity = WeakReference(activity)
                    handler.removeCallbacks(pollTask)
                    handler.post(pollTask)
                }
            }
        } catch (error: Throwable) {
            failure("领取 Activity 监听安装失败：${error.javaClass.simpleName}")
        }
        try {
            Dialog::class.java.getDeclaredMethod("show").hookAfter(this) { param ->
                val dialog = param.thisObject as Dialog
                val a = active ?: return@hookAfter
                val owner = dialog.ownerActivity ?: activityOf(dialog.context)
                if (!a.waitingForChat && SystemClock.uptimeMillis() < a.deadline && (walletClass(dialog.javaClass.name) ||
                        owner != null && (owner === a.sourceActivity?.get() || owner === a.resumedActivity?.get()))) {
                    a.dialogs.removeAll { it.get()?.isShowing != true }
                    if (a.dialogs.size < 8 && a.dialogs.none { it.get() === dialog }) a.dialogs.add(WeakReference(dialog))
                    handler.removeCallbacks(pollTask)
                    handler.post(pollTask)
                }
            }
        } catch (error: Throwable) {
            failure("领取弹窗监听安装失败：${error.javaClass.simpleName}")
        }
        installReceivingPageHooks()
    }

    private fun installReceivingPageHooks() {
        val loader = ReflectUtils.hostClassLoader ?: return
        for ((name, readyMethod) in listOf(
            "com.tenpay.sdk.activity.GrapHbActivity" to "showPreGrabView",
            "com.tenpay.sdk.activity.GrapSpecifyHBActivity" to "showGrabUI"
        )) {
            try {
                val type = loader.loadClass(name)
                val methods = listOf(type.getDeclaredMethod("processData", org.json.JSONObject::class.java),
                    if (readyMethod == "showPreGrabView") type.getDeclaredMethod(readyMethod, String::class.java)
                    else type.getDeclaredMethod(readyMethod))
                for (method in methods) method.hookAfter(this) { param ->
                    val controller = param.thisObject ?: return@hookAfter
                    handler.post { safe {
                        val a = active ?: return@safe
                        if (a.apiMode || a.waitingForChat || !a.bubbleTapSent || SystemClock.uptimeMillis() >= a.deadline) return@safe
                        a.receivingController = WeakReference(controller)
                        handler.removeCallbacks(pollTask)
                        handler.post(pollTask)
                    } }
                }
            } catch (error: Throwable) {
                failure("红包图片按钮监听安装失败（${error.javaClass.simpleName}）")
            }
        }
    }

    private fun packetKey(account: String, record: MsgRecord, wallet: WalletElement): String =
        "$account:${record.chatType}:${record.peerUid}:${wallet.billNo}"

    private fun eligible(record: MsgRecord, wallet: WalletElement, account: String): Boolean {
        if (RedPacketRules.excludedExclusive(wallet.msgType, wallet.redChannel)) return false
        val isOn = enabled()
        if (isOn && !enabledBefore) sinceSeconds = System.currentTimeMillis() / 1000
        enabledBefore = isOn
        if (!isOn || !isEnable() || account.isBlank()) return false
        if (!RedPacketRules.fresh(record.msgTime, sinceSeconds, System.currentTimeMillis() / 1000)) return false
        val selfUid = QQCurrentEnv.getCurrentUid().orEmpty()
        if (record.senderUin.toString() == account || selfUid.isNotBlank() && record.senderUid == selfUid) return false
        return !wallet.billNo.isNullOrBlank() && wallet.grabbedAmount <= 0 &&
            wallet.grapUin?.contains(account.toLongOrNull()) != true
    }

    private fun kind(wallet: WalletElement, root: ViewGroup? = null): RedPacketRules.Kind {
        if (RedPacketRules.excludedExclusive(wallet.msgType, wallet.redChannel)) return RedPacketRules.Kind.EXCLUSIVE
        if (ModuleConfig.getBoolean(API_RECEIVE, false)) return RedPacketRules.apiKind(wallet.msgType)
        val labels = ArrayList<String>()
        listOf(wallet.receiver, wallet.sender).forEach { aio ->
            if (aio != null) labels.addAll(listOfNotNull(aio.title, aio.subTitle, aio.content, aio.notice))
        }
        if (root != null) views(root).filterIsInstance<TextView>().forEach { labels.add(it.text.toString()) }
        val displayedKind = RedPacketRules.kind(labels)
        if (displayedKind != RedPacketRules.Kind.NORMAL) return displayedKind
        return RedPacketRules.apiKind(wallet.msgType)
    }

    private fun bind(vb: Any) {
        val root = RepeatMsg.boundRoot(vb) ?: return
        val record = RepeatMsg.boundRecord(vb) ?: return
        val account = QQCurrentEnv.getCurrentUin().orEmpty()
        val wallet = wallet(record) ?: run { bindings.remove(root); return }
        val key = packetKey(account, record, wallet)
        bindings[root] = key
        val existing = active?.takeIf { it.key == key } ?: pending.firstOrNull { it.key == key }
        if (existing != null && existing.record.msgId == record.msgId) {
            if (!existing.apiMode && !existing.bubbleTapSent) {
                existing.kind = kind(wallet, root)
                if (!allowed(record, existing.kind)) {
                    pending.remove(existing)
                    if (active === existing) finish(existing, null)
                    return
                }
            }
            if (root.hasWindowFocus() || existing.root?.get()?.hasWindowFocus() != true) {
                existing.root = WeakReference(root)
                existing.vb = WeakReference(vb)
            }
            if (active === existing && existing.waitingForChat) {
                handler.removeCallbacks(pollTask)
                handler.post(pollTask)
            }
            return
        }
        if (ledger.contains(key) || !eligible(record, wallet, account)) return
        enqueue(account, record, wallet, kind(wallet, root), root, vb)
    }

    private fun receive(record: MsgRecord, receivedAt: Long) {
        if (!ModuleConfig.getBoolean(API_RECEIVE, false) && !ModuleConfig.getBoolean(AUTO_JUMP, false) &&
            !ModuleConfig.getBoolean(BACKGROUND_JUMP, false)) return
        val account = QQCurrentEnv.getCurrentUin().orEmpty()
        val wallet = wallet(record) ?: return
        if (!eligible(record, wallet, account)) return
        val key = packetKey(account, record, wallet)
        if (ledger.contains(key)) return
        status("已收到新红包，等待设置的领取延迟")
        enqueue(account, record, wallet, kind(wallet), receivedAt = receivedAt)
    }

    private fun enqueue(account: String, record: MsgRecord, wallet: WalletElement, kind: RedPacketRules.Kind,
                        root: ViewGroup? = null, vb: Any? = null,
                        receivedAt: Long = SystemClock.uptimeMillis()) {
        if (!allowed(record, kind)) {
            status(if (kind == RedPacketRules.Kind.UNSUPPORTED) "红包类型未识别或为任务红包，未入队" else "红包被类型开关或黑名单过滤")
            return
        }
        if (pending.size >= 32) { status("红包处理队列已满，本次未入队"); return }
        if (!ledger.add(packetKey(account, record, wallet), SystemClock.uptimeMillis())) return
        val configuredDelay = ModuleConfig.getInt(DELAY, 0).coerceIn(0, RedPacketRules.MAX_DELAY_MS)
        pending.add(Attempt(packetKey(account, record, wallet), account, record, wallet.billNo, kind,
            RedPacketRules.readyAt(receivedAt, configuredDelay),
            root?.let { WeakReference(it) }, vb?.let { WeakReference(it) }))
        status("红包入队：模式=${if (ModuleConfig.getBoolean(API_RECEIVE, false)) "接口" else "界面"}，类型=$kind，设置延迟=${configuredDelay}ms")
        drain()
    }

    private fun allowed(record: MsgRecord, kind: RedPacketRules.Kind): Boolean = enabled() && isEnable() &&
        wallet(record)?.let { !RedPacketRules.excludedExclusive(it.msgType, it.redChannel) } == true &&
        RedPacketRules.allowed(kind, ModuleConfig.getBoolean(NORMAL, true),
            record.chatType, peer(record), record.senderUin.takeIf { it > 0 }?.toString().orEmpty(),
            RedPacketRules.ids(ModuleConfig.getString(GROUPS, "")), RedPacketRules.ids(ModuleConfig.getString(SENDERS, "")))

    private fun peer(record: MsgRecord): String = if (record.chatType == 2) record.peerUin.takeIf { it > 0 }?.toString()
        ?: record.peerUid.orEmpty() else record.peerUid.orEmpty()

    private fun drain() {
        if (active != null) return
        handler.removeCallbacks(drainTask)
        val now = SystemClock.uptimeMillis()
        pending.removeAll { !allowed(it.record, it.kind) || it.account != QQCurrentEnv.getCurrentUin() ||
            !RedPacketRules.fresh(it.record.msgTime, sinceSeconds, System.currentTimeMillis() / 1000) }
        val a = pending.minByOrNull { it.readyAt } ?: return
        if (now < a.readyAt) { handler.postDelayed(drainTask, a.readyAt - now); return }
        pending.remove(a)
        active = a
        val context = HostInfo.getHostContext()
        if (context == null) { finish(a, "QQ 上下文未就绪，已取消本次领取"); return }
        if (a.apiMode) {
            startApiReceive(a, context)
            return
        }
        val blocked = deviceBlockReason(context)
        if (blocked != null) { finish(a, blocked); return }
        a.waitingForChat = true
        a.chatDeadline = now + 10_000
        a.deadline = a.chatDeadline
        val root = currentRoot(a)
        if (root != null && tryOpenPacket(a, root)) return
        a.settleUntil = now + if (foregroundActivity() != null) 30 else 0
        status(if (root == null) "等待聊天视图或准备跳转" else "已匹配消息，等待红包气泡就绪")
        handler.post(pollTask)
    }

    private fun apiMayContinue(a: Attempt): Boolean = active === a && a.apiMode &&
        ModuleConfig.getBoolean(API_RECEIVE, false) && a.account == QQCurrentEnv.getCurrentUin() &&
        allowed(a.record, a.kind) && SystemClock.uptimeMillis() < a.deadline

    private fun startApiReceive(a: Attempt, context: Context) {
        a.deadline = SystemClock.uptimeMillis() + 20_000
        val wallet = wallet(a.record)
        if (wallet == null || !eligible(a.record, wallet, a.account)) { finish(a, "接口领取前红包状态已变化"); return }
        try {
            val setupStartedAt = System.nanoTime()
            val configuredDelay = ModuleConfig.getInt(DELAY, 0).coerceIn(0, RedPacketRules.MAX_DELAY_MS)
            val receivedElapsed = (SystemClock.uptimeMillis() - (a.readyAt - configuredDelay)).coerceAtLeast(0)
            val delayOverrun = (SystemClock.uptimeMillis() - a.readyAt).coerceAtLeast(0)
            status("QQ 接口启动：类型=${a.kind}，设置延迟=${configuredDelay}ms，收包至接口启动=${receivedElapsed}ms，到期后排队=${delayOverrun}ms；复核红包并构建请求")
            a.apiFlow = QqRedPacketApi.create(context, a.record, wallet, a.account,
                { apiMayContinue(a) }, { result ->
                if (!apiMayContinue(a)) return@create
                a.apiResult = result
                handler.removeCallbacks(pollTask)
                handler.post { deliverApiResult(a) }
            }, onStage = { stage, elapsed -> status("QQ 接口阶段：$stage ${elapsed}ms") })
            status("QQ 接口请求构建完成，耗时=${((System.nanoTime() - setupStartedAt) / 1_000_000L)}ms；开始预领取")
            a.apiFlow?.start()
            if (active === a && a.apiResult == null) handler.postDelayed(pollTask, a.deadline - SystemClock.uptimeMillis())
        } catch (error: Throwable) {
            val message = if (error is QqRedPacketApi.InitializationFailure) {
                "QQ 接口初始化失败[${error.stage.code}]：${error.stage.description}；未回退到界面点击"
            } else {
                "QQ 接口请求启动失败（${error.javaClass.simpleName}），未回退到界面点击"
            }
            finish(a, message)
        }
    }

    private fun deliverApiResult(a: Attempt) {
        if (!apiMayContinue(a)) return
        when (val result = a.apiResult ?: return) {
            is QqRedPacketFlow.Result.Success -> {
                status("QQ 钱包回调确认本人领取成功")
                finish(a, null)
                sendReply(a)
            }
            is QqRedPacketFlow.Result.Failure -> finish(a, result.message)
        }
    }

    private fun sendReply(a: Attempt) {
        if (!ModuleConfig.getBoolean(REPLY_ENABLE, false) || a.account != QQCurrentEnv.getCurrentUin()) return
        val text = ModuleConfig.getString(REPLY, "").trim()
        if (text.isEmpty()) return
        val contact = contact(a.record) ?: return
        runCatching { MsgTool.sendMsg(contact, text) }.onFailure { failure("红包已领取，自动回复发送失败") }
    }

    private fun matchingRoot(a: Attempt): ViewGroup? {
        val root = a.root?.get() ?: return null
        val vb = a.vb?.get() ?: return null
        if (RepeatMsg.boundRoot(vb) !== root || bindings[root] != a.key) return null
        val record = RepeatMsg.boundRecord(vb) ?: return null
        val wallet = wallet(record) ?: return null
        return root.takeIf { record.msgId == a.record.msgId && wallet.billNo == a.bill &&
            packetKey(a.account, record, wallet) == a.key }
    }

    private fun currentRoot(a: Attempt): ViewGroup? = matchingRoot(a)?.takeIf {
        it.isShown && it.isAttachedToWindow && it.hasWindowFocus()
    }

    private fun foregroundActivity(): Activity? = QQCurrentEnv.getActivity()?.takeUnless {
        it.isFinishing || it.isDestroyed || it.packageName != HostInfo.packageName ||
            it.window?.decorView?.hasWindowFocus() != true
    }

    private fun deviceBlockReason(context: Context): String? {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return "无法读取屏幕状态，已停止自动领取"
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            ?: return "无法读取锁屏状态，已停止自动领取"
        return when {
            !power.isInteractive -> "屏幕已关闭，已停止自动领取"
            keyguard.isKeyguardLocked -> "手机已锁定，已停止自动领取"
            else -> null
        }
    }

    private fun jumpToChat(a: Attempt, context: Context) {
        val activity = foregroundActivity()
        if (!RedPacketRules.mayJump(activity != null, ModuleConfig.getBoolean(AUTO_JUMP, false),
                ModuleConfig.getBoolean(BACKGROUND_JUMP, false), deviceBlockReason(context) != null)) {
            if (!a.jumpDeferred) {
                a.jumpDeferred = true
                status("跳转开关未允许当前状态，等待当前聊天红包视图")
            }
            return
        }
        val uin = a.record.peerUin.takeIf { it > 0 }?.toString()
        val chatType = RedPacketRules.qqChatType(a.record.chatType)
        if (uin == null || chatType == null) { finish(a, "红包会话信息不完整，已取消跳转"); return }
        val intent = Intent().apply {
            setClassName(HostInfo.packageName, "com.tencent.mobileqq.activity.ChatActivity")
            putExtra("uin", uin)
            putExtra("uintype", chatType)
            putExtra("uinname", a.record.peerName.orEmpty())
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        a.jumpStarted = true
        status(if (activity == null) "已请求后台拉起 QQ，等待系统和聊天页" else "已请求打开红包会话，等待聊天页")
        try {
            (activity ?: context).startActivity(intent)
        } catch (error: Throwable) {
            finish(a, "打开聊天失败（${error.javaClass.simpleName}），需核对 QQ 跳转接口或后台弹窗权限")
        }
    }

    private class LocatedPacket(val root: ViewGroup, val card: View, val area: Rect, val rootX: Int, val rootY: Int)

    private fun locatePacket(a: Attempt, root: ViewGroup): LocatedPacket? {
        if (currentRoot(a) !== root || !root.isEnabled) return null
        val rootVisible = Rect()
        if (!root.getLocalVisibleRect(rootVisible) || rootVisible.isEmpty) return null
        val rootLocation = IntArray(2)
        root.getLocationOnScreen(rootLocation)
        val cards = views(root).filter { it.javaClass.simpleName.contains("BubbleLayoutCompatPress") }
            .filter { it.isEnabled && it.isAttachedToWindow && it.hasWindowFocus() }
            .mapNotNull { card ->
                val area = Rect()
                if (!card.getLocalVisibleRect(area) || area.isEmpty) return@mapNotNull null
                val location = IntArray(2)
                card.getLocationOnScreen(location)
                area.offset(location[0] - rootLocation[0], location[1] - rootLocation[1])
                if (!area.intersect(rootVisible) || area.isEmpty) return@mapNotNull null
                LocatedPacket(root, card, area, rootLocation[0], rootLocation[1])
            }
        // 同一消息中出现多个候选时，不猜测其中哪一个是红包。
        return cards.singleOrNull()
    }

    private fun dispatchPacketTouch(target: LocatedPacket, action: Int, downTime: Long): Boolean {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
            target.area.exactCenterX(), target.area.exactCenterY(), 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try { target.root.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun tryOpenPacket(a: Attempt, root: ViewGroup): Boolean {
        val located = locatePacket(a, root) ?: return false
        val record = a.vb?.get()?.let(RepeatMsg::boundRecord) ?: return false
        val wallet = wallet(record) ?: return false
        val currentKind = kind(wallet, root)
        if (!eligible(record, wallet, a.account) || !allowed(record, currentKind)) {
            finish(a, "目标红包状态或类型已变化，已取消点击")
            return true
        }
        a.kind = currentKind
        a.waitingForChat = false
        a.bubbleTapSent = true
        a.deadline = SystemClock.uptimeMillis() + 20_000
        a.resumedActivity = null
        a.sourceActivity = activityOf(root.context)?.let { WeakReference(it) }
        val downTime = SystemClock.uptimeMillis()
        a.cancelTouch = { dispatchPacketTouch(located, MotionEvent.ACTION_CANCEL, downTime); Unit }
        if (!dispatchPacketTouch(located, MotionEvent.ACTION_DOWN, downTime)) {
            finish(a, "已定位红包卡片，但消息视图未接收触摸")
            return true
        }
        if (active !== a) return true
        status("已定位红包卡片，正在发送短按，等待领取窗口确认")
        val release = Runnable { safe {
            if (active !== a) return@safe
            a.releaseTouch = null
            val context = HostInfo.getHostContext()
            val current = locatePacket(a, root)
            val latestRecord = a.vb?.get()?.let(RepeatMsg::boundRecord)
            val latestWallet = latestRecord?.let(::wallet)
            val valid = latestRecord != null && latestWallet != null &&
                eligible(latestRecord, latestWallet, a.account) && allowed(latestRecord, kind(latestWallet, root)) &&
                context != null && deviceBlockReason(context) == null &&
                a.account == QQCurrentEnv.getCurrentUin() && allowed(a.record, a.kind) &&
                current?.card === located.card && current.area == located.area &&
                current.rootX == located.rootX && current.rootY == located.rootY
            if (!valid) {
                finish(a, "短按期间红包位置、消息或窗口状态变化，已取消触摸")
                return@safe
            }
            a.cancelTouch = null
            val released = try {
                dispatchPacketTouch(located, MotionEvent.ACTION_UP, downTime)
            } catch (error: Throwable) {
                runCatching { dispatchPacketTouch(located, MotionEvent.ACTION_CANCEL, downTime) }
                throw error
            }
            if (active !== a) return@safe
            a.bubbleUpConsumed = released
            // UP 的分发返回值不等同于业务点击结果；窗口与到账状态仍需各自确认。
            status(if (released) "红包卡片短按已发送，等待领取窗口确认"
                else "红包卡片抬起事件返回未消费，等待领取窗口或结果回查确认")
            handler.removeCallbacks(pollTask)
            handler.post(pollTask)
        } }
        a.releaseTouch = release
        handler.postDelayed(release, 60)
        return true
    }

    private fun tapView(target: View, anchor: View? = null): Boolean {
        if (!target.isEnabled || !target.isShown || !target.isAttachedToWindow || !target.hasWindowFocus()) return false
        val visible = Rect()
        if (!target.getGlobalVisibleRect(visible) || visible.isEmpty) return false
        val labelRect = Rect()
        if (anchor != null && anchor.getGlobalVisibleRect(labelRect)) {
            if (!visible.intersect(labelRect)) return false
        }
        if (target.hasOnClickListeners() && target.performClick()) return true
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        val x = visible.exactCenterX()
        val y = visible.exactCenterY()
        val downTime = SystemClock.uptimeMillis()
        fun dispatch(action: Int): Boolean {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            event.offsetLocation(-location[0].toFloat(), -location[1].toFloat())
            return try { target.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        // QQ 可在触摸分发中处理气泡手势，此时外层不一定带 OnClickListener。
        return try {
            if (dispatch(MotionEvent.ACTION_DOWN)) {
                dispatch(MotionEvent.ACTION_UP)
            } else {
                dispatch(MotionEvent.ACTION_CANCEL)
                LogUtils.e(TAG, "红包控件未消费触摸：${target.javaClass.name}, clickable=${target.isClickable}")
                false
            }
        } catch (error: Throwable) {
            runCatching { dispatch(MotionEvent.ACTION_CANCEL) }
            throw error
        }
    }

    private val drainTask = Runnable { safe { drain() } }
    private val pollTask = Runnable { safe { poll() } }

    private fun poll() {
        val a = active ?: return
        if (!allowed(a.record, a.kind) || a.account != QQCurrentEnv.getCurrentUin()) { finish(a, null); return }
        val now = SystemClock.uptimeMillis()
        if (a.apiMode) {
            if (!ModuleConfig.getBoolean(API_RECEIVE, false)) { finish(a, "接口领取已关闭"); return }
            when (val result = a.apiResult) {
                is QqRedPacketFlow.Result.Success -> {
                    status("QQ 钱包回调确认本人领取成功")
                    finish(a, null)
                    sendReply(a)
                    return
                }
                is QqRedPacketFlow.Result.Failure -> { finish(a, result.message); return }
                null -> Unit
            }
            if (now >= a.deadline) { finish(a, "QQ 接口请求超时，结果未确认，不自动重试或回退点击"); return }
            handler.removeCallbacks(pollTask)
            handler.postDelayed(pollTask, a.deadline - now)
            return
        }
        val context = HostInfo.getHostContext()
        if (context == null) { finish(a, "QQ 上下文未就绪，已停止自动领取"); return }
        val blocked = deviceBlockReason(context)
        if (blocked != null) { finish(a, blocked); return }
        if (a.waitingForChat) {
            val root = currentRoot(a)
            if (now >= a.chatDeadline) {
                val reason = when {
                    root != null -> "等待超时：已匹配消息，但未找到可见且可操作的红包气泡"
                    matchingRoot(a) != null -> "等待超时：目标消息未显示或窗口未获得焦点"
                    else -> "等待超时：未匹配到目标红包消息绑定"
                }
                finish(a, reason)
                return
            }
            if (root != null) {
                if (tryOpenPacket(a, root)) return
            } else if (!a.jumpStarted && now >= a.settleUntil) {
                val bound = matchingRoot(a)
                val foreground = foregroundActivity()
                val waitingForFocus = bound?.isShown == true && bound.isAttachedToWindow &&
                    foreground != null && activityOf(bound.context) === foreground
                if (!waitingForFocus) jumpToChat(a, context)
            }
            if (active === a) {
                handler.removeCallbacks(pollTask)
                handler.postDelayed(pollTask, 20)
            }
            return
        }
        if (now >= a.deadline) {
            val reason = when {
                a.buttonLogged && a.openAttempts == 0 -> "领取页未找到可识别的开/领取按钮，需截图和控件适配"
                a.openAttempts > 0 -> "已尝试点击领取按钮，但未回查确认领取成功"
                a.bubbleUpConsumed == false && !a.bubbleOpened -> "抬起事件返回未消费，等待超时仍未识别领取窗口或确认到账"
                a.receivingController != null && !a.bubbleOpened -> "已捕获红包 Fragment，但红包编号、账号或按钮可见状态未匹配"
                else -> "未匹配红包领取窗口，需核对当前 QQ 版本"
            }
            finish(a, reason)
            return
        }
        if (a.releaseTouch != null) return
        val controller = a.receivingController?.get()
        val page = controller?.let { QqRedPacketPage.resolve(it, a.bill, a.account) }
        val root = if (controller != null) page?.root else receivingRoot(a)
        if (root != null && root.hasWindowFocus()) {
            a.bubbleOpened = true
            val nodes = views(root)
            val error = nodes.filterIsInstance<TextView>().map { it.text.toString() }.firstOrNull { text ->
                listOf("手慢了", "已被领完", "红包已过期", "不是发给你的", "不是你的专属", "领取失败").any(text::contains)
            }
            if (error != null) { finish(a, error.take(100)); return }
            if (page != null) {
                when (page.state) {
                    5, 7 -> { finish(a, "QQ 要求实名或协议确认，请在 QQ 中手动处理"); return }
                    16 -> {
                        val button = page.button
                        if (a.clickedNativeButton?.get() !== button && a.openAttempts == 0 &&
                            button.isClickable && button.hasOnClickListeners()) {
                            a.clickedNativeButton = WeakReference(button)
                            a.openAttempts++
                            a.lastOpenAt = now
                            status("已匹配目标红包及图片开按钮，调用 QQ 原生领取监听，等待到账回查")
                            button.performClick()
                        }
                    }
                }
            } else if (a.openAttempts < 3 && now - a.lastOpenAt >= 500) {
                val anchor = nodes.firstOrNull { view ->
                    view.isEnabled && viewLabels(view).any(RedPacketRules::openLabel)
                }
                if (anchor != null) {
                    a.lastOpenAt = now
                    a.openAttempts++
                    status("已识别领取按钮，尝试拆开（${a.openAttempts}/3）")
                    tapView(openTarget(anchor, root), anchor)
                } else if (!a.buttonLogged) {
                    a.buttonLogged = true
                    status("已进入红包页，但未识别到开/领取按钮，需要截图和控件适配")
                    LogUtils.e(TAG, "红包领取页未识别到拆开按钮：" + nodes.filter { it.isClickable || it.hasOnClickListeners() }
                        .take(24).joinToString { "${it.javaClass.name}#${resourceName(it)}" })
                }
            }
        }
        if (root == null && !a.windowLogged && now >= a.deadline - 19_000) {
            a.windowLogged = true
            val page = (a.resumedActivity?.get() ?: QQCurrentEnv.getActivity())?.javaClass?.name ?: "未捕获领取 Activity"
            status(when {
                controller != null -> "已捕获红包 Fragment，等待目标红包和图片按钮就绪"
                a.bubbleUpConsumed == false -> "抬起事件返回未消费，仍未匹配领取窗口：$page"
                else -> "红包卡片短按已发送，但未匹配领取窗口：$page"
            })
        }
        if (!a.queryPending && now - a.queryStarted >= 750) query(a)
        if (active === a) {
            handler.removeCallbacks(pollTask)
            handler.postDelayed(pollTask, if (a.openAttempts == 0) 40 else 100)
        }
    }

    private fun receivingRoot(a: Attempt): View? {
        for (dialog in a.dialogs.mapNotNull { it.get() }.asReversed()) {
            val root = dialog.window?.decorView ?: continue
            if (!dialog.isShowing || !root.hasWindowFocus() || !receivingPage(root, walletClass(dialog.javaClass.name))) continue
            a.walletDialog = WeakReference(dialog)
            return root
        }
        val activity = (a.resumedActivity?.get() ?: QQCurrentEnv.getActivity())
            ?.takeUnless { it.isFinishing || it.isDestroyed || it === a.sourceActivity?.get() } ?: return null
        // 其他聊天也可能同时出现“红包”和“领取”，不以普通 Activity 全页文字授权点击或关闭。
        if (!walletClass(activity.javaClass.name)) return null
        val root = activity.window?.decorView ?: return null
        if (!root.hasWindowFocus() || !receivingPage(root, true)) return null
        a.walletActivity = WeakReference(activity)
        return root
    }

    private fun receivingPage(root: View, wallet: Boolean): Boolean {
        val labels = views(root).flatMap(::viewLabels)
        return RedPacketRules.receivingPage(labels, wallet)
    }

    private fun viewLabels(view: View): List<String> = listOfNotNull(
        (view as? TextView)?.text?.toString(), view.contentDescription?.toString()
    ).map { it.trim() }.filter { it.isNotEmpty() }

    private fun openTarget(anchor: View, root: View): View {
        var current = anchor
        repeat(4) {
            if (current.isEnabled && (current.isClickable || current.hasOnClickListeners())) return current
            val parent = current.parent as? View ?: return anchor
            if (parent === root || !parent.isEnabled || !parent.isShown) return anchor
            current = parent
        }
        return anchor
    }

    private fun resourceName(view: View): String = runCatching {
        view.resources.getResourceEntryName(view.id)
    }.getOrDefault("unknown")

    private fun query(a: Attempt) {
        val service = MsgTool.getMsgServiceViaReflection() ?: return
        val method = ReflectUtils.findMethod(service.javaClass, "getMsgsByMsgId", 3) ?: return
        val contact = contact(a.record) ?: return
        a.queryPending = true
        a.queryStarted = SystemClock.uptimeMillis()
        try {
            method.invoke(service, contact, arrayListOf(a.record.msgId), IMsgOperateCallback { code, _, records ->
                handler.post {
                    if (active !== a) return@post
                    a.queryPending = false
                    if (!allowed(a.record, a.kind) || a.account != QQCurrentEnv.getCurrentUin()) { finish(a, null); return@post }
                    if (code != 0) return@post
                    val w = records?.firstOrNull { it.msgId == a.record.msgId }?.let(::wallet) ?: return@post
                    if (w.billNo != a.bill || !RedPacketRules.confirmed(w.grabbedAmount, w.grapUin, a.account.toLongOrNull() ?: 0)) return@post
                    status("已回查确认本人领取成功")
                    finish(a, null)
                    sendReply(a)
                }
            })
        } catch (_: Throwable) {
            a.queryPending = false
            finish(a, "当前 QQ 的红包领取结果查询接口不可用")
        }
    }

    private fun finish(a: Attempt, message: String?) {
        if (active !== a) return
        active = null
        a.apiFlow?.cancel()
        a.apiFlow = null
        a.releaseTouch?.let { handler.removeCallbacks(it) }
        a.releaseTouch = null
        val cancelTouch = a.cancelTouch
        a.cancelTouch = null
        runCatching { cancelTouch?.invoke() }
        handler.removeCallbacks(pollTask)
        runCatching { a.walletDialog?.get()?.takeIf { it.isShowing }?.dismiss() }
        runCatching { a.walletActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }?.finish() }
        if (message != null) failure(message)
        handler.postDelayed(drainTask, 500)
    }

    private fun status(message: String) {
        ModuleConfig.putString(STATUS, message)
        val safeMessage = message.replace(Regex("\\b\\d{5,20}\\b"), "[数字已隐藏]")
            .replace(Regex("(?i)(authkey|token|authorization|cookie)(\\s*[:=]\\s*)[^\\s,;]+"), "[凭据已隐藏]")
            .take(240)
        val history = ModuleConfig.getString(HISTORY, "").lineSequence().filter { it.isNotBlank() }
            .toList().takeLast(99) + "${System.currentTimeMillis()}\t$safeMessage"
        ModuleConfig.putString(HISTORY, history.joinToString("\n").takeLast(12_000))
    }

    @JvmStatic fun exportHistory(): String = ModuleConfig.getString(HISTORY, "无领取日志记录")

    private fun failure(message: String) {
        status(message)
        val now = SystemClock.uptimeMillis()
        if (!ModuleConfig.getBoolean(FAILURE, true) || now - failureToastAt < 3000) return
        failureToastAt = now
        Toasts.toast("自动抢红包：$message")
    }

    private fun contact(record: MsgRecord): Contact? = record.peerUid?.takeIf { it.isNotBlank() }
        ?.let { Contact(record.chatType, it, "") } ?: MsgTool.makeContact(peer(record), record.chatType)

    private fun wallet(record: MsgRecord): WalletElement? = record.elements?.firstNotNullOfOrNull { it.walletElement }

    private fun walletClass(name: String): Boolean = name.lowercase().let {
        it.contains(".qwallet.hb.") || it.contains("qwallethb") || it.contains("redpacket") || it.contains("redbag")
    }

    private fun activityOf(context: Context): Activity? {
        var current = context
        repeat(10) {
            if (current is Activity) return current as Activity
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }

    private fun views(root: View): List<View> {
        val result = ArrayList<View>()
        fun visit(view: View, depth: Int) {
            if (depth > 12 || result.size >= 256 || !view.isShown) return
            result.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
        }
        visit(root, 0)
        return result
    }

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            val message = "红包处理异常（${error.javaClass.simpleName}），已停止本次领取"
            val attempt = active
            if (attempt != null) finish(attempt, message) else failure(message)
        }
    }
}
