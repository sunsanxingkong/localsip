package com.localsip.app

import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

/** Activity-owned UI state. SIP, camera and the web listener survive tab switches. */
internal class HomeUi {
    val call = CallUi()
    var listening by mutableStateOf(false)
    var bluetoothStatus by mutableStateOf("双方先在系统蓝牙中配对，无需 Wi-Fi")
    var ringtone by mutableStateOf("系统默认")
    var vibration by mutableStateOf("标准")
    var status by mutableStateOf("同一 Wi-Fi 下可直接通话")
    var link by mutableStateOf("")
    var guest by mutableStateOf("")
    var devices by mutableStateOf<List<LanDiscovery.Device>>(emptyList())
    var autoAnswer by mutableStateOf(false)
    var history by mutableStateOf("")
    var hotspotInfo by mutableStateOf("")
    var hotspotAction by mutableStateOf("")
    private val blue = Color(0xFF276FF1)
    private val secondary = Color(0xFF626D80)
    private val pageColor = Color(0xFFF5F6FA)

    fun create(host: MainActivity, dialer: View, settings: View) = ComposeView(host).apply {
        id = View.generateViewId()
        setContent {
            MiuixTheme(colors = lightColorScheme(primary = blue, background = pageColor)) {
                var tab by rememberSaveable { mutableIntStateOf(0) }
                if (call.phase == CallUi.Phase.OUTGOING) {
                    call.Waiting(host)
                } else if (call.phase != CallUi.Phase.IDLE) {
                    call.Screen(host)
                    return@MiuixTheme
                }
                Column(Modifier.fillMaxSize().background(pageColor).padding(horizontal = 16.dp)) {
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("LocalSIP", fontSize = 29.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text(if (guest.isEmpty()) "局域网通话" else "网页访客在线",
                            fontSize = 14.sp, color = if (guest.isEmpty()) secondary else Color(0xFF00865E))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("通话", "热点", "拨号", "更多").forEachIndexed { index, label ->
                            Action(label, Modifier.weight(1f), primary = tab == index) { tab = index }
                        }
                    }
                    key(tab) {
                        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                            .padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (tab != 1) Text(status, color = secondary, fontSize = 14.sp,
                                modifier = Modifier.padding(horizontal = 6.dp))
                            when (tab) {
                                0 -> Calls(host)
                                1 -> Hotspot(host)
                                2 -> EmbeddedPanel(dialer)
                                else -> {
                                    Card(Modifier.fillMaxWidth()) {
                                        BasicComponent(title="来电铃声", summary=ringtone,
                                            rightActions={ Text("选择",color=blue) }, onClick={ host.pickRingtone() })
                                        BasicComponent(title="来电振动", summary=vibration,
                                            rightActions={ Text("设置",color=blue) }, onClick={ host.pickVibration() })
                                    }
                                    EmbeddedPanel(settings)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable private fun Calls(host: MainActivity) {
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
            Heading("网页通话")
            Caption(if (guest.isEmpty()) "对方无需安装 App，连上同一网络后用浏览器打开链接。"
                else "已连接 · $guest")
            SelectionContainer { Text(link, color = blue, fontSize = 16.sp) }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action("分享链接", Modifier.weight(1f), guest.isEmpty()) { host.shareWebLink() }
                Action("呼叫访客", Modifier.weight(1f), guest.isNotEmpty(), guest.isNotEmpty()) { host.callWebGuest() }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "附近设备", summary = if (devices.isEmpty()) "同一 Wi-Fi 下打开 LocalSIP" else "${devices.size} 台可呼叫",
                rightActions = { Action("刷新") { host.scanDevices(false) } })
            devices.forEach { device ->
                BasicComponent(title = device.name, summary = "分机 ${device.ext} · ${device.ip}",
                    rightActions = { Text("呼叫", color = blue) }, onClick = { host.dialDevice(device) })
            }
        }
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "蓝牙直连语音", summary = bluetoothStatus,
                rightActions = { Switch(checked = listening, onCheckedChange = { host.toggleListening() }) })
            Row(Modifier.padding(start=14.dp,end=14.dp,bottom=14.dp), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Action("系统配对", Modifier.weight(1f)) { host.openPairing() }
                Action("呼叫已配对手机", Modifier.weight(1.55f), primary=true) { host.pickBluetoothPeer() }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(title = "自动接听", summary = "只接听本机来电，不替对方接听",
                rightActions = { Switch(checked = autoAnswer, onCheckedChange = { host.toggleAutoAnswer() }) })
        }
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
            Heading("最近通话")
            if (history.isEmpty()) Caption("暂无通话记录")
            else history.lines().forEach { Caption(it) }
        }
    }

    @Composable private fun Hotspot(host: MainActivity) {
        val custom = HotspotHelper.supportsCustom()
        val active = hotspotAction.isNotEmpty()
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
            Heading("Wi-Fi 热点")
            Caption("自动模式由系统生成名称和密码。接入设备数不设应用上限，实际以系统和硬件为准。")
            if (hotspotInfo.isNotEmpty()) {
                SelectionContainer { Text(hotspotInfo, fontSize = 16.sp) }
                Spacer(Modifier.height(12.dp))
            }
            Action(hotspotAction.ifEmpty { "自动开热点和门户" }, Modifier.fillMaxWidth(), true) { host.toggleHotspot() }
            if (!active) {
                Spacer(Modifier.height(10.dp))
                Action(if (custom) "自定义热点" else "系统热点设置", Modifier.fillMaxWidth()) { host.editHotspot() }
                Caption(if (custom) "可修改 Wi-Fi 名称和密码，或选择免密。"
                    else "请到系统设置修改名称、密码或选择免密，开启热点后返回这里。")
            }
        }
        if (active) {
            Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(18.dp)) {
                Heading("邀请访客")
                Caption("请对方连接热点，用浏览器打开分享的通话链接。")
                Action("分享热点信息", Modifier.fillMaxWidth(), true) { host.shareHotspotInfo() }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action("呼叫访客", Modifier.weight(1f)) { host.callHotspotGuest() }
                    Action("恢复静默", Modifier.weight(1f)) { host.silentPortal() }
                }
            }
        } else {
            Card(Modifier.fillMaxWidth()) {
                BasicComponent(title = "仅开门户", summary = "已在系统中打开热点？直接生成通话入口。",
                    rightActions = { Action("开启") { host.portalOnly() } })
            }
        }
    }

    @Composable private fun EmbeddedPanel(panel: View) {
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
            AndroidView(factory = {
                (panel.parent as? ViewGroup)?.removeView(panel)
                panel
            }, modifier = Modifier.fillMaxWidth())
        }
    }

    @Composable private fun Heading(value: String) = Text(value, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
    @Composable private fun Caption(value: String) = Text(value, fontSize = 14.sp, color = secondary,
        modifier = Modifier.padding(vertical = 7.dp))
    @Composable private fun Action(label: String, modifier: Modifier = Modifier, primary: Boolean = false,
                                   enabled: Boolean = true, run: () -> Unit) {
        TextButton(text = label, onClick = run, enabled = enabled, modifier = modifier,
            minHeight = 48.dp, insideMargin = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
            colors = if (primary) ButtonDefaults.textButtonColorsPrimary()
            else ButtonDefaults.textButtonColors(color = Color(0xFFE9EFFB), textColor = Color(0xFF25569C)))
    }
}
