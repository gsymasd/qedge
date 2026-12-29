package me.lengyu.qedge.hook.item.chat

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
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
    desc = "前台聊天页普通红包、专属红包，延迟、失败提示、领取成功自动回复、群组和发送人黑名单")
object AutoRedPacket : BaseSwitchHookItem() {
    const val ENABLE = "red_packet_enable"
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

    private class Attempt(
        val key: String, val account: String, val record: MsgRecord, val bill: String,
        val kind: RedPacketRules.Kind, val root: WeakReference<ViewGroup>,
        val vb: WeakReference<Any>, val readyAt: Long
    ) {
        var deadline = 0L
        var queryPending = false
        var queryStarted = 0L
        var openClicked = false
        var walletActivity: WeakReference<Activity>? = null
        var walletDialog: WeakReference<Dialog>? = null
    }

    @JvmStatic fun enabled(): Boolean = ModuleConfig.getBoolean(ENABLE, false)

    @JvmStatic fun settingsChanged() {
        handler.post {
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
        method.hookAfter(this) { param ->
            val vb = param.thisObject ?: return@hookAfter
            handler.post { safe { bind(vb) } }
        }
        Activity::class.java.getDeclaredMethod("onResume").hookAfter(this) { param ->
            val activity = param.thisObject as Activity
            val a = active ?: return@hookAfter
            if (walletClass(activity.javaClass.name) && SystemClock.uptimeMillis() < a.deadline && a.walletActivity?.get() == null) {
                a.walletActivity = WeakReference(activity)
            }
        }
        Dialog::class.java.getDeclaredMethod("show").hookAfter(this) { param ->
            val dialog = param.thisObject as Dialog
            val a = active ?: return@hookAfter
            if (a.walletDialog?.get() == null && (walletClass(dialog.javaClass.name) ||
                    activityOf(dialog.context) === a.walletActivity?.get() && a.walletActivity?.get() != null)) {
                a.walletDialog = WeakReference(dialog)
            }
        }
    }

    private fun bind(vb: Any) {
        val root = RepeatMsg.boundRoot(vb) ?: return
        val record = RepeatMsg.boundRecord(vb) ?: return
        val account = QQCurrentEnv.getCurrentUin().orEmpty()
        val wallet = wallet(record) ?: run { bindings.remove(root); return }
        val key = "$account:${record.chatType}:${record.peerUid}:${wallet.billNo}"
        bindings[root] = key
        val isOn = enabled()
        if (isOn && !enabledBefore) sinceSeconds = System.currentTimeMillis() / 1000 + 1
        enabledBefore = isOn
        if (!isOn || !isEnable() || account.isBlank() || ledger.contains(key)) return
        if (!RedPacketRules.fresh(record.msgTime, sinceSeconds, System.currentTimeMillis() / 1000)) return
        if (record.senderUin.toString() == account || record.senderUid == QQCurrentEnv.getCurrentUid()) return
        if (wallet.billNo.isNullOrBlank() || wallet.grabbedAmount > 0 || wallet.grapUin?.contains(account.toLongOrNull()) == true) return
        val labels = ArrayList<String>()
        listOf(wallet.receiver, wallet.sender).forEach { aio ->
            if (aio != null) labels.addAll(listOfNotNull(aio.title, aio.subTitle, aio.content, aio.notice))
        }
        views(root).filterIsInstance<TextView>().forEach { labels.add(it.text.toString()) }
        val kind = RedPacketRules.kind(labels)
        if (!allowed(record, kind) || pending.size >= 32) return
        if (!ledger.add(key, SystemClock.uptimeMillis())) return
        pending.add(Attempt(key, account, record, wallet.billNo, kind, WeakReference(root), WeakReference(vb),
            SystemClock.uptimeMillis() + ModuleConfig.getInt(DELAY, 0).coerceIn(0, RedPacketRules.MAX_DELAY_MS)))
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
        pending.removeAll { !allowed(it.record, it.kind) || it.account != QQCurrentEnv.getCurrentUin() || it.root.get() == null }
        val a = pending.minByOrNull { it.readyAt } ?: return
        if (now < a.readyAt) { handler.postDelayed(drainTask, a.readyAt - now); return }
        pending.remove(a)
        val root = a.root.get()
        val record = a.vb.get()?.let(RepeatMsg::boundRecord)
        if (root == null || bindings[root] != a.key || record?.msgId != a.record.msgId ||
            wallet(record)?.billNo != a.bill || !root.isShown || !root.hasWindowFocus()) {
            failure("红包已离开当前聊天页，已取消领取")
            drain()
            return
        }
        val bubble = views(root).firstOrNull { it.javaClass.simpleName.contains("BubbleLayoutCompatPress") }
        if (bubble == null) { failure("当前 QQ 未找到红包气泡控件"); drain(); return }
        active = a
        a.deadline = now + 20_000
        if (!tapBubble(bubble)) { finish(a, "当前 QQ 红包气泡未响应短按，需核对 QQ 版本"); return }
        handler.postDelayed(pollTask, 350)
    }

    private fun tapBubble(bubble: View): Boolean {
        if (!bubble.isEnabled || !bubble.isAttachedToWindow || !bubble.hasWindowFocus()) return false
        val visible = Rect()
        if (!bubble.getGlobalVisibleRect(visible) || visible.isEmpty) return false
        if (bubble.hasOnClickListeners() && bubble.performClick()) return true
        val label = views(bubble).filterIsInstance<TextView>().firstOrNull {
            it.text.toString().trim() in setOf("QQ红包", "QQ 红包", "普通红包", "拼手气红包", "专属红包")
        }
        val labelRect = Rect()
        if (label != null && label.getGlobalVisibleRect(labelRect)) {
            if (!visible.intersect(labelRect)) return false
        }
        val location = IntArray(2)
        bubble.getLocationOnScreen(location)
        val x = visible.exactCenterX()
        val y = visible.exactCenterY()
        val downTime = SystemClock.uptimeMillis()
        fun dispatch(action: Int): Boolean {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            event.offsetLocation(-location[0].toFloat(), -location[1].toFloat())
            return try { bubble.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        // QQ 可在触摸分发中处理气泡手势，此时外层不一定带 OnClickListener。
        return try {
            if (dispatch(MotionEvent.ACTION_DOWN)) {
                dispatch(MotionEvent.ACTION_UP)
            } else {
                dispatch(MotionEvent.ACTION_CANCEL)
                LogUtils.e(TAG, "红包气泡未消费触摸：${bubble.javaClass.name}, clickable=${bubble.isClickable}")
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
        if (now >= a.deadline) { finish(a, "未确认领取成功，可能已领完、无专属资格或当前 QQ 版本尚未适配"); return }
        val activity = a.walletActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        val dialog = a.walletDialog?.get()?.takeIf { it.isShowing }
        val root = dialog?.window?.decorView ?: activity?.window?.decorView
        if (root != null && root.hasWindowFocus() && !a.openClicked) {
            val nodes = views(root)
            val error = nodes.filterIsInstance<TextView>().map { it.text.toString() }.firstOrNull { text ->
                listOf("手慢了", "已被领完", "红包已过期", "不是发给你的", "不是你的专属", "领取失败").any(text::contains)
            }
            if (error != null) { finish(a, error.take(100)); return }
            val button = nodes.firstOrNull {
                (it.contentDescription?.toString()?.trim()?.takeIf(String::isNotEmpty) ?: (it as? TextView)?.text?.toString()?.trim()) in setOf("开", "拆红包", "领取红包") &&
                    it.isClickable && it.isEnabled && it.isShown
            }
            if (button != null) a.openClicked = button.performClick()
        }
        if (!a.queryPending && now - a.queryStarted >= 750) query(a)
        handler.postDelayed(pollTask, 350)
    }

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
