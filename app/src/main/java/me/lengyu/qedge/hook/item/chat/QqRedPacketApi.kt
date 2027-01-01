package me.lengyu.qedge.hook.item.chat

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernel.nativeinterface.WalletElement
import me.lengyu.qedge.utils.HostInfo
import me.lengyu.qedge.utils.ReflectUtils
import me.lengyu.qedge.utils.qq.QQCurrentEnv
import org.json.JSONObject
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.Executors

internal object QqRedPacketApi {
    private val responseExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "QEdge-RedPacket-Response").apply { isDaemon = true }
    }

    private const val PREFIX = "com.tencent.trpcprotocol.qqhb.access.mobile_hb_cgi.MobileHbCgiPB$"

    internal enum class InitStage(val code: String, val description: String) {
        CHAT_TYPE("A02", "会话类型未适配"),
        PACKET_TYPE("A03", "红包类型未适配"),
        CLASS_LOADER("A04", "QQ 类加载器不可用"),
        MESSAGE_MODEL("A05", "QQ 消息适配器构造失败"),
        MESSAGE_MAPPER("A06", "QQ 消息映射方法签名或调用不匹配"),
        PACKET_IDENTITY("A07", "红包编号、消息认证字段或发送人映射不一致"),
        GROUP_CONTEXT("A08", "红包会话标识为空"),
        DISPLAY_NAME("A09", "QQ 映射的显示名称为空"),
        MESSAGE_AUTH("A10", "红包消息认证字段为空"),
        CHANNEL("A11", "红包通道映射不一致"),
        GROUP_TYPE("A12", "QQ 会话类型映射不一致"),
        PACKET_SCOPE("A13", "活动来源或扩展红包暂不适配接口模式"),
        ACCOUNT("A14", "QQ 当前登录账号已变化或尚未就绪"),
        REQUEST_TYPES("A17", "QQ 预领取请求或响应类型不匹配"),
        CALLBACK("A18", "QQ 预领取回调签名不匹配"),
        GATEWAY_CONFIG("A19", "QQ 钱包请求配置构造签名不匹配"),
        GATEWAY_METHOD("A20", "QQ 钱包网关方法签名不匹配"),
        GATEWAY_INSTANCE("A21", "QQ 钱包网关尚未就绪或获取失败"),
        BACKGROUND_BRIDGE("A22", "QQ 后台钱包入口签名不匹配"),
        REQUEST_FIELDS("A23", "QQ 预领取请求字段赋值不匹配")
    }

    internal class InitializationFailure(val stage: InitStage, cause: Throwable) :
        IllegalArgumentException("QQ 接口初始化失败[${stage.code}]：${stage.description}", cause)

    fun create(context: Context, record: MsgRecord, wallet: WalletElement, account: String,
               mayContinue: () -> Boolean, onResult: (QqRedPacketFlow.Result) -> Unit,
               onStage: (String, Long) -> Unit = { _, _ -> }): QqRedPacketFlow {
        var stage = InitStage.CHAT_TYPE
        try {
            require(HostInfo.isQQ) { "接口模式仅支持 QQ 宿主" }
            stage = InitStage.CHAT_TYPE
            require(record.chatType == 1 || record.chatType == 2) { "接口模式仅适配普通私聊和群聊" }
            stage = InitStage.PACKET_TYPE
            require(RedPacketRules.apiKind(wallet.msgType) == RedPacketRules.Kind.NORMAL &&
                !RedPacketRules.excludedExclusive(wallet.msgType, wallet.redChannel)) { "接口模式仅领取普通和拼手气红包" }
            stage = InitStage.CLASS_LOADER
            val loader = requireNotNull(ReflectUtils.hostClassLoader)
            fun cls(name: String) = loader.loadClass(name)
            val bill = wallet.billNo
            val authkey = wallet.authkey
            val sender = record.senderUin.toString()
            val channel = wallet.redChannel
            val messageType = wallet.msgType
            val msgId = record.msgId
            val peerUid = record.peerUid
            val peerUin = record.peerUin
            val chatType = record.chatType
            fun sameMessage() = record.msgId == msgId && record.peerUid == peerUid && record.peerUin == peerUin &&
                record.chatType == chatType && record.senderUin.toString() == sender && wallet.billNo == bill &&
                wallet.authkey == authkey && wallet.redChannel == channel && wallet.msgType == messageType &&
                !RedPacketRules.excludedExclusive(wallet.msgType, wallet.redChannel)
            stage = InitStage.MESSAGE_MODEL
            val model = cls("mw3.f").getConstructor(MsgRecord::class.java, WalletElement::class.java).newInstance(record, wallet)
            stage = InitStage.MESSAGE_MAPPER
            val messageApi = cls("mw3.b")
            val mapMethod = cls("ow3.a").getDeclaredMethod("a", messageApi).apply {
                require(Modifier.isStatic(modifiers) && returnType == JSONObject::class.java)
            }
            val data = mapMethod.invoke(null, model) as JSONObject
            stage = InitStage.PACKET_IDENTITY
            require(data.optString("listid") == bill && data.optString("authkey") == authkey &&
                data.optString("senderuin") == sender) { "QQ 红包消息映射不匹配" }
            stage = InitStage.GROUP_CONTEXT
            require(data.optString("groupid").isNotBlank())
            stage = InitStage.DISPLAY_NAME
            require(data.optString("name").isNotBlank())
            stage = InitStage.MESSAGE_AUTH
            require(data.optString("authkey").isNotBlank())
            stage = InitStage.CHANNEL
            require(data.optInt("channel", -1) == channel)
            stage = InitStage.GROUP_TYPE
            require(data.optInt("grouptype", -1) == if (record.chatType == 1) 0 else 1) { "QQ 会话类型不匹配" }
            stage = InitStage.PACKET_SCOPE
            require(data.optInt("hb_from", -1) in 0..99 && data.optInt("hb_flag", 0) == 0) { "活动红包暂不使用接口模式" }
            stage = InitStage.ACCOUNT
            require(account.isNotBlank() && account == QQCurrentEnv.getCurrentUin()) { "QQ 登录账号已变化" }
            stage = InitStage.REQUEST_TYPES
            val pb = cls("com.tencent.mobileqq.pb.MessageMicro")
            val reqClass = cls(PREFIX + "HBPreGrabReq")
            val rspClass = cls(PREFIX + "HBPreGrabRsp")
            val authClass = cls(PREFIX + "Auth")
            stage = InitStage.CALLBACK
            val callbackClass = cls("as2.m")
            require(callbackClass.isInterface)
            require(callbackClass.methods.any { it.name == "onSuccess" && it.parameterCount == 1 })
            require(callbackClass.methods.any { it.name == "onFail" && it.parameterCount == 3 })
            stage = InitStage.GATEWAY_CONFIG
            val configClass = cls("com.tencent.mobileqq.qwallet.servlet.a")
            val configConstructor = configClass.getConstructor(String::class.java, Boolean::class.javaPrimitiveType,
                List::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, List::class.java,
                List::class.java, List::class.java)
            stage = InitStage.GATEWAY_METHOD
            val gatewayApi = cls("com.tencent.mobileqq.qwallet.api.IQWalletServletApi")
            val send = gatewayApi.getMethod("sendGatewayRequest", String::class.java, String::class.java,
                pb, pb, configClass, callbackClass)
            stage = InitStage.GATEWAY_INSTANCE
            val gateway = requireNotNull(cls("com.tencent.mobileqq.qroute.QRoute").getMethod("api", Class::class.java).invoke(null, gatewayApi))
            stage = InitStage.BACKGROUND_BRIDGE
            val launch = cls("cooperation.qwallet.plugin.QWalletPayBridge").getMethod("launchBackground", Context::class.java, Bundle::class.java)
            require(Modifier.isStatic(launch.modifiers) && launch.returnType == Boolean::class.javaPrimitiveType)
            stage = InitStage.REQUEST_FIELDS
            val request = reqClass.getConstructor().newInstance()
            fun setPb(target: Any, field: String, value: Any) {
                val wrapper = requireNotNull(target.javaClass.getField(field).get(target))
                val method = wrapper.javaClass.methods.single { it.name == "set" && it.parameterCount == 1 &&
                    if (value is Int) it.parameterTypes[0] == Int::class.javaPrimitiveType else it.parameterTypes[0] == String::class.java }
                method.invoke(wrapper, value)
            }
            fun getPb(target: Any, field: String): Any {
                val wrapper = requireNotNull(target.javaClass.getField(field).get(target))
                return requireNotNull(wrapper.javaClass.getMethod("get").invoke(wrapper))
            }
            setPb(request, "listid", data.getString("listid"))
            setPb(request, "group_type", data.getInt("grouptype"))
            setPb(request, "groupid", data.getString("groupid"))
            setPb(request, "send_uin", data.getString("senderuin"))
            val auth = authClass.getConstructor().newInstance()
            setPb(auth, "authkey", data.getString("authkey"))
            val authField = requireNotNull(request.javaClass.getField("auth").get(request))
            pb.getMethod("set", pb).invoke(authField, auth)
            val main = Handler(Looper.getMainLooper())
            val transport = object : QqRedPacketFlow.Transport {
                override fun preGrab(callback: (QqRedPacketFlow.PreResult) -> Unit) {
                    check(mayContinue() && account == QQCurrentEnv.getCurrentUin())
                    check(sameMessage())
                    val config = configConstructor.newInstance("trpc.qpay.gateway.Gateway.SsoSecure", true, null,
                        false, false, false, true, null, null, null)
                    val receiver = Proxy.newProxyInstance(loader, arrayOf(callbackClass)) { proxy, method, args ->
                        when (method.name) {
                            "toString" -> "QEdgeRedPacketPreCallback"
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> proxy === args?.getOrNull(0)
                            "onSuccess" -> {
                                val response = args?.getOrNull(0)
                                val callbackReceivedAt = System.nanoTime()
                                onStage("预领取QQ回调到达", 0)
                                responseExecutor.execute {
                                    if (mayContinue()) {
                                        val result = runCatching {
                                            require(rspClass.isInstance(response))
                                            val rsp = requireNotNull(response)
                                            val detail = requireNotNull(rsp.javaClass.getField("send_object").get(rsp))
                                            require(getPb(detail, "listid").toString() == bill &&
                                                (getPb(detail, "channel") as Number).toInt() == channel)
                                            QqRedPacketFlow.PreResult((getPb(rsp, "state") as Number).toInt(), getPb(rsp, "pre_grap_token").toString())
                                        }.getOrDefault(QqRedPacketFlow.PreResult(-1, ""))
                                        onStage("预领取后台解析", (System.nanoTime() - callbackReceivedAt) / 1_000_000L)
                                        main.post { if (mayContinue()) callback(result) }
                                    }
                                }
                                null
                            }
                            "onFail" -> {
                                onStage("预领取QQ失败回调到达", 0)
                                responseExecutor.execute { main.post { if (mayContinue()) callback(QqRedPacketFlow.PreResult(-1, "")) } }
                                null
                            }
                            else -> null
                        }
                    }
                    send.invoke(gateway, "trpc.qqhb.access.MqqHbTrpc", "HBPreGrab", request, rspClass.getConstructor().newInstance(), config, receiver)
                }

                override fun grab(token: String, callback: (QqRedPacketFlow.GrabResult) -> Unit) {
                    check(mayContinue() && account == QQCurrentEnv.getCurrentUin())
                    check(sameMessage())
                    check(wallet.grabbedAmount <= 0 && wallet.grapUin?.contains(account.toLongOrNull()) != true &&
                        wallet.billNo == bill && record.senderUin.toString() == sender)
                    // 协议状态由 QQ 钱包服务读取；主进程的本地偏好值不作为额外拦截条件。
                    val body = JSONObject(data.toString()).put("pre_grap_token", token)
                    val params = Bundle().apply { putString("extra_data", body.toString()); putString("callbackSn", "0") }
                    val receiver = object : ResultReceiver(null) {
                        override fun onReceiveResult(code: Int, result: Bundle?) {
                            if (code == 99998 || code == 99999) return
                            val callbackReceivedAt = System.nanoTime()
                            onStage("最终领取QQ回调到达 code=$code", 0)
                            responseExecutor.execute {
                                if (!mayContinue()) return@execute
                                val parsed = QqRedPacketFlow.GrabResult(code,
                                    result?.getString("state")?.toIntOrNull() ?: -1,
                                    result?.getString("amount")?.toLongOrNull() ?: 0L)
                                onStage("最终领取后台解析", (System.nanoTime() - callbackReceivedAt) / 1_000_000L)
                                main.post { if (mayContinue()) callback(parsed) }
                            }
                        }
                    }
                    val parcel = Parcel.obtain()
                    val remote = try {
                        receiver.writeToParcel(parcel, 0)
                        parcel.setDataPosition(0)
                        ResultReceiver.CREATOR.createFromParcel(parcel)
                    } finally { parcel.recycle() }
                    val bundle = Bundle().apply {
                        putInt("PayInvokerId", 22)
                        putString("_qwallet_payparams_tag", "graphb")
                        putBundle("_qwallet_payparams_data", params)
                        putParcelable("_qwallet_payresult_receiver", remote)
                    }
                    check(launch.invoke(null, context, bundle) == true) { "QQ 后台钱包入口未接受请求" }
                }
            }
            return QqRedPacketFlow(transport, mayContinue, onResult, onStage)
        } catch (error: Throwable) {
            throw InitializationFailure(stage, error)
        }
    }
}
