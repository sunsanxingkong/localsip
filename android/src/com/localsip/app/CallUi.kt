package com.localsip.app

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/** Only a confirmed media session can display the timer or audio/video controls. */
internal class CallUi {
    enum class Phase { IDLE, INCOMING, OUTGOING, ANSWERING, ACTIVE }
    var phase by mutableStateOf(Phase.IDLE)
    var peer by mutableStateOf("")
    var transport by mutableStateOf("")
    var status by mutableStateOf("")
    var speaker by mutableStateOf(false)
    var muted by mutableStateOf(false)
    var headset by mutableStateOf(false)
    var bridge by mutableStateOf(false)
    var videoAvailable by mutableStateOf(false)
    var source by mutableStateOf("")
    var local by mutableStateOf<Bitmap?>(null)
    var remote by mutableStateOf<Bitmap?>(null)
    private val blue = Color(0xFF276FF1)
    private val red = Color(0xFFE33650)
    private val green = Color(0xFF00875C)
    private val ink = Color(0xFF182746)
    private val soft = Color(0xFFEDF2FA)

    // Keep the caller on the current tab until the remote end actually answers.
    @Composable fun Waiting(host: MainActivity) {
        Dialog(onDismissRequest = { if (phase == Phase.OUTGOING) host.endCall() },
            properties = DialogProperties(dismissOnClickOutside = false)) {
            Card(Modifier.fillMaxWidth(), cornerRadius=26.dp, insideMargin=PaddingValues(20.dp)) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text("$transport · 呼出", color=blue, fontSize=14.sp)
                    Text(peer, fontSize=23.sp, color=ink, fontWeight=FontWeight.SemiBold,
                        maxLines=2, overflow=TextOverflow.Ellipsis)
                    Text(status, color=Color(0xFF506485), fontSize=16.sp)
                    Control("取消呼叫", Modifier.fillMaxWidth(), red) {
                        if (phase == Phase.OUTGOING) host.endCall()
                    }
                }
            }
        }
    }

    @Composable fun Screen(host: MainActivity) {
        if (phase == Phase.IDLE) return
        BackHandler { host.confirmEndCall() }
        val active = phase == Phase.ACTIVE
        val video = active && (local != null || remote != null)
        val bg = if (video) listOf(Color(0xFF17243A),Color(0xFF0B1320))
            else listOf(Color(0xFFE3EFFF),Color(0xFFF4F7FD),Color(0xFFE8EDFB))
        BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(bg)).padding(16.dp)) {
            val wide = maxWidth > 520.dp && maxWidth > maxHeight
            val h = maxHeight
            val controls = @Composable {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(transport, color = if (video) Color(0xFFBDCEED) else blue, fontSize = 14.sp,
                        fontWeight = FontWeight.Medium)
                    Text(peer, fontSize = if (video) 20.sp else 30.sp, fontWeight = FontWeight.SemiBold,
                        color = if (video) Color.White else ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center)
                    Text(status, fontSize = 17.sp, textAlign = TextAlign.Center,
                        color = if (video) Color(0xFFBEDAFF) else Color(0xFF506485))
                    if (!wide && video) Stage(Modifier.fillMaxWidth().height((h * .45f).coerceIn(156.dp, 520.dp)))
                    if (!wide && !video) Spacer(Modifier.height(10.dp))
                    Panel(host)
                }
            }
            if (wide) {
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Stage(Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { controls() }
                }
            } else {
                Column(Modifier.align(Alignment.Center).widthIn(max=520.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!video) Stage(Modifier.fillMaxWidth().height((h * .25f).coerceIn(106.dp,190.dp)))
                    controls()
                }
            }
        }
    }

    @Composable private fun Stage(modifier: Modifier) {
        val other = remote
        val mine = local
        val picture = other ?: mine
        Box(modifier.clip(RoundedCornerShape(24.dp)), contentAlignment = Alignment.Center) {
            if (picture == null) {
                Box(Modifier.size(106.dp).background(blue.copy(alpha=.09f), CircleShape), contentAlignment=Alignment.Center) {
                    Box(Modifier.size(86.dp).background(blue, CircleShape), contentAlignment=Alignment.Center) {
                        Text(if (peer.all { it.isDigit() }) peer.takeLast(2) else peer.take(1),
                            fontSize=32.sp, color=Color.White, fontWeight=FontWeight.SemiBold)
                    }
                }
            } else {
                Image(picture.asImageBitmap(), if (other == null) "我的画面" else "对方画面",
                    Modifier.fillMaxSize().background(Color.Black), contentScale = ContentScale.Fit)
                if (mine != null && other != null) {
                    Image(mine.asImageBitmap(), "我的画面", Modifier.align(Alignment.BottomEnd).padding(10.dp)
                        .fillMaxWidth(.29f).fillMaxHeight(.38f).clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF1C2436)), contentScale = ContentScale.Fit)
                }
            }
        }
    }

    @Composable private fun Panel(host: MainActivity) {
        Card(Modifier.fillMaxWidth(), color=Color.White, cornerRadius=26.dp, insideMargin=PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                when (phase) {
                    Phase.INCOMING -> Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Control("拒绝", Modifier.weight(1f), red) { host.endCall() }
                        Control("接听", Modifier.weight(1f), green) { host.answerIncoming() }
                    }
                    Phase.OUTGOING, Phase.ANSWERING -> Control("取消呼叫", Modifier.fillMaxWidth(), red) { host.endCall() }
                    Phase.ACTIVE -> {
                        if (!bridge) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Control(if (muted) "已静音" else "静音", Modifier.weight(1f), if (muted) blue else soft) { host.toggleMute() }
                            Control(if (speaker) "免提开" else "免提", Modifier.weight(1f), if (speaker) blue else soft) { host.toggleSpeaker() }
                            Control(if (headset) "耳机开" else "蓝牙耳机", Modifier.weight(1.25f), if (headset) blue else soft) { host.toggleBluetooth() }
                        }
                        if (videoAvailable) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Control(if (source.isEmpty()) "开启视频" else "关闭视频", Modifier.weight(1f),
                                    if (source.isEmpty()) blue else soft) { host.toggleVideo() }
                                Control(if (source.isEmpty()) "选择视频源" else "切换 · $source", Modifier.weight(1.2f)) { host.chooseVideoSource() }
                            }
                            if (local != null || remote != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (local != null) Control("旋转自己 ↻", Modifier.weight(1f)) { host.rotateSelf() }
                                if (remote != null) Control("旋转对方 ↻", Modifier.weight(1f)) { host.rotatePeer() }
                            }
                        }
                        Control("挂断", Modifier.fillMaxWidth(), red) { host.endCall() }
                    }
                    Phase.IDLE -> Unit
                }
            }
        }
    }

    @Composable private fun Control(label: String, modifier: Modifier, fill: Color=soft, action: () -> Unit) {
        TextButton(label, action, modifier, colors=ButtonDefaults.textButtonColors(color=fill,
            textColor=if (fill == soft) ink else Color.White), minHeight=50.dp,
            cornerRadius=17.dp, insideMargin=PaddingValues(horizontal=6.dp, vertical=10.dp))
    }
}
