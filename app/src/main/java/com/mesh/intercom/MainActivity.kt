package com.mesh.intercom

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.math.roundToInt

enum class AmoledThemeOption(
    val label: String,
    val background: Color,
    val surface: Color,
    val primary: Color
) {
    PURE_BLACK("Pure Black", Color(0xFF000000), Color(0xFF101010), Color(0xFF4DD0E1)),
    DARK_GREY("Dark Grey", Color(0xFF121212), Color(0xFF1E1E1E), Color(0xFF81C784)),
    MIDNIGHT("Midnight", Color(0xFF050A14), Color(0xFF0D1626), Color(0xFF64B5F6))
}

class MainActivity : ComponentActivity() {
    private var intercomService by mutableStateOf<IntercomService?>(null)
    private var isBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as IntercomService.LocalBinder
            intercomService = binder.getService()
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            intercomService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val prefs = remember { getSharedPreferences("mesh_prefs", Context.MODE_PRIVATE) }
            var selectedTheme by remember {
                val saved = prefs.getString("amoled_theme", AmoledThemeOption.PURE_BLACK.name)
                mutableStateOf(
                    AmoledThemeOption.entries.firstOrNull { it.name == saved }
                        ?: AmoledThemeOption.PURE_BLACK
                )
            }

            val colors = darkColorScheme(
                background = selectedTheme.background,
                surface = selectedTheme.surface,
                surfaceVariant = selectedTheme.surface,
                primary = selectedTheme.primary,
                onBackground = Color(0xFFECECEC),
                onSurface = Color(0xFFECECEC)
            )

            MaterialTheme(colorScheme = colors) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = selectedTheme.background
                ) {
                    IntercomScreen(
                        service = intercomService,
                        selectedTheme = selectedTheme,
                        onThemeSelected = { option ->
                            selectedTheme = option
                            prefs.edit().putString("amoled_theme", option.name).apply()
                        },
                        onStartSession = { action ->
                            val intent = Intent(this, IntercomService::class.java)
                            ContextCompat.startForegroundService(this, intent)
                            bindService(intent, connection, Context.BIND_AUTO_CREATE)
                            action()
                        },
                        onStopSession = {
                            intercomService?.stopIntercomAndSelf()
                            if (isBound) {
                                unbindService(connection)
                                isBound = false
                            }
                            intercomService = null
                        }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Intent(this, IntercomService::class.java).also { intent ->
            bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
    }
}
@Composable
fun IntercomScreen(
    service: IntercomService?,
    selectedTheme: AmoledThemeOption,
    onThemeSelected: (AmoledThemeOption) -> Unit,
    onStartSession: (() -> Unit) -> Unit,
    onStopSession: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("mesh_prefs", Context.MODE_PRIVATE) }
    val mesh = service?.meshManager

    var nameInput by remember {
        mutableStateOf(prefs.getString("display_name", "Rider-${(100..999).random()}") ?: "Rider")
    }
    var micGain by remember { mutableStateOf(prefs.getFloat("mic_gain", 1.0f)) }
    var speakerBoost by remember { mutableStateOf(prefs.getFloat("speaker_boost", 1.2f)) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isScanning by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }

    val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    LaunchedEffect(Unit) { launcher.launch(permissions) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Mesh Voice Intercom", style = MaterialTheme.typography.headlineMedium)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            AmoledThemeOption.entries.forEach { option ->
                FilterChip(
                    selected = selectedTheme == option,
                    onClick = { onThemeSelected(option) },
                    label = { Text(option.label) }
                )
            }
        }

        OutlinedTextField(
            value = nameInput,
            onValueChange = { updated ->
                nameInput = updated.take(20)
                prefs.edit().putString("display_name", nameInput.trim()).apply()
                mesh?.updateDisplayName(nameInput)
            },
            label = { Text("Your Display Name") },
            singleLine = true,
            enabled = mesh == null || mesh.connectedPeers.isEmpty(),
            modifier = Modifier.fillMaxWidth()
        )

        Text(
            mesh?.statusText?.value ?: "Idle — Ready to Host or Scan",
            style = MaterialTheme.typography.bodyLarge
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                isScanning = false
                prefs.edit().putString("display_name", nameInput.trim()).apply()
                onStartSession {
                    mesh?.updateDisplayName(nameInput)
                    mesh?.audioEngine?.setGainValues(micGain, speakerBoost)
                    val code = mesh?.startHosting() ?: return@onStartSession
                    qrBitmap = generateQr(code)
                }
            }) { Text("Host / Show QR") }

            Button(onClick = {
                qrBitmap = null
                isScanning = true
                prefs.edit().putString("display_name", nameInput.trim()).apply()
            }) { Text("Scan QR to Join") }
        }

        if (isScanning) {
            QrScannerBox(
                modifier = Modifier.fillMaxWidth().height(220.dp),
                onCodeScanned = { scanned ->
                    if (scanned.startsWith("MESH-")) {
                        isScanning = false
                        onStartSession {
                            mesh?.updateDisplayName(nameInput)
                            mesh?.audioEngine?.setGainValues(micGain, speakerBoost)
                            mesh?.joinRoom(scanned)
                        }
                    }
                }
            )
        }

        qrBitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Room QR",
                modifier = Modifier.size(180.dp)
            )
            Text("Friends can scan this QR to join")
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = selectedTheme.surface)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Mic Gain: ${(micGain * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelLarge
                )
                Slider(
                    value = micGain,
                    onValueChange = {
                        micGain = it
                        prefs.edit().putFloat("mic_gain", it).apply()
                        mesh?.audioEngine?.setGainValues(micGain, speakerBoost)
                    },
                    valueRange = 0.5f..3.0f
                )

                Text(
                    "Speaker Boost: ${(speakerBoost * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelLarge
                )
                Slider(
                    value = speakerBoost,
                    onValueChange = {
                        speakerBoost = it
                        prefs.edit().putFloat("speaker_boost", it).apply()
                        mesh?.audioEngine?.setGainValues(micGain, speakerBoost)
                    },
                    valueRange = 0.5f..3.0f
                )
            }
        }

        if (mesh != null && mesh.connectedPeers.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = selectedTheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Connected Riders:", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    mesh.connectedPeers.values.forEach { peerName ->
                        Text("• $peerName", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton(
                enabled = mesh != null,
                onClick = {
                    isMuted = !isMuted
                    mesh?.audioEngine?.isMuted = isMuted
                }
            ) { Text(if (isMuted) "Unmute Mic" else "Mute Mic") }

            OutlinedButton(onClick = {
                qrBitmap = null
                isScanning = false
                onStopSession()
            }) { Text("Disconnect") }
        }
    }
}

fun generateQr(text: String): Bitmap {
    val size = 512
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    return Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).apply {
        for (x in 0 until size) {
            for (y in 0 until size) {
                setPixel(x, y, if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE)
            }
        }
    }
}

@Composable
fun QrScannerBox(modifier: Modifier, onCodeScanned: (String) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scanner = remember { BarcodeScanning.getClient() }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener({
                val provider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(ContextCompat.getMainExecutor(ctx)) { proxy ->
                    val mediaImage = proxy.image
                    if (mediaImage != null) {
                        val image = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
                        scanner.process(image)
                            .addOnSuccessListener { barcodes ->
                                barcodes.firstOrNull()?.rawValue?.let(onCodeScanned)
                            }
                            .addOnCompleteListener { proxy.close() }
                    } else proxy.close()
                }
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        }
    )
}
