package app.prismsync.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.prismsync.R
import app.prismsync.core.AppState
import app.prismsync.core.Peer
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

// MARK: Pairing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingSheet(state: AppState, onDismiss: () -> Unit) {
    var mode by remember { mutableStateOf(0) }       // 0 = show my code, 1 = scan
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { state.paired.collect { onDismiss() } }
    DisposableEffect(Unit) { onDispose { state.hidePairingCode() } }

    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("配对设备", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("显示我的码", "扫对方的码").forEachIndexed { i, label ->
                    SegmentedButton(mode == i, { mode = i; error = null }, SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
                }
            }
            if (mode == 0) ShowCode(state) else {
                Box(Modifier.fillMaxWidth().height(360.dp).clip(RoundedCornerShape(28.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                    if (busy) CircularProgressIndicator(color = Color.White)
                    else QrScanner { text ->
                        if (busy) return@QrScanner
                        busy = true
                        scope.launch {
                            try { state.pair(text); onDismiss() }
                            catch (e: Exception) { error = e.message; busy = false }
                        }
                    }
                }
                Text("对准另一台设备上 Prism Sync 显示的二维码", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ShowCode(state: AppState) {
    val code by state.pairingCode.collectAsState()
    LaunchedEffect(Unit) { state.refreshPairingCode() }
    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() / 1000 } }

    val c = code
    Box(Modifier.size(260.dp).clip(RoundedCornerShape(24.dp)).background(Color.White).padding(14.dp), contentAlignment = Alignment.Center) {
        if (c == null) CircularProgressIndicator()
        else {
            val bmp = remember(c.toUrl()) { qrBitmap(c.toUrl(), 512) }
            Image(bmp.asImageBitmap(), "配对二维码", Modifier.fillMaxWidth())
        }
    }
    if (c != null) {
        val left = (c.expires - now).coerceAtLeast(0)
        Text("用 iPhone 或 Mac 上的 Prism Sync 扫这个码", fontWeight = FontWeight.SemiBold)
        Text("一次性密钥 · %d:%02d 后自动刷新".format(left / 60, left % 60), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        if (c.hosts.isEmpty()) Text("没有检测到 Wi-Fi 地址，请确认已连接 Wi-Fi", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
    }
}

private fun qrBitmap(text: String, size: Int): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 0))
    val pixels = IntArray(size * size) { i -> if (matrix[i % size, i / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

/** CameraX preview + ML Kit (bundled model, no Google Play services needed). */
@Composable
private fun QrScanner(onResult: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
    if (!granted) {
        Text("需要相机权限才能扫码", color = Color.White)
        return
    }
    val scanner: BarcodeScanner = remember {
        BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
    }
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { scanner.close(); executor.shutdown() } }

    AndroidView(factory = { ctx ->
        val view = PreviewView(ctx)
        val providerFuture = ProcessCameraProvider.getInstance(ctx)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
            val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(executor) { proxy ->
                val media = proxy.image
                if (media == null) { proxy.close(); return@setAnalyzer }
                scanner.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
                    .addOnSuccessListener { codes ->
                        codes.firstOrNull { it.rawValue?.startsWith("prismsync://") == true }?.rawValue?.let(onResult)
                    }
                    .addOnCompleteListener { proxy.close() }
            }
            provider.unbindAll()
            provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(ctx))
        view
    }, modifier = Modifier.fillMaxWidth().height(360.dp))
}

// MARK: Send

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SendSheet(state: AppState, preselected: List<Uri>, onDismiss: () -> Unit) {
    val peers by state.peers.peers.collectAsState()
    val nearby by state.discovery.nearby.collectAsState()
    var target by remember { mutableStateOf<Peer?>(peers.singleOrNull()) }

    fun go(uris: List<Uri>) {
        val p = target ?: return
        if (uris.isNotEmpty()) { state.send(uris, p); onDismiss() }
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { go(it) }
    val pickDocs = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { go(it) }

    ModalBottomSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(if (preselected.isEmpty()) "发送" else "发送 ${preselected.size} 个项目", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (peers.isEmpty()) {
                Text("还没有配对的设备。先在“设备”页扫码配对。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Group("发送到") {
                    peers.forEachIndexed { i, p ->
                        val online = nearby.any { it.id == p.id }
                        GroupRow(p.name, "${p.platform.label} · ${if (online) "在线" else "离线"}",
                            leading = { PlatformAvatar(p.platform, 36, dim = !online) },
                            trailing = { if (target?.id == p.id) androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_check), null, tint = MaterialTheme.colorScheme.primary) },
                            divider = i < peers.lastIndex, onClick = { target = p })
                    }
                }
                if (preselected.isNotEmpty()) {
                    Button({ go(preselected) }, Modifier.fillMaxWidth().height(56.dp), enabled = target != null, shape = RoundedCornerShape(28.dp)) { Text("发送", fontSize = 16.sp) }
                } else {
                    Button({ pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                        Modifier.fillMaxWidth().height(56.dp), enabled = target != null, shape = RoundedCornerShape(28.dp)) { Text("选择照片和视频", fontSize = 16.sp) }
                    FilledTonalButton({ pickDocs.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth().height(56.dp), enabled = target != null,
                        shape = RoundedCornerShape(28.dp)) { Text("选择文件", fontSize = 16.sp) }
                }
                Text("每个文件都用 SHA-256 校验，对方已有的会自动跳过。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
