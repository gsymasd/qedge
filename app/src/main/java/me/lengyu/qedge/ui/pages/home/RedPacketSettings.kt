package me.lengyu.qedge.ui.pages.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.lengyu.qedge.hook.item.chat.AutoRedPacket
import me.lengyu.qedge.hook.item.chat.RedPacketRules
import me.lengyu.qedge.ui.components.dialogs.GlassDialog
import me.lengyu.qedge.ui.components.dialogs.glassDialogSurface
import me.lengyu.qedge.ui.core.theme.QEdgeTheme
import me.lengyu.qedge.utils.ModuleConfig
import android.content.Intent

@Composable
internal fun RedPacketSettings() {
    var enabled by remember { mutableStateOf(AutoRedPacket.enabled()) }
    var show by remember { mutableStateOf(false) }
    SettingSwitchItem(
        title = HomeRowText.AUTO_RED_PACKET,
        subtitle = "普通与拼手气红包；专属、任务红包不参与，点击设置",
        checked = enabled,
        onCheckedChange = {
            enabled = it
            ModuleConfig.putBoolean(AutoRedPacket.ENABLE, it)
            AutoRedPacket.settingsChanged()
        },
        onClick = { show = true }
    )
    if (show) CompositionLocalProvider(LocalHomeSearchQuery provides "") {
        RedPacketDialog { show = false }
    }
}

