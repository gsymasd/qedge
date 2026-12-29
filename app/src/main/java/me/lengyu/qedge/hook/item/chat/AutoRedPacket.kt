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
    desc = "普通红包、专属红包、自动跳转聊天、后台尝试拉起、延迟、回复和黑名单")
object AutoRedPacket : BaseSwitchHookItem() {
    const val ENABLE = "red_packet_enable"
    const val AUTO_JUMP = "red_packet_auto_jump"
    const val BACKGROUND_JUMP = "red_packet_background_jump"
    const val NORMAL = "red_packet_normal"
    const val EXCLUSIVE = "red_packet_exclusive"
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
    private var settingsGeneration = 0L

    private class Attempt(
        val key: String, val account: String, val record: MsgRecord, val bill: String,
        var kind: RedPacketRules.Kind, val readyAt: Long,
        var root: WeakReference<ViewGroup>? = null, var vb: WeakReference<Any>? = null
    ) {
        var waitingForChat = false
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
        var walletActivity: WeakReference<Activity>? = null
        var walletDialog: WeakReference<Dialog>? = null
    }

    @JvmStatic fun enabled(): Boolean = ModuleConfig.getBoolean(ENABLE, false)

    @JvmStatic fun settingsChanged() {
        handler.post {
            settingsGeneration++
            enabledBefore = enabled()
            if (enabledBefore && unavailable) failure("当前 QQ 版本未找到红包聊天气泡入口")
            sinceSeconds = System.currentTimeMillis() / 1000 + 1
            pending.clear()
            active?.let { finish(it, null) }
        }
    }

    override fun onInit(): Boolean = HostInfo.isQQ

    override fun onHook() {
        val method = ReflectUtils.hostClassLoader?.let(RepeatMsg::getBubbleBindMethod)
        if (method == null) {
            unavailable = true
            LogUtils.e(TAG, "当前 QQ 未找到红包聊天气泡绑定入口")
            if (enabled()) failure("当前 QQ 版本未找到红包聊天气泡入口")
            return
        }
        sinceSeconds = System.currentTimeMillis() / 1000 + 1
        enabledBefore = enabled()
        OnReceiveMsg.registerListener { message ->
            val record = message as? MsgRecord ?: return@registerListener
            if (record.elements?.any { it.walletElement != null } != true) return@registerListener
            val account = QQCurrentEnv.getCurrentUin().orEmpty()
            handler.post { safe {
                if (account.isNotBlank() && account == QQCurrentEnv.getCurrentUin()) receive(record)
            } }
        }
        method.hookAfter(this) { param ->
            val vb = param.thisObject ?: return@hookAfter
            handler.post { safe { bind(vb) } }
        }
        Instrumentation::class.java.getDeclaredMethod("callActivityOnResume", Activity::class.java).hookAfter(this) { param ->
            val activity = param.args[0] as Activity
            val a = active ?: return@hookAfter
            if (SystemClock.uptimeMillis() < a.deadline) a.resumedActivity = WeakReference(activity)
        }
        Dialog::class.java.getDeclaredMethod("show").hookAfter(this) { param ->
            val dialog = param.thisObject as Dialog
            val a = active ?: return@hookAfter
            val owner = dialog.ownerActivity ?: activityOf(dialog.context)
            if (!a.waitingForChat && SystemClock.uptimeMillis() < a.deadline && (walletClass(dialog.javaClass.name) ||
                    owner != null && (owner === a.sourceActivity?.get() || owner === a.resumedActivity?.get()))) {
                a.dialogs.removeAll { it.get()?.isShowing != true }
                if (a.dialogs.size < 8 && a.dialogs.none { it.get() === dialog }) a.dialogs.add(WeakReference(dialog))
            }
        }
    }

    private fun packetKey(account: String, record: MsgRecord, wallet: WalletElement): String =
        "$account:${record.chatType}:${record.peerUid}:${wallet.billNo}"

