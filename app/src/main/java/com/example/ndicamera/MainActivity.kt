// MainActivity.kt - NDI Flash v2.3 (Ultra-Cool / Low-End Phone Optimization)
// Otimizacoes termicas e de desempenho:
// - Envio NDI assincrono verdadeiro + NEON SIMD (NV21->NV12 / I420 nativo) em ndi_bridge.cpp
// - Standby inteligente com 0 receptores (1 FPS heartbeat, 0% audio)
// - Resolucoes leves 480p / 540p / 720p / 1080p + FPS 15/20/24/30/60 com pacer por timestamp
// - Modo Eco real: desliga Preview da CameraX (GPU OFF) durante transmissao
// - ImageAnalysis desligado quando NDI esta parado; AudioRecord desligado quando Mic esta mudo
// - Protecao Termica Automatica (reduz FPS gradualmente ao esquentar e recupera ao esfriar)
// - Camera2 ISP otimizado para baixo calor + selecao segura de FPS suportado pelo sensor

package com.example.ndicamera

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class VideoResolution(val width: Int, val height: Int, val label: String) {
    P480(854, 480, "480p"),
    P540(960, 540, "540p"),
    P720(1280, 720, "720p"),
    P1080(1920, 1080, "1080p");

    fun next(): VideoResolution = when (this) {
        P480 -> P540
        P540 -> P720
        P720 -> P1080
        P1080 -> P480
    }

    companion object {
        fun fromNameOrLegacy(name: String?, legacy1080p: Boolean): VideoResolution {
            if (!name.isNullOrBlank()) {
                // Se veio da v2.5 em P360/P480, restaura automaticamente para 720p de alta qualidade
                if (name == "P360") return P720
                entries.firstOrNull { it.name == name }?.let { return it }
            }
            return if (legacy1080p) P1080 else P720
        }
    }
}

class NdiSender {
    companion object {
        init {
            System.loadLibrary("ndi")
            System.loadLibrary("ndi_bridge")
        }
    }