@Composable
private fun RedPacketDialog(onDismiss: () -> Unit) {
    val colors = QEdgeTheme.colors
    val context = LocalContext.current
    var apiReceive by remember { mutableStateOf(ModuleConfig.getBoolean(AutoRedPacket.API_RECEIVE, false)) }
    var autoJump by remember { mutableStateOf(ModuleConfig.getBoolean(AutoRedPacket.AUTO_JUMP, false)) }
    var backgroundJump by remember { mutableStateOf(ModuleConfig.getBoolean(AutoRedPacket.BACKGROUND_JUMP, false)) }
    var normal by remember { mutableStateOf(ModuleConfig.getBoolean(AutoRedPacket.NORMAL, true)) }
    var failure by remember { mutableStateOf(ModuleConfig.getBoolean(AutoRedPacket.FAILURE, true)) }
    var replyEnabled by remember { mutableStateOf(ModuleConfig.getBoolean(AutoRedPacket.REPLY_ENABLE, false)) }
    var delay by remember { mutableStateOf(ModuleConfig.getInt(AutoRedPacket.DELAY, 0).toString()) }
    var reply by remember { mutableStateOf(ModuleConfig.getString(AutoRedPacket.REPLY, "")) }
    var groups by remember { mutableStateOf(ModuleConfig.getString(AutoRedPacket.GROUPS, "")) }
    var senders by remember { mutableStateOf(ModuleConfig.getString(AutoRedPacket.SENDERS, "")) }
    var error by remember { mutableStateOf("") }
    var lastStatus by remember { mutableStateOf(ModuleConfig.getString(AutoRedPacket.STATUS, "尚无记录，请在重启 QQ 后测试新红包")) }
    GlassDialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().glassDialogSurface(RoundedCornerShape(20.dp))
                .heightIn(max = 600.dp).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("自动抢红包设置", fontSize = 18.sp, color = colors.textPrimary)
            Text("最近处理状态：$lastStatus", fontSize = 12.sp, color = colors.textSecondary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { lastStatus = ModuleConfig.getString(AutoRedPacket.STATUS, "尚无记录") }) {
                    Text("刷新处理状态")
                }
                TextButton(onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "QEdge 红包领取日志")
                        putExtra(Intent.EXTRA_TEXT, AutoRedPacket.exportHistory())
                    }
                    context.startActivity(Intent.createChooser(intent, "导出红包领取日志"))
                }) { Text("导出领取日志") }
            }
            Text("仅处理功能开启后收到的普通红包与拼手气红包；界面模式的跳转行为由下方开关控制。专属红包不通过接口领取，也不自动跳转；不处理口令、语音等任务红包。领取结果未确认时不回复。实名验证、协议确认等需手动处理。",
                fontSize = 12.sp, color = colors.textSecondary)
            SettingSwitchItem("QQ接口领取", subtitle = "接口模式不点红包、不跳聊天；按QQ钱包接口签名检测兼容性，升级后可能需要适配",
                checked = apiReceive, onCheckedChange = { apiReceive = it })
            SettingSwitchItem("前台自动跳转", subtitle = if (apiReceive) "仅用于界面模式；QQ 在前台时，收到新红包自动切换到对应会话" else "QQ 在前台时，收到新红包自动切换到对应会话",
                checked = autoJump, onCheckedChange = { autoJump = it })
            SettingSwitchItem("后台尝试拉起", subtitle = if (apiReceive) "仅用于界面模式；QQ 在后台时，收到新红包尝试拉起并切换会话；受系统限制，锁屏或 QQ 被结束时不保证成功" else "QQ 在后台时，收到新红包尝试拉起并切换会话；受系统限制，锁屏或 QQ 被结束时不保证成功",
                checked = backgroundJump, onCheckedChange = { backgroundJump = it })
            SettingSwitchItem("普通红包／拼手气红包", checked = normal, onCheckedChange = { normal = it })
            SettingSwitchItem("失败提示", checked = failure, onCheckedChange = { failure = it })
            OutlinedTextField(delay, { delay = it }, label = { Text("延迟（毫秒，0～60000）") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            SettingSwitchItem("领取成功自动回复", checked = replyEnabled, onCheckedChange = { replyEnabled = it })
            OutlinedTextField(reply, { reply = it }, label = { Text("回复内容") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(groups, { groups = it }, label = { Text("群组黑名单（群号）") },
                supportingText = { Text("每行一个或用逗号分隔；名单内的群不抢") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(senders, { senders = it }, label = { Text("发送人黑名单（QQ号）") },
                supportingText = { Text("名单内的人发出的红包不抢，群聊与私聊均生效") }, modifier = Modifier.fillMaxWidth())
            if (error.isNotEmpty()) Text(error, color = colors.textPrimary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(onClick = {
                    val milliseconds = RedPacketRules.delay(delay.trim())
                    when {
                        milliseconds == null -> error = "延迟须为 0～60000 的整数毫秒"
                        !RedPacketRules.validIds(groups) || !RedPacketRules.validIds(senders) -> error = "名单须填写有效的群号或 QQ 号（5～20 位数字）"
                        replyEnabled && reply.isBlank() -> error = "请填写自动回复内容，或关闭自动回复"
                        reply.length > 500 -> error = "自动回复内容限 500 字"
                        else -> {
                            ModuleConfig.putInt(AutoRedPacket.DELAY, milliseconds)
                            ModuleConfig.putBoolean(AutoRedPacket.API_RECEIVE, apiReceive)
                            ModuleConfig.putBoolean(AutoRedPacket.AUTO_JUMP, autoJump)
                            ModuleConfig.putBoolean(AutoRedPacket.BACKGROUND_JUMP, backgroundJump)
                            ModuleConfig.putBoolean(AutoRedPacket.NORMAL, normal)
                            ModuleConfig.putBoolean(AutoRedPacket.FAILURE, failure)
                            ModuleConfig.putBoolean(AutoRedPacket.REPLY_ENABLE, replyEnabled)
                            ModuleConfig.putString(AutoRedPacket.REPLY, reply.trim())
                            ModuleConfig.putString(AutoRedPacket.GROUPS, RedPacketRules.ids(groups).joinToString("\n"))
                            ModuleConfig.putString(AutoRedPacket.SENDERS, RedPacketRules.ids(senders).joinToString("\n"))
                            AutoRedPacket.settingsChanged()
                            onDismiss()
                        }
                    }
                }) { Text("保存") }
            }
        }
    }
}
