package me.lengyu.qedge.hook.item.chat

import android.graphics.Rect
import android.view.View
import me.lengyu.qedge.utils.HostInfo

internal object QqRedPacketPage {
    data class Page(val root: View, val button: View, val state: Int)

    fun resolve(controller: Any, bill: String, account: String): Page? {
        return try {
            if (!HostInfo.isQQ || HostInfo.versionCode != 17430L || HostInfo.versionName != "9.5.0") return null
            val billField = when (controller.javaClass.name) {
                "com.tenpay.sdk.activity.GrapHbActivity" -> "mListId"
                "com.tenpay.sdk.activity.GrapSpecifyHBActivity" -> "mListid"
                else -> return null
            }
            fun field(name: String): Any? {
                var type: Class<*>? = controller.javaClass
                while (type != null) {
                    val declared = try {
                        type.getDeclaredField(name)
                    } catch (_: NoSuchFieldException) {
                        type = type.superclass
                        continue
                    }
                    declared.isAccessible = true
                    return declared.get(controller)
                }
                return null
            }
            if (field(billField) != bill || field("mUin") != account) return null
            val root = controller.javaClass.getMethod("getView").invoke(controller) as? View ?: return null
            val button = field("mGrabBtn") as? View ?: return null
            var parent = button
            var depth = 0
            while (parent !== root && depth < 32) {
                parent = parent.parent as? View ?: return null
                depth++
            }
            if (parent !== root || !ready(root) || !ready(button)) return null
            val state = (field("mGrapHBState") as? Number)?.toInt() ?: return null
            Page(root, button, state)
        } catch (_: Throwable) {
            null
        }
    }

    private fun ready(view: View): Boolean {
        if (!view.isShown || !view.isAttachedToWindow || !view.hasWindowFocus() || !view.isEnabled) return false
        val visible = Rect()
        return view.getGlobalVisibleRect(visible) && !visible.isEmpty
    }
}
