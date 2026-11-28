package app.prismsync.ui

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.prismsync.R
import app.prismsync.core.AppState
import app.prismsync.sync.FolderInvite
import app.prismsync.sync.FolderMode
import app.prismsync.sync.FolderStatus
import app.prismsync.sync.SyncFolder
import kotlinx.coroutines.launch

private val FolderMode.label get() = when (this) {
    FolderMode.sendreceive -> "双向同步"
    FolderMode.sendonly -> "仅发送"
    FolderMode.receiveonly -> "仅接收"
}

private fun treeName(uri: Uri): String = runCatching {
    DocumentsContract.getTreeDocumentId(uri).substringAfter(':').substringAfterLast('/').ifBlank { "内部存储" }
}.getOrDefault("文件夹")

/** Picks a folder and keeps access to it across restarts. */
@Composable
private fun rememberFolderPicker(onPicked: (Uri) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            onPicked(uri)
        }
    }
    return { launcher.launch(null) }
}

@Composable
fun FoldersScreen(state: AppState, onSend: () -> Unit) {
    val folders by state.folders.folders.collectAsState()
    val invites by state.folders.invites.collectAsState()
    val status by state.folders.status.collectAsState()
    val received by state.received.collectAsState()
    val peers by state.peers.peers.collectAsState()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var accepting by remember { mutableStateOf<FolderInvite?>(null) }

    val newFolder = rememberFolderPicker { uri -> open = state.folders.create(treeName(uri), uri).id }
    val acceptInto = rememberFolderPicker { uri ->
        val inv = accepting ?: return@rememberFolderPicker
        accepting = null
        scope.launch { state.folders.accept(inv, uri, inv.mode) }
    }

    PrismScreen("文件夹", action = {
        Box {
            GlassishAction(R.drawable.ic_plus) { menu = true }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("新建同步文件夹") }, { menu = false; newFolder() },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_arrows), null) })
                DropdownMenuItem({ Text("发送文件") }, { menu = false; onSend() },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_send), null) })
            }
        }
    }) {
        if (invites.isNotEmpty()) {
            item {
                Group("邀请") {
                    invites.forEachIndexed { i, inv ->
                        GroupRow("「${inv.label}」", "${inv.peerName} 邀请你${inv.mode.label} · 选一个文件夹来存放",
                            leading = { IconTile(R.drawable.ic_folder, MaterialTheme.colorScheme.primary) },
                            trailing = {
                                TextButton({ state.folders.dismiss(inv) }) { Text("忽略") }
                                Button({ accepting = inv; acceptInto() }, shape = RoundedCornerShape(20.dp)) { Text("接受") }
                            },
                            divider = i < invites.lastIndex)
                    }
                }
            }
        }

        item {
            Group("同步文件夹") {
                if (folders.isEmpty()) {
                    GroupRow("新建同步文件夹", "选一个文件夹，再邀请其他设备。改动、新增和删除都会两边保持一致。", divider = false,
                        onClick = newFolder, leading = { IconTile(R.drawable.ic_plus, MaterialTheme.colorScheme.primary) })
                }
                folders.forEachIndexed { i, f ->
                    val st = status[f.id] ?: FolderStatus()
                    val names = f.peers.mapNotNull { id -> peers.firstOrNull { it.id == id }?.name }
                    GroupRow(f.label, folderSubtitle(f, st, names),
                        leading = { IconTile(R.drawable.ic_folder, if (f.paused) PrismColors.offline else Color(0xFF0A7CFF)) },
                        trailing = { FolderBadge(f, st) },
                        divider = i < folders.lastIndex, onClick = { open = f.id })
                }
            }
        }

        val groups = received.groupBy { it.from to (it.kind == "file") }
        if (groups.isNotEmpty()) {
            item {
                Group("收到的文件") {
                    val entries = groups.entries.toList()
                    entries.forEachIndexed { i, (key, items) ->
                        val (from, isFile) = key
                        GroupRow(
                            if (isFile) "$from 的文件" else "$from 的相册",
                            "仅接收 · ${items.size} 项 · ${bytes(items.sumOf { it.size })}",
                            leading = { IconTile(if (isFile) R.drawable.ic_folder else R.drawable.ic_photo, if (isFile) Color(0xFF64D2FF) else Color(0xFFFF9F0A)) },
                            trailing = { Text("最近 ${relative(items.maxOf { it.storedAt })}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                            divider = i < entries.lastIndex,
                        )
                    }
                }
            }
        }
    }

    folders.firstOrNull { it.id == open }?.let { FolderSheet(state, it) { open = null } }
}

@Composable
private fun folderSubtitle(f: SyncFolder, st: FolderStatus, peerNames: List<String>): String {
    val who = when {
        peerNames.isEmpty() -> "还没有邀请设备"
        else -> "与 " + peerNames.joinToString("、")
    }
    val what = when {
        f.paused -> "已暂停"
        st.phase == FolderStatus.Phase.ERROR -> st.message ?: "同步出错"
        st.phase == FolderStatus.Phase.SCANNING -> "正在检查改动…"
        st.phase == FolderStatus.Phase.SYNCING -> "正在同步" + (st.current?.let { " · ${it.substringAfterLast('/')}" } ?: "")
        st.lastSync != null -> "${st.files} 个文件 · ${bytes(st.bytes)} · ${relative(st.lastSync)}同步"
        else -> f.mode.label
    }
    return "$who · $what"
}

@Composable
private fun FolderBadge(f: SyncFolder, st: FolderStatus) {
    when {
        f.paused -> Unit
        st.phase == FolderStatus.Phase.SCANNING || st.phase == FolderStatus.Phase.SYNCING ->
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        st.phase == FolderStatus.Phase.ERROR ->
            Icon(painterResource(R.drawable.ic_alert), null, tint = PrismColors.warn, modifier = Modifier.size(20.dp))
        st.lastSync != null && st.pendingPeers.isEmpty() ->
            Icon(painterResource(R.drawable.ic_check), null, tint = PrismColors.ok, modifier = Modifier.size(20.dp))
        else -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderSheet(state: AppState, folder: SyncFolder, onDismiss: () -> Unit) {
    val peers by state.peers.peers.collectAsState()
    val nearby by state.discovery.nearby.collectAsState()
    val status by state.folders.status.collectAsState()
    val st = status[folder.id] ?: FolderStatus()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var sharing by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(R.drawable.ic_folder, Color(0xFF0A7CFF), 44)
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(folder.label, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(folderSubtitle(folder, st, emptyList()).substringAfter(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                }
            }

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                FolderMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(folder.mode == m, { state.folders.setMode(folder.id, m) },
                        SegmentedButtonDefaults.itemShape(i, FolderMode.entries.size)) { Text(m.label) }
                }
            }
            Text(when (folder.mode) {
                FolderMode.sendreceive -> "两边的新增、修改和删除都会同步。两边同时改了同一个文件时会保留两份。"
                FolderMode.sendonly -> "只把这台设备的改动发出去，不接收别人的改动。"
                FolderMode.receiveonly -> "只接收别人的改动。这里的本地修改会在下次有新版本时被覆盖。"
            }, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            if (peers.isEmpty()) {
                Text("还没有配对的设备。先在“设备”页扫码配对，再回来邀请。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Group("设备") {
                    peers.forEachIndexed { i, p ->
                        val member = p.id in folder.peers
                        val online = nearby.any { it.id == p.id }
                        GroupRow(p.name,
                            when {
                                member && p.id in st.pendingPeers -> "已加入 · 离线，回到同一 Wi-Fi 后继续"
                                member -> "已加入 · ${if (online) "在线" else "离线"}"
                                else -> "${p.platform.label} · ${if (online) "在线" else "离线"}"
                            },
                            leading = { PlatformAvatar(p.platform, 36, dim = !online) },
                            trailing = {
                                when {
                                    member -> Icon(painterResource(R.drawable.ic_check), null, tint = PrismColors.ok)
                                    sharing == p.id -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    else -> TextButton({
                                        sharing = p.id; error = null
                                        scope.launch {
                                            runCatching { state.folders.share(folder, p) }.onFailure { error = it.message }
                                            sharing = null
                                        }
                                    }, enabled = online) { Text("邀请") }
                                }
                            },
                            divider = i < peers.lastIndex)
                    }
                }
            }
            error?.let { Text(it, color = PrismColors.warn, fontSize = 13.sp) }

            Button({ state.folders.syncNow(folder.id) }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(26.dp),
                enabled = !folder.paused) { Text("立即同步") }
            FilledTonalButton({ state.folders.setPaused(folder.id, !folder.paused) }, Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(26.dp)) { Text(if (folder.paused) "继续同步" else "暂停同步") }
            TextButton({ scope.launch { state.folders.remove(folder); onDismiss() } }, Modifier.fillMaxWidth()) {
                Text("停止同步此文件夹", color = PrismColors.warn)
            }
            Text("停止同步不会删除任何文件。被同步替换或删除的文件会先放进文件夹里的 .prism-trash，保留 30 天。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
        }
    }
}