    external fun nativeGetMpToken(): String
    external fun nativeGetNdiVersion(): String
    external fun nativeInit(streamName: String): Boolean
    external fun nativeSendFrameYUV420888(
        yBuffer: ByteBuffer, yRowStride: Int,
        uBuffer: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int,
        fpsNum: Int, fpsDen: Int, mirror: Boolean
    ): Boolean
    external fun nativeSendAudioPCM16(
        pcmData: ShortArray,
        numSamples: Int,
        sampleRate: Int,
        numChannels: Int
    )
    external fun nativeGetTallyState(): Int
    external fun nativeGetConnections(): Int
    external fun nativeRelease()
}

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var tallyBorderView: View
    private lateinit var focusRingView: View
    private lateinit var hudTopBar: View
    private lateinit var hudBottomBar: View
    private lateinit var btnCleanFeed: Button
    private lateinit var btnRestoreHud: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvTallyBadge: TextView
    private lateinit var tvZoomBadge: TextView
    private lateinit var btnToggleStream: Button
    private lateinit var btnSwitchCamera: Button
    private lateinit var btnToggleMic: Button
    private lateinit var btnToggleTorch: Button
    private lateinit var btnToggleResolution: Button
    private lateinit var btnToggleFps: Button
    private lateinit var btnToggleMirror: Button
    private lateinit var btnToggleGuide: Button
    private lateinit var btnToggleEco: Button
    private lateinit var btnToggleProMode: Button
    private lateinit var proPanelLayout: View
    private lateinit var tvIsoValue: TextView
    private lateinit var sbIso: SeekBar
    private lateinit var tvShutterValue: TextView
    private lateinit var sbShutter: SeekBar
    private lateinit var tvFocusValue: TextView
    private lateinit var sbFocus: SeekBar
    private lateinit var btnTogglePrompter: Button
    private lateinit var teleprompterContainer: View
    private lateinit var btnPrompterPlay: Button
    private lateinit var btnPrompterEdit: Button
    private lateinit var btnPrompterMirror: Button
    private lateinit var svPrompter: android.widget.ScrollView
    private lateinit var tvPrompterText: TextView
    private lateinit var btnRemoveAds: Button
    private lateinit var adView: AdView
    private lateinit var overlayView: OverlayView
    private lateinit var ecoOverlayView: View
    private lateinit var tvEcoStatus: TextView

    private var isPrompterActive = false
    private var isPrompterScrolling = false
    private var isPrompterMirrored = false
    private var prompterScrollSpeed = 2

    private val prompterScrollRunnable = object : Runnable {
        override fun run() {
            if (isPrompterActive && isPrompterScrolling) {
                svPrompter.scrollBy(0, prompterScrollSpeed)
                uiHandler.postDelayed(this, 33L)
            }
        }
    }

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // Controles Pro Camera (Camera2)
    private var isManualCameraMode = false
    private var manualIso = 400
    private var manualShutterNs = 16_666_666L // 1/60s
    private var manualFocusDistance = 0.0f // 0 = infinito
    private val shutterValuesNs = longArrayOf(
        33_333_333L, // 1/30
        16_666_666L, // 1/60
        8_333_333L,  // 1/120
        4_000_000L,  // 1/250
        2_000_000L,  // 1/500
        1_000_000L,  // 1/1000
        500_000L,    // 1/2000
        250_000L     // 1/4000
    )
    private val shutterLabels = arrayOf("1/30", "1/60", "1/120", "1/250", "1/500", "1/1000", "1/2000", "1/4000")

    private lateinit var telemetryHelper: TelemetryHelper
    private var mInterstitialAd: InterstitialAd? = null
    private var adMobInitialized = false
    private var hasCheckedProOnSession = false

    // Telemetria de Bitrate, FPS e Tempo de Envio
    @Volatile private var bytesSentInWindow = 0L
    @Volatile private var lastBitrateTime = 0L
    @Volatile private var currentBitrateMbps = 0.0f
    @Volatile private var framesSent = 0
    @Volatile private var framesDropped = 0
    @Volatile private var lastFpsTime = 0L
    @Volatile private var currentFps = 0
    @Volatile private var lastCameraTimestampNs = 0L
    @Volatile private var actualStreamWidth = 0
    @Volatile private var actualStreamHeight = 0
    @Volatile private var activeSensorFpsRange: Range<Int>? = null
    @Volatile private var avgSendTimeMs = 0f
    private var pacerCarryNs = 0L
    private var lastPacerTimestampNs = 0L

    // Zebra buffer reutilizavel (evita alocacao por frame)
    private val zebraScratchGrid = BooleanArray(OverlayView.ZEBRA_COLS * OverlayView.ZEBRA_ROWS)
    @Volatile private var lastZebraUpdateMs = 0L

    private val ndiSender = NdiSender()
    private var ndiVersionShort = "NDI 6"
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private lateinit var sharedPrefs: SharedPreferences

    // Estados de transmissao e controles
    @Volatile private var isStreaming = false
    @Volatile private var isMicMuted = false
    @Volatile private var isEcoMode = false
    private var isCleanFeed = false
    private var isTorchOn = false
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var selectedResolution = VideoResolution.P720
    private var isFocusLocked = false
    @Volatile private var targetFps = 30
    @Volatile private var thermalFpsCap = 60 // Protecao termica automatica
    @Volatile private var isMirror = false
    private var isProUser = false
    private var lastTallyMask = -1
    private var lastHudTextUpdateMs = 0L

    // Captura de audio (48 kHz Mono 16-bit PCM - inicia apenas quando streaming && !micMuted)
    private val audioLock = Any()
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    @Volatile private var isAudioCapturing = false
    private val sampleRate = 48000

    private val uiHandler = Handler(Looper.getMainLooper())
    private val applyProSettingsRunnable = Runnable {
        if (isManualCameraMode) {
            bindCameraUseCases()
        }
    }
    private val hideFocusRingRunnable = Runnable {
        if (!isFocusLocked) {
            focusRingView.visibility = View.GONE
        }
    }

    private val tallyBorderDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(Color.TRANSPARENT)
    }

    private val focusRingDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(6, Color.parseColor("#FFD600"))
    }

    private val tallyPollRunnable = object : Runnable {
        override fun run() {
            if (!isStreaming) return
            val tallyMask = ndiSender.nativeGetTallyState()
            val connections = ndiSender.nativeGetConnections()
            updateTallyAndStatusUi(tallyMask, connections)
            // Em Modo Eco atualiza bem mais devagar (2s) para poupar CPU/tela; normal 500ms
            val nextDelay = if (isEcoMode) 2000L else 500L
            uiHandler.postDelayed(this, nextDelay)
        }
    }

    private val requestPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val camGranted = permissions[Manifest.permission.CAMERA] == true
            if (camGranted) {
                initCameraProvider()
            } else {
                Toast.makeText(this, "Permissão de câmera é obrigatória.", Toast.LENGTH_LONG).show()
            }
        }

    private fun getEffectiveFps(): Int = minOf(targetFps, thermalFpsCap).coerceAtLeast(15)

    private fun getMpToken(): String = try {
        ndiSender.nativeGetMpToken()
    } catch (_: Throwable) {
        ""
    }

    private fun parseNdiVersionShort(): String {
        return try {
            val raw = ndiSender.nativeGetNdiVersion()
            val match = Regex("""\b\d+\.\d+(\.\d+)?""").find(raw)
            if (match != null) "NDI ${match.value}" else "NDI 6"
        } catch (_: Throwable) {
            "NDI 6"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        sharedPrefs = getSharedPreferences("NDI_SETTINGS", Context.MODE_PRIVATE)
        loadSettings()
        ndiVersionShort = parseNdiVersionShort()

        previewView = findViewById(R.id.previewView)
        // SurfaceView direto de Hardware (menor consumo de GPU/calor)
        previewView.implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        tallyBorderView = findViewById(R.id.tallyBorderView)
        focusRingView = findViewById(R.id.focusRingView)
        hudTopBar = findViewById(R.id.hudTopBar)
        hudBottomBar = findViewById(R.id.hudBottomBar)
        btnCleanFeed = findViewById(R.id.btnCleanFeed)
        btnRestoreHud = findViewById(R.id.btnRestoreHud)
        tvStatus = findViewById(R.id.tvStatus)
        tvTallyBadge = findViewById(R.id.tvTallyBadge)
        tvZoomBadge = findViewById(R.id.tvZoomBadge)
        btnToggleStream = findViewById(R.id.btnToggleStream)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        btnToggleMic = findViewById(R.id.btnToggleMic)
        btnToggleTorch = findViewById(R.id.btnToggleTorch)
        btnToggleResolution = findViewById(R.id.btnToggleResolution)
        btnToggleFps = findViewById(R.id.btnToggleFps)
        btnToggleMirror = findViewById(R.id.btnToggleMirror)
        btnToggleGuide = findViewById(R.id.btnToggleGuide)
        btnToggleEco = findViewById(R.id.btnToggleEco)
        btnToggleProMode = findViewById(R.id.btnToggleProMode)
        proPanelLayout = findViewById(R.id.proPanelLayout)
        tvIsoValue = findViewById(R.id.tvIsoValue)
        sbIso = findViewById(R.id.sbIso)
        tvShutterValue = findViewById(R.id.tvShutterValue)
        sbShutter = findViewById(R.id.sbShutter)
        tvFocusValue = findViewById(R.id.tvFocusValue)
        sbFocus = findViewById(R.id.sbFocus)
        btnTogglePrompter = findViewById(R.id.btnTogglePrompter)
        teleprompterContainer = findViewById(R.id.teleprompterContainer)
        btnPrompterPlay = findViewById(R.id.btnPrompterPlay)
        btnPrompterEdit = findViewById(R.id.btnPrompterEdit)
        btnPrompterMirror = findViewById(R.id.btnPrompterMirror)
        svPrompter = findViewById(R.id.svPrompter)
        tvPrompterText = findViewById(R.id.tvPrompterText)
        btnRemoveAds = findViewById(R.id.btnRemoveAds)
        adView = findViewById(R.id.adView)
        overlayView = findViewById(R.id.overlayView)
        ecoOverlayView = findViewById(R.id.ecoOverlayView)
        tvEcoStatus = findViewById(R.id.tvEcoStatus)

        telemetryHelper = TelemetryHelper(this)
        telemetryHelper.startMonitoring { tempC, severity ->
            handleThermalGuard(tempC, severity)
        }

        tallyBorderView.background = tallyBorderDrawable
        focusRingView.background = focusRingDrawable
        // Thread dedicada de alta prioridade para evitar engasgos/oscilacao de FPS
        cameraExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                } catch (_: Throwable) {}
                runnable.run()
            }, "NdiCameraFrameThread")
        }

        setupAdMobAndProStatus()
        updateButtonsUI()
        tvStatus.text = "STBY | $ndiVersionShort (${selectedResolution.label})"
        setupControlButtons()
        setupProSliders()
        setupTouchGestures()
        setupMasterMode()
        checkAndRequestPermissions()
        checkForUpdates()
    }

    /**
     * Protecao Termica Automatica com histerese:
     * Preserva 30 FPS constantes ate 44°C (reduzindo apenas 60 -> 30 em 41°C).
     * So reduz abaixo de 30 FPS em calor severo (>= 44°C) ou critico (>= 46.5°C).
     */
    private fun handleThermalGuard(tempC: Float, severity: Int) {
        val oldCap = thermalFpsCap
        val newCap = when {
            severity >= 4 || tempC >= 46.5f -> 15
            severity >= 3 || tempC >= 44.0f -> 24
            severity >= 2 || tempC >= 41.0f -> 30
            severity <= 1 && (tempC <= 0f || tempC <= 38.5f) -> 60
            else -> oldCap // Histerese entre 38.5°C e 41°C
        }

        if (newCap != oldCap) {
            thermalFpsCap = newCap
            runOnUiThread {
                if (newCap < targetFps && isStreaming) {
                    Toast.makeText(
                        this,
                        "❄️ Proteção térmica: ajustando envio para $newCap FPS (${String.format(Locale.US, "%.1f", tempC)}°C)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun checkForUpdates() {
        thread {
            try {
                val url = URL("https://api.github.com/repos/ph771/NdiCamera/releases/latest")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "NDIFlashApp")
                conn.connectTimeout = 8000
                conn.readTimeout = 8000

                if (conn.responseCode == 200) {
                    val responseStr = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(responseStr)
                    val latestTag = json.optString("tag_name", "").trim()

                    var apkDownloadUrl = ""
                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.getJSONObject(i)
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk")) {
                                apkDownloadUrl = asset.optString("browser_download_url", "")
                                break
                            }
                        }
                    }
                    if (apkDownloadUrl.isBlank()) {
                        apkDownloadUrl = json.optString("html_url", "https://github.com/ph771/NdiCamera/releases")
                    }

                    val pkgInfo = packageManager.getPackageInfo(packageName, 0)
                    val currentVersion = pkgInfo.versionName ?: "2.3"

                    if (latestTag.isNotBlank() && isNewerVersion(currentVersion, latestTag)) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                showUpdateDialog(latestTag, apkDownloadUrl)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("NdiCamera", "Erro ao checar atualizacoes no GitHub", e)
            }
        }
    }

    private fun isNewerVersion(current: String, latest: String): Boolean {
        val currentParts = extractVersionParts(current)
        val latestParts = extractVersionParts(latest)

        val maxLen = maxOf(currentParts.size, latestParts.size)
        for (i in 0 until maxLen) {
            val c = currentParts.getOrElse(i) { 0 }
            val l = latestParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    private fun extractVersionParts(versionStr: String): List<Int> {
        return Regex("[0-9]+").findAll(versionStr).map { it.value.toIntOrNull() ?: 0 }.toList()
    }

    private fun showUpdateDialog(latestTag: String, apkUrl: String) {
        AlertDialog.Builder(this)
            .setTitle("🎉 Nova Atualização ($latestTag)")
            .setMessage("Uma nova versão do NDI Flash foi encontrada! Deseja baixar e instalar agora mesmo?")
            .setPositiveButton("Baixar e Instalar") { _, _ ->
                if (apkUrl.contains(".apk") || apkUrl.contains("assets")) {
                    downloadAndInstallApkInApp(apkUrl)
                } else {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
                }
            }
            .setNegativeButton("Agora Não", null)
            .show()
    }

    private fun downloadAndInstallApkInApp(apkUrl: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(this, "Ative a permissão 'Permitir desta fonte' para atualizar o NDI Flash.", Toast.LENGTH_LONG).show()
                    val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(settingsIntent)
                    return
                }
            }

            Toast.makeText(this, "Baixando atualização do NDI Flash...", Toast.LENGTH_LONG).show()

            val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val uri = Uri.parse(apkUrl)

            val updateFile = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "NDIFlash-update.apk")
            if (updateFile.exists()) {
                updateFile.delete()
            }

            val request = DownloadManager.Request(uri).apply {
                setTitle("NDI Flash Atualização")
                setDescription("Baixando nova versão do NDI Flash...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationUri(Uri.fromFile(updateFile))
                setMimeType("application/vnd.android.package-archive")
            }

            val downloadId = downloadManager.enqueue(request)

            val onCompleteReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                    if (id == downloadId) {
                        try { unregisterReceiver(this) } catch (_: Exception) {}
                        installDownloadedApk(updateFile)
                    }
                }
            }

            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.registerReceiver(this, onCompleteReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            } else {
                registerReceiver(onCompleteReceiver, filter)
            }
        } catch (e: Exception) {
            Log.e("NdiCamera", "Erro no DownloadManager", e)
            Toast.makeText(this, "Erro ao iniciar download: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun installDownloadedApk(file: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(this, "Ative a permissão 'Permitir desta fonte' para instalar a atualização.", Toast.LENGTH_LONG).show()
                    val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(settingsIntent)
                    return
                }
            }

            val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e("NdiCamera", "Erro ao instalar APK", e)
            Toast.makeText(this, "Erro ao iniciar o instalador: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupMasterMode() {
        tvStatus.setOnLongClickListener {
            isProUser = !isProUser
            saveSettings()
            setupAdMobAndProStatus()
            val mode = if (isProUser) "PRO (Anúncios Desativados)" else "TESTE (Anúncios Visíveis)"
            Toast.makeText(this, "👑 Modo Mestre: $mode", Toast.LENGTH_SHORT).show()
            if (isStreaming) {
                lastHudTextUpdateMs = 0L
                updateTallyAndStatusUi(ndiSender.nativeGetTallyState(), ndiSender.nativeGetConnections())
            }
            true
        }
    }

    private fun loadSettings() {
        val legacy1080 = sharedPrefs.getBoolean("is1080p", false)
        val savedResName = sharedPrefs.getString("videoResolution", null)
        selectedResolution = VideoResolution.fromNameOrLegacy(savedResName, legacy1080)
        targetFps = sharedPrefs.getInt("targetFps", 30)
        if (targetFps !in listOf(15, 20, 24, 30, 60)) {
            targetFps = 30
        }
        isMirror = sharedPrefs.getBoolean("isMirror", false)
        lensFacing = sharedPrefs.getInt("lensFacing", CameraSelector.LENS_FACING_BACK)
        isMicMuted = sharedPrefs.getBoolean("isMicMuted", false)
        isProUser = sharedPrefs.getBoolean("isProUser", false)

        // Na primeira abertura apos v2.5, restaura automaticamente 720p + lente traseira
        if (!sharedPrefs.getBoolean("v26_quality_reset", false)) {
            if (selectedResolution == VideoResolution.P480 || selectedResolution == VideoResolution.P540) {
                selectedResolution = VideoResolution.P720
            }
            lensFacing = CameraSelector.LENS_FACING_BACK
            sharedPrefs.edit()
                .putBoolean("v26_quality_reset", true)
                .putString("videoResolution", selectedResolution.name)
                .putInt("lensFacing", lensFacing)
                .apply()
        }
    }

    private fun saveSettings() {
        sharedPrefs.edit()
            .putString("videoResolution", selectedResolution.name)
            .putBoolean("is1080p", selectedResolution == VideoResolution.P1080)
            .putInt("targetFps", targetFps)
            .putBoolean("isMirror", isMirror)
            .putInt("lensFacing", lensFacing)
            .putBoolean("isMicMuted", isMicMuted)
            .putBoolean("isProUser", isProUser)
            .apply()
    }

    private fun setupAdMobAndProStatus() {
        if (isProUser) {
            try { adView.pause() } catch (_: Exception) {}
            adView.visibility = View.GONE
            btnRemoveAds.visibility = View.GONE
            mInterstitialAd = null
        } else {
            btnRemoveAds.visibility = View.VISIBLE
            if (!isStreaming) {
                adView.visibility = View.VISIBLE
                if (!adMobInitialized) {
                    adMobInitialized = true
                    MobileAds.initialize(this) {}
                }
                adView.loadAd(AdRequest.Builder().build())
                loadInterstitialAd()
            }
        }
    }

    private fun loadInterstitialAd() {
        if (isProUser || isStreaming) return
        val adRequest = AdRequest.Builder().build()
        InterstitialAd.load(this, "ca-app-pub-8576304976093813/9601550978", adRequest,
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(interstitialAd: InterstitialAd) {
                    mInterstitialAd = interstitialAd
                }
                override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                    mInterstitialAd = null
                }
            })
    }

    private fun updateButtonsUI() {
        btnSwitchCamera.text = if (lensFacing == CameraSelector.LENS_FACING_BACK) "Lente: Tras." else "Lente: Front."
        btnToggleResolution.text = "Res: ${selectedResolution.label}"
        btnToggleFps.text = "FPS: $targetFps"

        btnToggleTorch.text = if (isTorchOn) "LUZ: ON" else "LUZ: OFF"
        btnToggleTorch.setBackgroundResource(if (isTorchOn) R.drawable.bg_glass_button_orange else R.drawable.bg_glass_button)

        btnToggleMirror.text = if (isMirror) "Espelhar: ON" else "Espelhar: OFF"
        btnToggleMirror.setBackgroundResource(if (isMirror) R.drawable.bg_glass_button_green else R.drawable.bg_glass_button)

        btnToggleMic.text = if (isMicMuted) "Mic: Mudo" else "Mic: Ativo"
        btnToggleMic.setBackgroundResource(if (isMicMuted) R.drawable.bg_glass_button_red else R.drawable.bg_glass_button_green)

        btnToggleStream.text = if (isStreaming) "■ PARAR NDI" else "● INICIAR NDI"
        btnToggleStream.setBackgroundResource(if (isStreaming) R.drawable.bg_glass_button_green else R.drawable.bg_glass_button_red)
    }

    private fun setupProSliders() {
        sbIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                manualIso = 100 + progress
                tvIsoValue.text = "ISO: $manualIso"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleProApply()
            }
        })

        sbShutter.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val idx = progress.coerceIn(0, shutterValuesNs.lastIndex)
                manualShutterNs = shutterValuesNs[idx]
                tvShutterValue.text = "SHUT: ${shutterLabels[idx]}"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleProApply()
            }
        })

        sbFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                manualFocusDistance = progress / 10.0f // 0.0 (infinito) ate 10.0 dioptrias
                tvFocusValue.text = if (progress == 0) "FOCO: INF" else String.format(Locale.US, "FOCO: %.1f", manualFocusDistance)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleProApply()
            }
        })
    }

    private fun scheduleProApply() {
        uiHandler.removeCallbacks(applyProSettingsRunnable)
        uiHandler.postDelayed(applyProSettingsRunnable, 150L)
    }

    private fun setupControlButtons() {
        btnToggleStream.setOnClickListener {
            if (!isStreaming) {
                if (mInterstitialAd != null && !isProUser) {
                    mInterstitialAd?.show(this)
                    mInterstitialAd = null
                }
                startNdiStream()
            } else {
                stopNdiStream()
            }
        }

        btnCleanFeed.setOnClickListener {
            setCleanFeed(true)
        }

        btnRestoreHud.setOnClickListener {
            setCleanFeed(false)
        }

        btnToggleTorch.setOnClickListener {
            val cam = camera ?: return@setOnClickListener
            if (!cam.cameraInfo.hasFlashUnit()) {
                Toast.makeText(this, "Flash não disponível nesta lente.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isTorchOn = !isTorchOn
            cam.cameraControl.enableTorch(isTorchOn)
            updateButtonsUI()
        }

        btnSwitchCamera.setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            isTorchOn = false
            saveSettings()
            updateButtonsUI()
            bindCameraUseCases()
        }

        btnToggleMic.setOnClickListener {
            isMicMuted = !isMicMuted
            saveSettings()
            updateButtonsUI()
            // Economia de energia/CPU: para AudioRecord imediatamente quando mudo!
            if (isStreaming) {
                if (isMicMuted) {
                    stopAudioCapture()
                } else {
                    startAudioCapture()
                }
            }
        }

        btnToggleResolution.setOnClickListener {
            selectedResolution = selectedResolution.next()
            saveSettings()
            updateButtonsUI()
            if (selectedResolution == VideoResolution.P1080) {
                Toast.makeText(this, "1080p exige mais CPU. Para celulares fracos prefira 480p ou 540p.", Toast.LENGTH_SHORT).show()
            }
            bindCameraUseCases()
        }

        btnToggleProMode.setOnClickListener {
            isManualCameraMode = !isManualCameraMode
            if (isManualCameraMode) {
                btnToggleProMode.text = "Pro: MANUAL"
                btnToggleProMode.setBackgroundResource(R.drawable.bg_glass_button_green)
                proPanelLayout.visibility = View.VISIBLE
            } else {
                btnToggleProMode.text = "Pro: AUTO"
                btnToggleProMode.setBackgroundResource(R.drawable.bg_glass_button)
                proPanelLayout.visibility = View.GONE
            }
            bindCameraUseCases()
        }

        btnTogglePrompter.setOnClickListener {
            isPrompterActive = !isPrompterActive
            if (isPrompterActive) {
                teleprompterContainer.visibility = View.VISIBLE
                btnTogglePrompter.setBackgroundResource(R.drawable.bg_glass_button_green)
            } else {
                teleprompterContainer.visibility = View.GONE
                btnTogglePrompter.setBackgroundResource(R.drawable.bg_glass_button)
                isPrompterScrolling = false
                btnPrompterPlay.text = "▶ Play"
                uiHandler.removeCallbacks(prompterScrollRunnable)
            }
        }

        btnPrompterPlay.setOnClickListener {
            isPrompterScrolling = !isPrompterScrolling
            if (isPrompterScrolling) {
                btnPrompterPlay.text = "⏸ Pausa"
                btnPrompterPlay.setBackgroundResource(R.drawable.bg_glass_button_orange)
                uiHandler.post(prompterScrollRunnable)
            } else {
                btnPrompterPlay.text = "▶ Play"
                btnPrompterPlay.setBackgroundResource(R.drawable.bg_glass_button_green)
                uiHandler.removeCallbacks(prompterScrollRunnable)
            }
        }

        btnPrompterMirror.setOnClickListener {
            isPrompterMirrored = !isPrompterMirrored
            tvPrompterText.scaleX = if (isPrompterMirrored) -1.0f else 1.0f
            btnPrompterMirror.setBackgroundResource(
                if (isPrompterMirrored) R.drawable.bg_glass_button_orange else R.drawable.bg_glass_button
            )
        }

        btnPrompterEdit.setOnClickListener {
            val input = EditText(this).apply {
                setText(tvPrompterText.text)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setLines(10)
            }

            AlertDialog.Builder(this)
                .setTitle("✏ Editar Roteiro do Teleprompter")
                .setView(input)
                .setPositiveButton("Salvar") { _, _ ->
                    val newText = input.text.toString()
                    if (newText.isNotBlank()) {
                        tvPrompterText.text = newText
                        svPrompter.scrollTo(0, 0)
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        btnToggleFps.setOnClickListener {
            targetFps = when (targetFps) {
                15 -> 20
                20 -> 24
                24 -> 30
                30 -> 60
                else -> 15
            }
            saveSettings()
            updateButtonsUI()
            if (targetFps == 60) {
                Toast.makeText(this, "60 FPS aquece mais. Para longas lives use 24 ou 30 FPS.", Toast.LENGTH_SHORT).show()
            }
            bindCameraUseCases()
        }

        btnToggleGuide.setOnClickListener {
            when {
                overlayView.guideType == GuideType.NONE && !overlayView.showZebra -> {
                    overlayView.guideType = GuideType.RULE_OF_THIRDS
                    btnToggleGuide.text = "Guias: 3x3"
                }
                overlayView.guideType == GuideType.RULE_OF_THIRDS -> {
                    overlayView.guideType = GuideType.CROSSHAIR
                    btnToggleGuide.text = "Guias: Crosshair"
                }
                overlayView.guideType == GuideType.CROSSHAIR -> {
                    overlayView.guideType = GuideType.RATIO_16_9
                    btnToggleGuide.text = "Guias: 16:9"
                }
                overlayView.guideType == GuideType.RATIO_16_9 -> {
                    overlayView.guideType = GuideType.RATIO_9_16
                    btnToggleGuide.text = "Guias: 9:16"
                }
                overlayView.guideType == GuideType.RATIO_9_16 -> {
                    overlayView.guideType = GuideType.RATIO_1_1
                    btnToggleGuide.text = "Guias: 1:1"
                }
                overlayView.guideType == GuideType.RATIO_1_1 -> {
                    overlayView.guideType = GuideType.NONE
                    overlayView.showZebra = true
                    btnToggleGuide.text = "Zebra: ON"
                }
                else -> {
                    overlayView.guideType = GuideType.NONE
                    overlayView.showZebra = false
                    btnToggleGuide.text = "Guias: OFF"
                }
            }
        }

        btnToggleEco.setOnClickListener {
            toggleEcoMode(true)
        }

        ecoOverlayView.setOnClickListener {
            toggleEcoMode(false)
        }

        btnToggleMirror.setOnClickListener {
            isMirror = !isMirror
            saveSettings()
            updateButtonsUI()
        }

        btnRemoveAds.setOnClickListener {
            openMercadoPagoCheckout()
        }

        tvZoomBadge.setOnClickListener {
            camera?.cameraControl?.setZoomRatio(1.0f)
            tvZoomBadge.text = "Zoom: 1.0x"
        }
    }

    private fun setCleanFeed(enable: Boolean) {
        isCleanFeed = enable
        val hudVis = if (enable) View.GONE else View.VISIBLE
        hudTopBar.visibility = hudVis
        hudBottomBar.visibility = hudVis
        proPanelLayout.visibility = if (!enable && isManualCameraMode) View.VISIBLE else View.GONE
        btnRestoreHud.visibility = if (enable) View.VISIBLE else View.GONE
    }

    @SuppressLint("HardwareIds")
    private fun getProDeviceId(): String =
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "0000000000000000"

    private fun activatePro() {
        isProUser = true
        saveSettings()
        mInterstitialAd = null
        runOnUiThread {
            try { adView.pause() } catch (_: Exception) {}
            adView.visibility = View.GONE
            btnRemoveAds.visibility = View.GONE
        }
    }

    /**
     * MODO ECO REAL:
     * Alem de escurecer a tela (brilho 1%), desvincula o Preview da CameraX
     * para zerar o trabalho de GPU/SurfaceFlinger enquanto o NDI continua enviando.
     */
    private fun toggleEcoMode(enable: Boolean) {
        if (isEcoMode == enable) return
        isEcoMode = enable
        val layoutParams = window.attributes
        if (enable) {
            layoutParams.screenBrightness = 0.01f
            window.attributes = layoutParams
            ecoOverlayView.visibility = View.VISIBLE
            tvEcoStatus.text = if (isStreaming) {
                "🌱 MODO ECO ATIVO (PREVIEW/GPU OFF)\nNDI transmitindo com menor calor.\nToque na tela para restaurar."
            } else {
                "🌱 MODO ECO ATIVO (CÂMERA EM PAUSA)\nToque na tela para restaurar."
            }
            // Desliga o Preview da CameraX -> enorme reducao de calor!
            bindCameraUseCases()
        } else {
            layoutParams.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = layoutParams
            ecoOverlayView.visibility = View.GONE
            // Restaura o Preview na tela
            bindCameraUseCases()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isProUser && !isStreaming && !hasCheckedProOnSession) {
            hasCheckedProOnSession = true
            checkProPaymentStatus()
        }
    }

    private fun checkProPaymentStatus() {
        val token = getMpToken()
        if (token.isBlank()) return
        thread {
            try {
                val url = URL("https://api.mercadopago.com/v1/payments/search?external_reference=${getProDeviceId()}&status=approved")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 8000
                conn.readTimeout = 8000

                if (conn.responseCode == 200) {
                    val responseStr = conn.inputStream.bufferedReader().use { it.readText() }
                    val jsonResp = JSONObject(responseStr)
                    val results = jsonResp.optJSONArray("results")
                    if (results != null && results.length() > 0) {
                        activatePro()
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "🎉 Pagamento Confirmado! Você agora é Usuário PRO!", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("NdiCamera", "Erro ao checar status de pagamento", e)
            }
        }
    }

    private fun openMercadoPagoCheckout() {
        val token = getMpToken()
        if (token.isBlank()) {
            Toast.makeText(this, "Checkout indisponível no momento.", Toast.LENGTH_SHORT).show()
            return
        }
        hasCheckedProOnSession = false // Permite rechecar ao voltar do navegador
        Toast.makeText(this, "Abrindo Pagamento Seguro do Mercado Pago...", Toast.LENGTH_SHORT).show()

        thread {
            try {
                val url = URL("https://api.mercadopago.com/checkout/preferences")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true

                val item = JSONObject().apply {
                    put("title", "NDI Flash PRO - Remover Anúncios")
                    put("quantity", 1)
                    put("currency_id", "BRL")
                    put("unit_price", 30.00)
                }

                val backUrls = JSONObject().apply {
                    put("success", "https://github.com/ph771/NdiCamera")
                    put("failure", "https://github.com/ph771/NdiCamera")
                    put("pending", "https://github.com/ph771/NdiCamera")
                }

                val jsonInput = JSONObject().apply {
                    put("items", org.json.JSONArray().put(item))
                    put("external_reference", getProDeviceId())
                    put("back_urls", backUrls)
                    put("auto_return", "approved")
                }

                conn.outputStream.write(jsonInput.toString().toByteArray())

                if (conn.responseCode == 201 || conn.responseCode == 200) {
                    val responseStr = conn.inputStream.bufferedReader().use { it.readText() }
                    val jsonResp = JSONObject(responseStr)
                    val initPoint = jsonResp.optString("init_point", "")

                    if (initPoint.isNotBlank()) {
                        runOnUiThread {
                            val customTabsIntent = CustomTabsIntent.Builder().build()
                            customTabsIntent.launchUrl(this@MainActivity, Uri.parse(initPoint))
                        }
                    } else {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "Erro ao abrir o checkout.", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    val errText = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    Log.e("NdiCamera", "Erro Mercado Pago (${conn.responseCode}): $errText")
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Não foi possível abrir o checkout do Mercado Pago.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Log.e("NdiCamera", "Erro ao criar checkout", e)
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Erro de conexão ao abrir o pagamento.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        val scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return false
                    val zoomState = cam.cameraInfo.zoomState.value ?: return false
                    val newRatio = (zoomState.zoomRatio * detector.scaleFactor)
                        .coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
                    cam.cameraControl.setZoomRatio(newRatio)
                    tvZoomBadge.text = String.format(Locale.US, "Zoom: %.1fx", newRatio)
                    return true
                }
            }
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    triggerFocusAndMetering(e.x, e.y, lockFocus = false)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    triggerFocusAndMetering(e.x, e.y, lockFocus = true)
                }
            }
        )

        previewView.setOnTouchListener { _, event ->
            val scaleHandled = scaleGestureDetector.onTouchEvent(event)
            val tapHandled = if (!scaleGestureDetector.isInProgress) {
                gestureDetector.onTouchEvent(event)
            } else {
                false
            }
            scaleHandled || tapHandled || true
        }
    }

    private fun triggerFocusAndMetering(x: Float, y: Float, lockFocus: Boolean) {
        val cam = camera ?: return
        val factory = previewView.meteringPointFactory
        val point = factory.createPoint(x, y)

        val actionBuilder = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )

        if (lockFocus) {
            actionBuilder.disableAutoCancel()
            isFocusLocked = true
            focusRingDrawable.setStroke(8, Color.parseColor("#FF6D00"))
            Toast.makeText(this, "Foco/Exposição Travados (AF/AE Lock).", Toast.LENGTH_SHORT).show()
        } else {
            actionBuilder.setAutoCancelDuration(5, TimeUnit.SECONDS)
            isFocusLocked = false
            focusRingDrawable.setStroke(6, Color.parseColor("#FFD600"))
        }

        uiHandler.removeCallbacks(hideFocusRingRunnable)
        val ringRadius = focusRingView.layoutParams.width / 2f
        focusRingView.x = x - ringRadius
        focusRingView.y = y - ringRadius
        focusRingView.scaleX = 1.35f
        focusRingView.scaleY = 1.35f
        focusRingView.visibility = View.VISIBLE
        focusRingView.animate().scaleX(1.0f).scaleY(1.0f).setDuration(180).start()

        cam.cameraControl.startFocusAndMetering(actionBuilder.build())

        if (!lockFocus) {
            uiHandler.postDelayed(hideFocusRingRunnable, 2000)
        }
    }

    private fun checkAndRequestPermissions() {
        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        if (camGranted && micGranted) {
            initCameraProvider()
        } else {
            requestPermissionsLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    private fun startNdiStream() {
        // Pausa e oculta AdView durante live para liberar RAM/CPU/WebView
        try { adView.pause() } catch (_: Exception) {}
        adView.visibility = View.GONE

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        lowLatencyWifiLock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "NdiWifiLowLatencyLock")
        } else {
            @Suppress("DEPRECATION")
            wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NdiWifiHighPerfLock")
        }.apply {
            setReferenceCounted(false)
            acquire()
        }

        multicastLock = wifiManager.createMulticastLock("NdiMulticastLock").apply {
            setReferenceCounted(false)
            acquire()
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NDIFlash::CpuWakeLock").apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L) // Ate 4 horas continuas
        }

        val deviceName = "${Build.MODEL}-NDIFlash"
        if (ndiSender.nativeInit(deviceName)) {
            isStreaming = true
            framesSent = 0
            framesDropped = 0
            currentFps = 0
            bytesSentInWindow = 0L
            currentBitrateMbps = 0f
            lastTallyMask = -1
            lastHudTextUpdateMs = 0L
            lastFpsTime = System.currentTimeMillis()
            lastBitrateTime = lastFpsTime
            lastCameraTimestampNs = 0L
            lastPacerTimestampNs = 0L
            pacerCarryNs = 0L
            avgSendTimeMs = 0f

            updateButtonsUI()
            // Agora vincula ImageAnalysis na CameraX para iniciar captura YUV
            bindCameraUseCases()

            // So abre microfone se nao estiver mudo
            if (!isMicMuted) {
                startAudioCapture()
            }
            uiHandler.post(tallyPollRunnable)
        } else {
            releaseLocks()
            Toast.makeText(this, "Erro ao inicializar o NDI SDK.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopNdiStream() {
        isStreaming = false
        uiHandler.removeCallbacks(tallyPollRunnable)
        stopAudioCapture()
        ndiSender.nativeRelease()
        releaseLocks()

        // Desvincula ImageAnalysis quando parado -> celular esfria imediatamente!
        bindCameraUseCases()

        if (!isProUser) {
            adView.visibility = View.VISIBLE
            try { adView.resume() } catch (_: Exception) {}
            loadInterstitialAd()
        }

        updateButtonsUI()
        tvStatus.text = "STBY | $ndiVersionShort (${selectedResolution.label})"
        tvTallyBadge.visibility = View.GONE
        if (lastTallyMask != 0) {
            tallyBorderDrawable.setStroke(0, Color.TRANSPARENT)
            lastTallyMask = 0
        }
    }

    private fun releaseLocks() {
        try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { lowLatencyWifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { cpuWakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        multicastLock = null
        lowLatencyWifiLock = null
        cpuWakeLock = null
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture() {
        synchronized(audioLock) {
            if (isAudioCapturing || !isStreaming || isMicMuted) return
            val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (!micGranted) return

            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            // 2048 samples (~42ms) reduz pela metade os wakeups da thread de audio e JNI
            val samplesPerFrame = 2048
            val bufferSizeInBytes = maxOf(minBufSize, samplesPerFrame * 2 * 2)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSizeInBytes
            )

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("NdiCamera", "Falha ao inicializar AudioRecord.")
                recorder.release()
                return
            }

            audioRecord = recorder
            isAudioCapturing = true
            recorder.startRecording()

            audioThread = Thread {
                val pcmBuffer = ShortArray(samplesPerFrame)
                while (isAudioCapturing && isStreaming && !isMicMuted) {
                    val readSamples = try {
                        recorder.read(pcmBuffer, 0, samplesPerFrame)
                    } catch (_: Exception) {
                        -1
                    }
                    if (readSamples > 0 && !isMicMuted) {
                        ndiSender.nativeSendAudioPCM16(pcmBuffer, readSamples, sampleRate, 1)
                    } else if (readSamples < 0) {
                        break
                    }
                }
            }.apply {
                name = "NdiAudioRecordThread"
                start()
            }
        }
    }

    private fun stopAudioCapture() {
        synchronized(audioLock) {
            isAudioCapturing = false
            try { audioRecord?.stop() } catch (_: Exception) {}
            try { audioThread?.join(300) } catch (_: InterruptedException) {}
            audioThread = null
            try { audioRecord?.release() } catch (_: Exception) {}
            audioRecord = null
        }
    }

    private fun updateTallyAndStatusUi(tallyMask: Int, connections: Int) {
        val now = System.currentTimeMillis()
        val effFps = getEffectiveFps()

        // Atualiza texto da HUD no maximo 1x por segundo para evitar relayout constante
        if (now - lastHudTextUpdateMs >= 950L) {
            lastHudTextUpdateMs = now
            val resLabel = if (actualStreamWidth > 0 && actualStreamHeight > 0) {
                "${actualStreamWidth}x${actualStreamHeight}"
            } else {
                "${selectedResolution.width}x${selectedResolution.height}"
            }
            val lockSuffix = if (isFocusLocked) " | AF" else ""
            val proSuffix = if (isProUser) " [PRO]" else ""
            val coolSuffix = if (effFps < targetFps) " ❄️$effFps" else ""
            val standbyLabel = if (connections == 0) " | STANDBY (1fps)" else ""

            val batLvl = telemetryHelper.batteryLevel
            val batTemp = String.format(Locale.US, "%.1f°C", telemetryHelper.batteryTempCelsius)
            val thermal = telemetryHelper.currentThermalStatusText
            val bitrate = String.format(Locale.US, "%.1f Mbps", currentBitrateMbps)
            val encMs = String.format(Locale.US, "%.1fms", avgSendTimeMs)
            val rangeStr = activeSensorFpsRange?.let { "[${it.lower}-${it.upper}]" } ?: ""

            if (isEcoMode) {
                tvEcoStatus.text = "🌱 MODO ECO ATIVO (GPU OFF)\n" +
                        "$resLabel | FPS: $currentFps/$effFps $rangeStr | Enc: $encMs | Recv: $connections$standbyLabel\n" +
                        "Bateria: $batLvl% ($batTemp - $thermal)\n" +
                        "Toque na tela para restaurar a imagem."
            } else if (!isCleanFeed) {
                tvStatus.text = "ON: ${Build.MODEL}$proSuffix ($resLabel) | $ndiVersionShort\n" +
                        "FPS: $currentFps/$targetFps$coolSuffix $rangeStr | Enc: $encMs | Drops: $framesDropped | $bitrate$standbyLabel\n" +
                        "Bat: $batLvl% ($batTemp) | Termal: $thermal | Recv: $connections$lockSuffix"
            }
        }

        // SO invalida a borda full-screen do Tally se o estado PGM/PVW realmente mudou!
        if (tallyMask != lastTallyMask) {
            lastTallyMask = tallyMask
            val onProgram = (tallyMask and 1) != 0
            val onPreview = (tallyMask and 2) != 0

            when {
                onProgram -> {
                    tallyBorderDrawable.setStroke(20, Color.parseColor("#E53935"))
                    tvTallyBadge.visibility = View.VISIBLE
                    tvTallyBadge.text = "PGM (NO AR)"
                    tvTallyBadge.setBackgroundColor(Color.parseColor("#E53935"))
                }
                onPreview -> {
                    tallyBorderDrawable.setStroke(20, Color.parseColor("#43A047"))
                    tvTallyBadge.visibility = View.VISIBLE
                    tvTallyBadge.text = "PVW (PREVIEW)"
                    tvTallyBadge.setBackgroundColor(Color.parseColor("#43A047"))
                }
                else -> {
                    tallyBorderDrawable.setStroke(0, Color.TRANSPARENT)
                    tvTallyBadge.visibility = View.GONE
                }
            }
        }
    }

    /**
     * Escolhe o range de FPS travado (CFR) realmente suportado pelo hardware da camera.
     * Prioriza SEMPRE range FIXO [desired, desired] (ex: [30, 30]) para impedir que o
     * Auto-Exposure da camera derrube o FPS em ambientes internos/estudios!
     */
    private fun selectSupportedFpsRange(desiredFps: Int): Range<Int>? {
        return try {
            val camMgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            for (id in camMgr.cameraIdList) {
                val chars = camMgr.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != targetFacing) continue
                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: continue

                // 1) MELHOR CASO: range FIXO exato [desiredFps, desiredFps] (ex: [30, 30] -> 30 FPS cravados!)
                ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }?.let { return it }

                // 2) Segundo melhor: menor range FIXO acima do desejado (ex: [30, 30] para alvo 24/20 -> pacer divide limpo)
                ranges.filter { it.lower == it.upper && it.upper >= desiredFps }
                    .minByOrNull { it.upper }
                    ?.let { return it }

                // 3) Terceiro: range variavel com upper == desiredFps e MAIOR piso (lower) possivel (menos queda no escuro)
                ranges.filter { it.upper == desiredFps }
                    .maxByOrNull { it.lower }
                    ?.let { return it }

                // 4) Quarto: menor teto >= desiredFps com maior piso possivel
                ranges.filter { it.upper >= desiredFps }
                    .minWithOrNull(compareBy<Range<Int>> { it.upper }.thenByDescending { it.lower })
                    ?.let { return it }

                // 5) Fallback: maior range suportado pela lente
                return ranges.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
            }
            null
        } catch (e: Exception) {
            Log.w("NdiCamera", "Nao foi possivel consultar ranges de FPS do sensor", e)
            null
        }
    }

    private fun initCameraProvider() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                bindCameraUseCases()
            } catch (e: Exception) {
                Log.e("NdiCamera", "Erro ao obter ProcessCameraProvider", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun bindCameraUseCases() {
        val provider = cameraProvider ?: return

        val streamSize = Size(selectedResolution.width, selectedResolution.height)
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    streamSize,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        // Preview em resolucao nativa (ate 1080p) mantendo qualidade total da v2.2
        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    streamSize,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val fpsRange = selectSupportedFpsRange(getEffectiveFps())
        activeSensorFpsRange = fpsRange
        val useCases = mutableListOf<UseCase>()

        // 1. Preview: NAO vincula em Modo Eco -> desliga renderizacao GPU da camera!
        if (!isEcoMode) {
            val previewBuilder = Preview.Builder()
                .setResolutionSelector(previewSelector)
            applyCamera2LowHeatOptions(Camera2Interop.Extender(previewBuilder), fpsRange)
            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            useCases.add(preview)
        }

        // 2. ImageAnalysis: SO vincula quando estiver transmitindo NDI!
        if (isStreaming) {
            val imageAnalysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setImageQueueDepth(3)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            applyCamera2LowHeatOptions(Camera2Interop.Extender(imageAnalysisBuilder), fpsRange)
            val imageAnalysis = imageAnalysisBuilder.build()
            imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                processFrame(imageProxy)
            }
            useCases.add(imageAnalysis)
        }

        val cameraSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        try {
            provider.unbindAll()
            if (useCases.isNotEmpty()) {
                camera = provider.bindToLifecycle(
                    this,
                    cameraSelector,
                    *useCases.toTypedArray()
                )
                if (isTorchOn && camera?.cameraInfo?.hasFlashUnit() == true) {
                    camera?.cameraControl?.enableTorch(true)
                }
            } else {
                camera = null
            }
            isFocusLocked = false
            focusRingView.visibility = View.GONE
            tvZoomBadge.text = "Zoom: 1.0x"
        } catch (e: Exception) {
            Log.e("NdiCamera", "Erro ao vincular use cases da CameraX", e)
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun <T> applyCamera2LowHeatOptions(ext: Camera2Interop.Extender<T>, fpsRange: Range<Int>?) {
        ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
        )
        if (fpsRange != null) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }
        ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ
        )

        if (isManualCameraMode) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            ext.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
            ext.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, manualShutterNs)
            if (manualFocusDistance > 0f) {
                ext.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                ext.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDistance)
            }
        }
    }

    private fun processFrame(image: ImageProxy) {
        try {
            if (!isStreaming) return

            val effFps = getEffectiveFps()
            val imgTimestampNs = image.imageInfo.timestamp

            // So aplica frame pacer em software quando o sensor esta entregando ACIMA do FPS desejado!
            // Quando o sensor ja esta travado em [30, 30] para alvo 30 FPS, NUNCA descarta frames por jitter!
            val sensorUpper = activeSensorFpsRange?.upper ?: effFps
            if (sensorUpper > effFps) {
                val targetPeriodNs = 1_000_000_000L / effFps
                if (lastPacerTimestampNs != 0L) {
                    val deltaNs = (imgTimestampNs - lastPacerTimestampNs).coerceIn(0L, 200_000_000L)
                    pacerCarryNs += deltaNs
                    // Permite pequena margem (20%) para jitter natural do sensor sem pular quadros
                    if (pacerCarryNs < (targetPeriodNs * 8L) / 10L) {
                        lastPacerTimestampNs = imgTimestampNs
                        return
                    }
                    pacerCarryNs = (pacerCarryNs - targetPeriodNs).coerceIn(-targetPeriodNs / 2L, targetPeriodNs / 2L)
                }
                lastPacerTimestampNs = imgTimestampNs
            } else {
                pacerCarryNs = 0L
                lastPacerTimestampNs = imgTimestampNs
            }

            val currentTime = System.currentTimeMillis()
            val elapsedFpsMs = currentTime - lastFpsTime
            if (elapsedFpsMs >= 1000L) {
                currentFps = ((framesSent * 1000L) / elapsedFpsMs).toInt()
                framesSent = 0
                lastFpsTime = currentTime
            }

            if (lastCameraTimestampNs != 0L) {
                val diffNs = imgTimestampNs - lastCameraTimestampNs
                val expectedNs = 1_000_000_000L / effFps
                if (diffNs > expectedNs * 1.8) {
                    framesDropped++
                }
            }
            lastCameraTimestampNs = imgTimestampNs

            val width = image.width
            val height = image.height
            actualStreamWidth = width
            actualStreamHeight = height

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            // Zebra leve (no maximo 5x/s e somente quando Zebra esta ligada e fora do Modo Eco)
            if (!isEcoMode && overlayView.showZebra && (currentTime - lastZebraUpdateMs >= 200L)) {
                lastZebraUpdateMs = currentTime
                computeZebraSample(yPlane.buffer, yPlane.rowStride, width, height)
            }

            val t0 = System.nanoTime()
            val actuallySent = ndiSender.nativeSendFrameYUV420888(
                yPlane.buffer, yPlane.rowStride,
                uPlane.buffer, uPlane.rowStride, uPlane.pixelStride,
                vPlane.buffer, vPlane.rowStride, vPlane.pixelStride,
                width, height, effFps * 1000, 1000, isMirror
            )
            val sendMs = (System.nanoTime() - t0) / 1_000_000f

            if (actuallySent) {
                framesSent++
                avgSendTimeMs = if (avgSendTimeMs == 0f) sendMs else (avgSendTimeMs * 0.85f + sendMs * 0.15f)
                bytesSentInWindow += (width * height * 3 / 2).toLong()
            }

            val elapsedBitrateMs = currentTime - lastBitrateTime
            if (elapsedBitrateMs >= 1000L) {
                currentBitrateMbps = (bytesSentInWindow * 8f * 1000f) / (elapsedBitrateMs * 1_000_000f)
                bytesSentInWindow = 0L
                lastBitrateTime = currentTime
            }
        } finally {
            image.close()
        }
    }

    private fun computeZebraSample(yBuf: ByteBuffer, rowStride: Int, width: Int, height: Int) {
        val cols = OverlayView.ZEBRA_COLS
        val rows = OverlayView.ZEBRA_ROWS
        val stepX = maxOf(1, width / cols)
        val stepY = maxOf(1, height / rows)
        val limit = yBuf.limit()

        for (r in 0 until rows) {
            val yRowOffset = (r * stepY) * rowStride
            val gridRowOffset = r * cols
            for (c in 0 until cols) {
                val idx = yRowOffset + (c * stepX)
                val luma = if (idx < limit) (yBuf.get(idx).toInt() and 0xFF) else 0
                zebraScratchGrid[gridRowOffset + c] = luma >= 235
            }
        }
        val copy = zebraScratchGrid.copyOf()
        runOnUiThread {
            if (!isEcoMode && overlayView.showZebra) {
                overlayView.updateZebraGrid(copy)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
        telemetryHelper.stopMonitoring()
        if (isStreaming) {
            stopNdiStream()
        } else {
            releaseLocks()
        }
        try { adView.destroy() } catch (_: Exception) {}
        cameraExecutor.shutdown()
    }
}