    private fun eligible(record: MsgRecord, wallet: WalletElement, account: String): Boolean {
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
        val labels = ArrayList<String>()
        listOf(wallet.receiver, wallet.sender).forEach { aio ->
            if (aio != null) labels.addAll(listOfNotNull(aio.title, aio.subTitle, aio.content, aio.notice))
        }
        if (root != null) views(root).filterIsInstance<TextView>().forEach { labels.add(it.text.toString()) }
        return RedPacketRules.kind(labels)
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
            existing.kind = kind(wallet, root)
            if (!allowed(record, existing.kind)) {
                pending.remove(existing)
                if (active === existing) finish(existing, null)
                return
            }
            existing.root = WeakReference(root)
            existing.vb = WeakReference(vb)
            return
        }
        if (!root.isShown || !root.isAttachedToWindow || !root.hasWindowFocus()) return
        if (ledger.contains(key) || !eligible(record, wallet, account)) return
        enqueue(account, record, wallet, kind(wallet, root), root, vb)
    }

    private fun receive(record: MsgRecord) {
        if (!ModuleConfig.getBoolean(AUTO_JUMP, false) && !ModuleConfig.getBoolean(BACKGROUND_JUMP, false)) return
        val account = QQCurrentEnv.getCurrentUin().orEmpty()
        val wallet = wallet(record) ?: return
        if (!eligible(record, wallet, account)) return
        val key = packetKey(account, record, wallet)
        if (ledger.contains(key)) return
        val generation = settingsGeneration
        // 留出当前帧，让已显示的聊天气泡先绑定，避免不必要地重开当前会话。
        handler.postDelayed({ safe {
            if (generation == settingsGeneration && !ledger.contains(key) && eligible(record, wallet, account) &&
                account == QQCurrentEnv.getCurrentUin()) {
                enqueue(account, record, wallet, kind(wallet))
            }
        } }, 250)
    }

    private fun enqueue(account: String, record: MsgRecord, wallet: WalletElement, kind: RedPacketRules.Kind,
                        root: ViewGroup? = null, vb: Any? = null) {
        if (!allowed(record, kind) || pending.size >= 32) return
        if (!ledger.add(packetKey(account, record, wallet), SystemClock.uptimeMillis())) return
        pending.add(Attempt(packetKey(account, record, wallet), account, record, wallet.billNo, kind,
            SystemClock.uptimeMillis() + ModuleConfig.getInt(DELAY, 0).coerceIn(0, RedPacketRules.MAX_DELAY_MS),
            root?.let { WeakReference(it) }, vb?.let { WeakReference(it) }))
        drain()
    }

    private fun allowed(record: MsgRecord, kind: RedPacketRules.Kind): Boolean = enabled() && isEnable() &&
        RedPacketRules.allowed(kind, ModuleConfig.getBoolean(NORMAL, true), ModuleConfig.getBoolean(EXCLUSIVE, true),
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
        if (context == null || deviceLocked(context)) { finish(a, "屏幕关闭或已锁定，已取消自动领取"); return }
        val root = currentRoot(a)
        if (root != null) {
            openPacket(a, root)
        } else {
            jumpToChat(a, context)
        }
    }

    private fun currentRoot(a: Attempt): ViewGroup? {
        val root = a.root?.get() ?: return null
        val record = a.vb?.get()?.let(RepeatMsg::boundRecord) ?: return null
        return root.takeIf { bindings[it] == a.key && record.msgId == a.record.msgId &&
            wallet(record)?.billNo == a.bill && it.isShown && it.isAttachedToWindow && it.hasWindowFocus() }
    }

    private fun foregroundActivity(): Activity? = QQCurrentEnv.getActivity()?.takeUnless {
        it.isFinishing || it.isDestroyed || it.packageName != HostInfo.packageName ||
            it.window?.decorView?.hasWindowFocus() != true
    }

    private fun deviceLocked(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return true
        return !power.isInteractive || keyguard.isKeyguardLocked
    }

    private fun jumpToChat(a: Attempt, context: Context) {
        val activity = foregroundActivity()
        if (!RedPacketRules.mayJump(activity != null, ModuleConfig.getBoolean(AUTO_JUMP, false),
                ModuleConfig.getBoolean(BACKGROUND_JUMP, false), deviceLocked(context))) {
            finish(a, "未开启当前运行状态下的自动跳转，已取消领取")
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
        a.waitingForChat = true
        a.chatDeadline = SystemClock.uptimeMillis() + 10_000
        a.deadline = a.chatDeadline
        try {
            (activity ?: context).startActivity(intent)
            handler.postDelayed(pollTask, 350)
        } catch (_: Throwable) {
            finish(a, "系统或当前 QQ 拒绝打开聊天，请检查后台弹窗权限")
        }
    }

    private fun openPacket(a: Attempt, root: ViewGroup) {
        val bubble = views(root).firstOrNull { it.javaClass.simpleName.contains("BubbleLayoutCompatPress") }
        if (bubble == null) { finish(a, "当前 QQ 未找到红包气泡控件"); return }
        a.waitingForChat = false
        a.deadline = SystemClock.uptimeMillis() + 20_000
        a.resumedActivity = null
        a.sourceActivity = activityOf(root.context)?.let { WeakReference(it) }
        if (!tapBubble(bubble)) { finish(a, "当前 QQ 红包气泡未响应短按，需核对 QQ 版本"); return }
        handler.postDelayed(pollTask, 350)
    }

    private fun tapBubble(bubble: View): Boolean {
        if (!bubble.isEnabled || !bubble.isAttachedToWindow || !bubble.hasWindowFocus()) return false
        val visible = Rect()
        if (!bubble.getGlobalVisibleRect(visible) || visible.isEmpty) return false
        val label = views(bubble).filterIsInstance<TextView>().firstOrNull {
            it.text.toString().trim() in setOf("QQ红包", "QQ 红包", "普通红包", "拼手气红包", "专属红包")
        }
        return tapView(bubble, label)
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
        val context = HostInfo.getHostContext()
        if (context == null || deviceLocked(context)) { finish(a, "屏幕关闭或已锁定，已停止自动领取"); return }
        if (a.waitingForChat) {
            val root = currentRoot(a)
            if (root != null) { openPacket(a, root); return }
            if (now >= a.chatDeadline) { finish(a, "未显示目标红包，可能被系统阻止后台拉起或 QQ 跳转不兼容"); return }
            handler.postDelayed(pollTask, 350)
            return
        }
        if (now >= a.deadline) { finish(a, "未确认领取成功，可能已领完、无专属资格或当前 QQ 版本尚未适配"); return }
        val root = receivingRoot(a)
        if (root != null && root.hasWindowFocus()) {
            val nodes = views(root)
            val error = nodes.filterIsInstance<TextView>().map { it.text.toString() }.firstOrNull { text ->
                listOf("手慢了", "已被领完", "红包已过期", "不是发给你的", "不是你的专属", "领取失败").any(text::contains)
            }
            if (error != null) { finish(a, error.take(100)); return }
            if (a.openAttempts < 3 && now - a.lastOpenAt >= 1500) {
                val anchor = nodes.firstOrNull { view ->
                    view.isEnabled && viewLabels(view).any(RedPacketRules::openLabel)
                }
                if (anchor != null) {
                    a.lastOpenAt = now
                    a.openAttempts++
                    tapView(openTarget(anchor, root), anchor)
                } else if (!a.buttonLogged) {
                    a.buttonLogged = true
                    LogUtils.e(TAG, "红包领取页未识别到拆开按钮：" + nodes.filter { it.isClickable || it.hasOnClickListeners() }
                        .take(24).joinToString { "${it.javaClass.name}#${resourceName(it)}" })
                }
            }
        }
        if (!a.queryPending && now - a.queryStarted >= 750) query(a)
        handler.postDelayed(pollTask, 350)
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
                    finish(a, null)
                    if (ModuleConfig.getBoolean(REPLY_ENABLE, false)) {
                        val text = ModuleConfig.getString(REPLY, "").trim()
                        if (text.isNotEmpty()) runCatching { MsgTool.sendMsg(contact, text) }
                            .onFailure { failure("红包已领取，自动回复发送失败") }
                    }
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
        handler.removeCallbacks(pollTask)
        runCatching { a.walletDialog?.get()?.takeIf { it.isShowing }?.dismiss() }
        runCatching { a.walletActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }?.finish() }
        if (message != null) failure(message)
        handler.postDelayed(drainTask, 500)
    }

    private fun failure(message: String) {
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
        try { block() } catch (_: Throwable) { active?.let { finish(it, "红包处理失败，已停止本次领取") } }
    }
}
