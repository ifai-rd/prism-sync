package app.prismsync

import android.Manifest
import android.content.Intent
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import app.prismsync.core.AppState
import app.prismsync.ui.BackupScreen
import app.prismsync.ui.DevicesScreen
import app.prismsync.ui.FoldersScreen
import app.prismsync.ui.PairingSheet
import app.prismsync.ui.PrismTheme
import app.prismsync.ui.SendSheet
import app.prismsync.ui.TransfersScreen
import app.prismsync.ui.glass.LiquidBottomTab
import app.prismsync.ui.glass.LiquidBottomTabs
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

class MainActivity : ComponentActivity() {
    private var sharedUris by mutableStateOf<List<Uri>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val state = (application as PrismApp).state
        handleShare(intent)
        setContent {
            PrismTheme {
                Root(state, sharedUris) { sharedUris = emptyList() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** "Share to Prism Sync" from the gallery or any other app. */
    private fun handleShare(intent: Intent?) {
        // The pairing QR is a prismsync://pair URL, so scanning it with the system camera opens us here.
        val data = intent?.data
        if (intent?.action == Intent.ACTION_VIEW && data?.scheme == "prismsync" && data.host == "pair") {
            val state = (application as PrismApp).state
            lifecycleScope.launch {
                runCatching { state.pair(data.toString()) }
                    .onFailure { state.log("failed", "配对失败", it.message ?: it.toString()) }
            }
            return
        }
        sharedUris = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
    }
}

private data class TabSpec(val title: String, val icon: Int)

private val tabs = listOf(
    TabSpec("备份", R.drawable.ic_photo),
    TabSpec("文件夹", R.drawable.ic_folder),
    TabSpec("设备", R.drawable.ic_radar),
    TabSpec("传输", R.drawable.ic_arrows),
)

@Composable
private fun Root(state: AppState, shared: List<Uri>, onSharedHandled: () -> Unit) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var showPairing by remember { mutableStateOf(false) }
    var sendUris by remember { mutableStateOf<List<Uri>?>(null) }
    val backdrop = rememberLayerBackdrop()

    StartReceiver()

    LaunchedEffect(shared) {
        if (shared.isNotEmpty()) {
            sendUris = shared
            onSharedHandled()
        }
    }

    Box(Modifier.fillMaxSize()) {
        // Content layer: everything the glass tab bar refracts.
        Box(
            Modifier
                .fillMaxSize()
                .layerBackdrop(backdrop)
                .background(MaterialTheme.colorScheme.background)
        ) {
            when (selected) {
                0 -> BackupScreen(state, onShowPairing = { showPairing = true })
                1 -> FoldersScreen(state, onSend = { sendUris = emptyList() })
                2 -> DevicesScreen(state, onPair = { showPairing = true }, onSend = { sendUris = emptyList() })
                else -> TransfersScreen(state)
            }
        }

        // Control layer: one floating Liquid Glass capsule.
        val contentColor = if (isSystemInDarkTheme()) Color.White else Color.Black
        LiquidBottomTabs(
            selectedTabIndex = { selected },
            onTabSelected = { selected = it },
            backdrop = backdrop,
            tabsCount = tabs.size,
            accentColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
        ) {
            tabs.forEachIndexed { index, tab ->
                LiquidBottomTab({ selected = index }) {
                    Icon(painterResource(tab.icon), contentDescription = null, tint = contentColor, modifier = Modifier.size(24.dp))
                    Text(tab.title, color = contentColor, fontSize = 11.sp)
                }
            }
        }
    }

    if (showPairing) PairingSheet(state) { showPairing = false }
    sendUris?.let { uris -> SendSheet(state, preselected = uris) { sendUris = null } }
}

/** Asks for notification/nearby permissions once, then starts the background receiver. */
@Composable
private fun StartReceiver() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ReceiverService.start(context)
    }
    LaunchedEffect(Unit) {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            // Android 17: mDNS (NsdManager) needs the local network permission
            if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        if (wanted.isEmpty()) ReceiverService.start(context) else launcher.launch(wanted.toTypedArray())
    }
}
