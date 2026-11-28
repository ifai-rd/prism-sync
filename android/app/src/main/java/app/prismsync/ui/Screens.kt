package app.prismsync.ui

import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.prismsync.R
import app.prismsync.ReceiverService
import app.prismsync.core.AppState
import app.prismsync.core.HistoryEvent
import app.prismsync.core.Platform
import app.prismsync.core.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

// MARK: Backup (receiving side on Android)

@Composable
fun BackupScreen(state: AppState, onShowPairing: () -> Unit) {
    val received by state.received.collectAsState()
    val incoming by state.incoming.collectAsState()
    val peers by state.peers.peers.collectAsState()
    val port by state.serverPort.collectAsState()
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(2000); tick++ } }

    val media = received.filter { it.kind == "image" || it.kind == "video" }
    val senders = media.map { it.from }.distinct()

    PrismScreen("备份") {
        item {
            Box(Modifier.fillMaxWidth().height(300.dp).clip(RoundedCornerShape(32.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                if (media.isEmpty()) {
                    Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(painterResource(R.drawable.ic_photo), null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(10.dp))
                        Text("还没有收到照片", style = MaterialTheme.typography.titleMedium)
                        Text(if (peers.isEmpty()) "先让 iPhone 扫这台手机的配对二维码" else "在 iPhone 上打开 Prism Sync，点“立即备份”",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    ThumbnailMosaic(media.take(12).map { Uri.parse(it.location) })
                }
                // Status pill floating over the photos (dimmed for legibility, as on iOS).
                Column(
                    Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp)).background(Color.Black.copy(alpha = 0.42f)).padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    val active = incoming.active.also { tick }
                    Text(
                        if (active) "正在接收 · 来自 ${incoming.from}" else "已备份 ${media.size.formatted()} 项",
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                    )
                    Text(
                        if (active) "本次已收到 ${incoming.files} 个 · ${bytes(incoming.bytes)}" + (incoming.lastName?.let { " · $it" } ?: "")
                        else if (senders.isEmpty()) "等待设备发送" else "来自 ${senders.joinToString("、")}",
                        color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp, maxLines = 1,
                    )
                    if (active) ProgressLine(null)
                }
            }
        }
        item {
            Group("保存位置") {
                GroupRow("照片和视频", "DCIM / Prism Sync / 发送设备名", leading = { IconTile(R.drawable.ic_photo, Color(0xFFFF9F0A)) })
                GroupRow("其他文件", "Download / Prism Sync / 发送设备名", divider = false, leading = { IconTile(R.drawable.ic_folder, Color(0xFF0A7CFF)) })
            }
        }
        item {
            val context = LocalContext.current
            Group("接收") {
                GroupRow(
                    "后台接收",
                    if (port > 0) "同一 Wi-Fi 下随时可以收文件 · 端口 $port" else "接收服务未启动",
                    divider = false,
                    trailing = {
                        Switch(checked = port > 0, onCheckedChange = { on ->
                            if (on) ReceiverService.start(context)
                            else context.startService(android.content.Intent(context, ReceiverService::class.java).setAction("app.prismsync.STOP"))
                        })
                    },
                )
            }
        }
        item {
            FilledTonalButton(onShowPairing, Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(28.dp)) {
                Icon(painterResource(R.drawable.ic_qr), null, Modifier.size(20.dp))
                Spacer(Modifier.size(8.dp))
                Text("显示配对二维码", fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun ThumbnailMosaic(uris: List<Uri>) {
    val context = LocalContext.current
    val thumbs by produceState<List<Bitmap?>>(emptyList(), uris) {
        value = withContext(Dispatchers.IO) {
            uris.map { runCatching { context.contentResolver.loadThumbnail(it, Size(320, 320), null) }.getOrNull() }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        thumbs.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                row.forEach { bmp ->
                    Box(Modifier.weight(1f).aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainer)) {
                        if (bmp != null) Image(bmp.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        Box(Modifier.align(Alignment.BottomEnd).padding(5.dp).size(14.dp).clip(RoundedCornerShape(7.dp)).background(PrismColors.ok)) {
                            Icon(painterResource(R.drawable.ic_check), null, tint = Color.White, modifier = Modifier.padding(2.dp))
                        }
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

// MARK: Folders

@Composable
fun FoldersScreen(state: AppState, onSend: () -> Unit) {
    val received by state.received.collectAsState()
    val groups = received.groupBy { it.from to (it.kind == "file") }

    PrismScreen("文件夹", action = { GlassishAction(R.drawable.ic_plus, onSend) }) {
        if (groups.isEmpty()) {
            item {
                Group {
                    GroupRow("还没有文件夹", "配对后，收到的照片和文件会按设备自动归入这里；点右上角加号可以发送文件。", divider = false,
                        leading = { IconTile(R.drawable.ic_folder, PrismColors.offline) })
                }
            }
        } else {
            item {
                Group {
                    val entries = groups.entries.toList()
                    entries.forEachIndexed { i, (key, items) ->
                        val (from, isFile) = key
                        GroupRow(
                            if (isFile) "$from 的文件" else "$from 的相册",
                            "仅接收 · ${items.size} 项 · ${bytes(items.sumOf { it.size })}",
                            leading = { IconTile(if (isFile) R.drawable.ic_folder else R.drawable.ic_photo, if (isFile) Color(0xFF0A7CFF) else Color(0xFFFF9F0A)) },
                            trailing = { Text("最近 ${relative(items.maxOf { it.storedAt })}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                            divider = i < entries.lastIndex,
                        )
                    }
                }
            }
            item { SectionLabel("共 ${received.size} 项 · ${bytes(received.sumOf { it.size })}") }
        }
        item {
            Group("即将推出") {
                GroupRow("双向同步文件夹", "选一个文件夹和其他设备保持一致（v1.1）", divider = false,
                    leading = { IconTile(R.drawable.ic_arrows, PrismColors.offline) })
            }
        }
    }
}

@Composable
private fun GlassishAction(icon: Int, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary)
    }
}

// MARK: Devices

@Composable
fun DevicesScreen(state: AppState, onPair: () -> Unit, onSend: () -> Unit) {
    val peers by state.peers.peers.collectAsState()
    val nearby by state.discovery.nearby.collectAsState()

    PrismScreen("设备", action = { GlassishAction(R.drawable.ic_scan, onPair) }) {
        item { Radar(state.identity.name, peers.map { p -> Triple(p.name, p.platform, nearby.any { it.id == p.id }) } +
            nearby.filter { n -> peers.none { it.id == n.id } }.map { Triple(it.name + "（未配对）", it.platform, true) }) }
        item {
            Group {
                GroupRow("扫码配对新设备", "或显示本机二维码让对方扫", divider = false, onClick = onPair,
                    leading = { IconTile(R.drawable.ic_qr, MaterialTheme.colorScheme.primary) })
            }
        }
        if (peers.isNotEmpty()) {
            item {
                Group("已配对") {
                    peers.forEachIndexed { i, peer ->
                        val online = nearby.any { it.id == peer.id }
                        var menu by remember { mutableStateOf(false) }
                        GroupRow(
                            peer.name,
                            "${peer.platform.label} · ${if (online) (nearby.first { it.id == peer.id }.host) else "离线"}",
                            leading = { PlatformAvatar(peer.platform, 36, dim = !online) },
                            trailing = {
                                StatusDot(online)
                                Box {
                                    IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_more), "更多") }
                                    DropdownMenu(menu, { menu = false }) {
                                        DropdownMenuItem({ Text("发送文件或照片") }, { menu = false; onSend() })
                                        DropdownMenuItem({ Text("取消配对") }, { menu = false; state.unpair(peer) })
                                    }
                                }
                            },
                            divider = i < peers.lastIndex,
                        )
                    }
                }
            }
        }
    }
}

/** AirDrop-style radar: you in the middle, devices around you. */
@Composable
private fun Radar(me: String, devices: List<Triple<String, Platform, Boolean>>) {
    val ring = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
    BoxWithConstraints(Modifier.fillMaxWidth().height(280.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            listOf(0.42f, 0.30f, 0.18f).forEach { f ->
                drawCircle(ring, radius = size.minDimension * f * 1.15f, center = center, style = Stroke(1.dp.toPx()))
            }
        }
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(32.dp))
            .background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primary.copy(alpha = 0.7f), MaterialTheme.colorScheme.primary))),
            contentAlignment = Alignment.Center) {
            Text("我", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
        val radius = (minOf(maxWidth, maxHeight) * 0.40f)
        devices.take(6).forEachIndexed { i, (name, platform, online) ->
            val angle = Math.toRadians(-140.0 + i * (280.0 / maxOf(1, devices.size.coerceAtMost(6))))
            Column(
                Modifier.offset(x = radius * cos(angle).toFloat(), y = radius * sin(angle).toFloat()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PlatformAvatar(platform, 50, dim = !online)
                Text(name, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                    color = if (online) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (devices.isEmpty()) {
            Text("附近还没有设备", Modifier.align(Alignment.BottomCenter), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
    }
}

// MARK: Transfers

@Composable
fun TransfersScreen(state: AppState) {
    val transfer by state.sender.state.collectAsState()
    val history by state.history.collectAsState()

    PrismScreen("传输") {
        if (transfer.phase != TransferState.Phase.IDLE) {
            item {
                Group("当前") {
                    GroupRow(
                        "${transfer.title} → ${transfer.peerName}",
                        when (transfer.phase) {
                            TransferState.Phase.CONNECTING -> "正在连接…"
                            TransferState.Phase.PREPARING -> "正在计算校验值…"
                            TransferState.Phase.TRANSFERRING -> "${transfer.done}/${transfer.total} · ${bytes(transfer.bytesPerSecond.toLong())}/s · ${transfer.currentName}"
                            TransferState.Phase.FINISHED -> "完成：发送 ${transfer.sent}，跳过 ${transfer.skipped} 个重复"
                            TransferState.Phase.FAILED -> transfer.message ?: "失败"
                            else -> ""
                        },
                        leading = { IconTile(R.drawable.ic_send, MaterialTheme.colorScheme.primary) },
                        trailing = if (transfer.active) ({ Button({ state.sender.cancel() }) { Text("停止") } }) else null,
                        divider = false,
                        below = if (transfer.active) ({ ProgressLine(transfer.fraction) }) else null,
                    )
                }
            }
        }
        if (history.isEmpty()) {
            item { Group { GroupRow("还没有传输记录", "发送和接收的记录会出现在这里", divider = false) } }
        } else {
            item {
                Group("历史") {
                    history.take(100).forEachIndexed { i, e -> HistoryRow(e, i < minOf(history.size, 100) - 1) }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(e: HistoryEvent, divider: Boolean) {
    val (icon, color) = when (e.kind) {
        "received" -> R.drawable.ic_arrows to Color(0xFF30B0C7)
        "sent", "backup" -> R.drawable.ic_check to PrismColors.ok
        "paired" -> R.drawable.ic_qr to Color(0xFF0A7CFF)
        else -> R.drawable.ic_alert to PrismColors.warn
    }
    GroupRow(e.title, "${e.detail} · ${relative(e.date)}", leading = { IconTile(icon, color) }, divider = divider)
}

private fun Int.formatted(): String = "%,d".format(this)
