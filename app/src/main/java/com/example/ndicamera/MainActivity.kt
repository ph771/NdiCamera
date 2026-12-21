// MainActivity.kt - NDI Flash v2.5 (Galaxy A14 / Front-Camera 30 FPS Ultra-Lite Edition)
// Foco total em manter 30 FPS estaveis em celulares de entrada (como Galaxy A14 na camera frontal):
// - Camera2 em CONTROL_CAPTURE_INTENT_VIDEO_RECORD + FaceDetect/OIS/EIS OFF + Range fixo [30, 30]
// - Botao "Trava 30FPS" (forca exposicao <= 1/33s + ISO ou AE rapido no sensor frontal)
// - Downscale real em C++ (ARM64 NEON) para 360p / 480p (848x480) / 540p / 720p mesmo se o sensor entregar 720p
// - Preview leve em 640x360 e Modo Eco Real (desliga Preview/GPU -> 1 unico stream no ISP!)
// - Interface ultra-enxuta sem OverlayView, sem Teleprompter e sem AdView no XML quando PRO
// - HUD com diagnostico real: Cam FPS vs NDI FPS, range do sensor e tempo Enc(ms)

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
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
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
import com.google.android.gms.ads.AdSize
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

// Todas as resolucoes sao 16:9 alinhadas a multiplos de 4/16 para NEON e SpeedHQ
enum class VideoResolution(val width: Int, val height: Int, val label: String) {
    P360(640, 360, "360p"),
    P480(848, 480, "480p"),
    P540(960, 540, "540p"),
    P720(1280, 720, "720p"),
    P1080(1920, 1080, "1080p");

    fun next(): VideoResolution = when (this) {
        P360 -> P480
        P480 -> P540
        P540 -> P720
        P720 -> P1080
        P1080 -> P360
    }

    companion object {
        fun fromNameOrLegacy(name: String?, legacy1080p: Boolean): VideoResolution {
            if (!name.isNullOrBlank()) {
                entries.firstOrNull { it.name == name }?.let { return it }
            }
            return if (legacy1080p) P1080 else P480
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
        srcWidth: Int, srcHeight: Int,
        targetWidth: Int, targetHeight: Int,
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
    private lateinit var btnToggleEco: Button
    private lateinit var btnToggleForce30: Button
    private lateinit var btnToggleResolution: Button
    private lateinit var btnToggleFps: Button
    private lateinit var btnSwitchCamera: Button
    private lateinit var btnToggleMic: Button
    private lateinit var btnToggleMirror: Button
    private lateinit var btnToggleTorch: Button
    private lateinit var btnRemoveAds: Button
    private lateinit var adContainer: FrameLayout
    private lateinit var exposurePanelLayout: View
    private lateinit var tvExposureLabel: TextView
    private lateinit var sbExposureBoost: SeekBar
    private lateinit var ecoOverlayView: View
    private lateinit var tvEcoStatus: TextView

    // AdMob sob demanda: nunca instanciado se isProUser == true!
    private var adView: AdView? = null
    private var mInterstitialAd: InterstitialAd? = null
    private var adMobInitialized = false
    private var hasCheckedProOnSession = false

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private lateinit var telemetryHelper: TelemetryHelper
    private val ndiSender = NdiSender()
    private var ndiVersionShort = "NDI 6"
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private lateinit var sharedPrefs: SharedPreferences

    // Capacidades da lente ativa (consultadas via CameraCharacteristics)
    private var lensSupportsManualSensor = false
    private var lensIsoRange: Range<Int> = Range(100, 3200)
    private var lensExposureRangeNs: Range<Long> = Range(1_000_000L, 100_000_000L)
    private var lensAeCompRange: Range<Int> = Range(-4, 4)

    // Trava de 30 FPS para camera frontal (impede AE de cair para 1/24s em luz interna)
    private var isForce30FpsLock = false
    private var exposureSliderPercent = 50 // 0..100 -> mapeado para ISO ou EV

    // Telemetria separada: Cam FPS (sensor) vs NDI FPS (enviado) + Enc(ms)
    @Volatile private var bytesSentInWindow = 0L
    @Volatile private var lastBitrateTime = 0L
    @Volatile private var currentBitrateMbps = 0.0f
    @Volatile private var camFramesInWindow = 0
    @Volatile private var ndiFramesInWindow = 0
    @Volatile private var currentCamFps = 0
    @Volatile private var currentNdiFps = 0
    @Volatile private var lastFpsTime = 0L
    @Volatile private var actualOutWidth = 0
    @Volatile private var actualOutHeight = 0
    @Volatile private var activeSensorFpsRange: Range<Int>? = null
    @Volatile private var avgSendTimeMs = 0f
    private var pacerCarryNs = 0L
    private var lastPacerTimestampNs = 0L

    // Estados de transmissao e controles
    @Volatile private var isStreaming = false
    @Volatile private var isMicMuted = true // Padrao mudo para poupar CPU/DSP (ligue se usar mic do celular)
    @Volatile private var isEcoMode = false
    private var isCleanFeed = false
    private var isTorchOn = false
    private var lensFacing = CameraSelector.LENS_FACING_FRONT
    private var selectedResolution = VideoResolution.P480
    private var isFocusLocked = false
    @Volatile private var targetFps = 30
    @Volatile private var thermalFpsCap = 60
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
    private val applyExposureRunnable = Runnable {
        if (isForce30FpsLock) {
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
        setStroke(5, Color.parseColor("#FFD600"))
    }

    private val tallyPollRunnable = object : Runnable {
        override fun run() {
            if (!isStreaming) return
            val tallyMask = ndiSender.nativeGetTallyState()
            val connections = ndiSender.nativeGetConnections()
            updateTallyAndStatusUi(tallyMask, connections)
            val nextDelay = if (isEcoMode) 1500L else 500L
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
        btnToggleEco = findViewById(R.id.btnToggleEco)
        btnToggleForce30 = findViewById(R.id.btnToggleForce30)
        btnToggleResolution = findViewById(R.id.btnToggleResolution)
        btnToggleFps = findViewById(R.id.btnToggleFps)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        btnToggleMic = findViewById(R.id.btnToggleMic)
        btnToggleMirror = findViewById(R.id.btnToggleMirror)
        btnToggleTorch = findViewById(R.id.btnToggleTorch)
        btnRemoveAds = findViewById(R.id.btnRemoveAds)
        adContainer = findViewById(R.id.adContainer)
        exposurePanelLayout = findViewById(R.id.exposurePanelLayout)
        tvExposureLabel = findViewById(R.id.tvExposureLabel)
        sbExposureBoost = findViewById(R.id.sbExposureBoost)
        ecoOverlayView = findViewById(R.id.ecoOverlayView)
        tvEcoStatus = findViewById(R.id.tvEcoStatus)

        telemetryHelper = TelemetryHelper(this)
        telemetryHelper.startMonitoring { tempC, severity ->
            handleThermalGuard(tempC, severity)
        }

        tallyBorderView.background = tallyBorderDrawable
        focusRingView.background = focusRingDrawable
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
        setupExposureSlider()
        setupTouchGestures()
        setupMasterMode()
        checkAndRequestPermissions()
        checkForUpdates()
    }

    private fun handleThermalGuard(tempC: Float, severity: Int) {
        val oldCap = thermalFpsCap
        val newCap = when {
            severity >= 4 || tempC >= 46.5f -> 15
            severity >= 3 || tempC >= 44.5f -> 24
            severity >= 2 || tempC >= 41.5f -> 30
            severity <= 1 && (tempC <= 0f || tempC <= 38.5f) -> 60
            else -> oldCap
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
                    val currentVersion = pkgInfo.versionName ?: "2.5"

                    if (latestTag.isNotBlank() && isNewerVersion(currentVersion, latestTag)) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                showUpdateDialog(latestTag, apkDownloadUrl)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("NdiCamera", "Erro ao checar atualizacoes", e)
            }
        }
    }

    private fun isNewerVersion(current: String, latest: String): Boolean {
        val currentParts = Regex("[0-9]+").findAll(current).map { it.value.toIntOrNull() ?: 0 }.toList()
        val latestParts = Regex("[0-9]+").findAll(latest).map { it.value.toIntOrNull() ?: 0 }.toList()
        val maxLen = maxOf(currentParts.size, latestParts.size)
        for (i in 0 until maxLen) {
            val c = currentParts.getOrElse(i) { 0 }
            val l = latestParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    private fun showUpdateDialog(latestTag: String, apkUrl: String) {
        AlertDialog.Builder(this)
            .setTitle("🎉 Nova Atualização ($latestTag)")
            .setMessage("Uma nova versão do NDI Flash foi encontrada! Deseja baixar e instalar agora?")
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                Toast.makeText(this, "Ative 'Permitir desta fonte' para atualizar.", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:$packageName")
                })
                return
            }

            Toast.makeText(this, "Baixando atualização...", Toast.LENGTH_LONG).show()
            val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val updateFile = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "NDIFlash-update.apk")
            if (updateFile.exists()) updateFile.delete()

            val request = DownloadManager.Request(Uri.parse(apkUrl)).apply {
                setTitle("NDI Flash Atualização")
                setDescription("Baixando nova versão...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationUri(Uri.fromFile(updateFile))
                setMimeType("application/vnd.android.package-archive")
            }

            val downloadId = downloadManager.enqueue(request)
            val onCompleteReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) == downloadId) {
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
            Toast.makeText(this, "Erro no download: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun installDownloadedApk(file: File) {
        try {
            val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao abrir instalador: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupMasterMode() {
        tvStatus.setOnLongClickListener {
            isProUser = !isProUser
            saveSettings()
            setupAdMobAndProStatus()
            val mode = if (isProUser) "PRO (Zero AdMob / Max RAM)" else "GRATUITO (Anúncios)"
            Toast.makeText(this, "👑 Modo Mestre: $mode", Toast.LENGTH_SHORT).show()
            true
        }
    }

    private fun loadSettings() {
        val legacy1080 = sharedPrefs.getBoolean("is1080p", false)
        val savedResName = sharedPrefs.getString("videoResolution", null)
        selectedResolution = VideoResolution.fromNameOrLegacy(savedResName, legacy1080)
        targetFps = sharedPrefs.getInt("targetFps", 30)
        if (targetFps !in listOf(24, 30, 60)) targetFps = 30
        isMirror = sharedPrefs.getBoolean("isMirror", false)
        lensFacing = sharedPrefs.getInt("lensFacing", CameraSelector.LENS_FACING_FRONT)
        isMicMuted = sharedPrefs.getBoolean("isMicMuted", true)
        isProUser = sharedPrefs.getBoolean("isProUser", false)
        isForce30FpsLock = sharedPrefs.getBoolean("isForce30FpsLock", false)
        exposureSliderPercent = sharedPrefs.getInt("exposureSliderPercent", 50)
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
            .putBoolean("isForce30FpsLock", isForce30FpsLock)
            .putInt("exposureSliderPercent", exposureSliderPercent)
            .apply()
    }

    private fun setupAdMobAndProStatus() {
        if (isProUser) {
            adView?.let {
                try { it.pause(); it.destroy() } catch (_: Exception) {}
            }
            adView = null
            adContainer.removeAllViews()
            adContainer.visibility = View.GONE
            btnRemoveAds.visibility = View.GONE
            mInterstitialAd = null
        } else {
            btnRemoveAds.visibility = View.VISIBLE
            if (!isStreaming) {
                if (!adMobInitialized) {
                    adMobInitialized = true
                    MobileAds.initialize(this) {}
                }
                if (adView == null) {
                    val banner = AdView(this).apply {
                        setAdSize(AdSize.BANNER)
                        adUnitId = "ca-app-pub-8576304976093813/2980302306"
                    }
                    adContainer.removeAllViews()
                    adContainer.addView(banner)
                    adView = banner
                }
                adContainer.visibility = View.VISIBLE
                adView?.loadAd(AdRequest.Builder().build())
                loadInterstitialAd()
            }
        }
    }

    private fun loadInterstitialAd() {
        if (isProUser || isStreaming) return
        InterstitialAd.load(this, "ca-app-pub-8576304976093813/9601550978", AdRequest.Builder().build(),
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

        btnToggleForce30.text = if (isForce30FpsLock) "🔒 30FPS: TRAVA" else "🔒 30FPS: AUTO"
        btnToggleForce30.setBackgroundResource(if (isForce30FpsLock) R.drawable.bg_glass_button_green else R.drawable.bg_glass_button)
        exposurePanelLayout.visibility = if (isForce30FpsLock && !isCleanFeed && !isEcoMode) View.VISIBLE else View.GONE
        updateExposureLabel()

        btnToggleTorch.text = if (isTorchOn) "Luz: ON" else "Luz: OFF"
        btnToggleTorch.setBackgroundResource(if (isTorchOn) R.drawable.bg_glass_button_orange else R.drawable.bg_glass_button)

        btnToggleMirror.text = if (isMirror) "Espelho: ON" else "Espelho: OFF"
        btnToggleMirror.setBackgroundResource(if (isMirror) R.drawable.bg_glass_button_green else R.drawable.bg_glass_button)

        btnToggleMic.text = if (isMicMuted) "Mic: Mudo" else "Mic: Ativo"
        btnToggleMic.setBackgroundResource(if (isMicMuted) R.drawable.bg_glass_button_red else R.drawable.bg_glass_button_green)

        btnToggleStream.text = if (isStreaming) "■ PARAR NDI" else "● INICIAR NDI"
        btnToggleStream.setBackgroundResource(if (isStreaming) R.drawable.bg_glass_button_green else R.drawable.bg_glass_button_red)
    }

    private fun computeSelectedIso(): Int {
        val minIso = lensIsoRange.lower.coerceAtLeast(100)
        val maxIso = lensIsoRange.upper.coerceAtMost(3200)
        return minIso + ((maxIso - minIso) * exposureSliderPercent) / 100
    }

    private fun computeSelectedEv(): Int {
        // Quando sensor frontal nao suporta manual exposure, EV negativo encurta o shutter para destravar 30 FPS!
        val minEv = lensAeCompRange.lower
        val maxEv = minOf(lensAeCompRange.upper, 0) // Ate 0 (neutro) ou negativo para manter shutter curto
        if (maxEv <= minEv) return minEv
        return minEv + ((maxEv - minEv) * exposureSliderPercent) / 100
    }

    private fun updateExposureLabel() {
        tvExposureLabel.text = if (lensSupportsManualSensor) {
            "ISO: ${computeSelectedIso()}"
        } else {
            "EV: ${computeSelectedEv()}"
        }
    }

    private fun setupExposureSlider() {
        sbExposureBoost.progress = exposureSliderPercent
        sbExposureBoost.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                exposureSliderPercent = progress
                updateExposureLabel()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                saveSettings()
                uiHandler.removeCallbacks(applyExposureRunnable)
                uiHandler.postDelayed(applyExposureRunnable, 120L)
            }
        })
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

        btnToggleEco.setOnClickListener {
            toggleEcoMode(true)
        }

        ecoOverlayView.setOnClickListener {
            toggleEcoMode(false)
        }

        btnToggleForce30.setOnClickListener {
            isForce30FpsLock = !isForce30FpsLock
            saveSettings()
            updateButtonsUI()
            bindCameraUseCases()
            val msg = if (isForce30FpsLock) {
                if (lensSupportsManualSensor) {
                    "🔒 Trava 30FPS ativa (Shutter fixo 1/33s). Ajuste o brilho no slider ISO!"
                } else {
                    "🔒 Modo AE Rápido ativo nesta lente. Ajuste o brilho no slider EV!"
                }
            } else {
                "Exposição voltou para AUTO."
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        btnCleanFeed.setOnClickListener { setCleanFeed(true) }
        btnRestoreHud.setOnClickListener { setCleanFeed(false) }

        btnToggleTorch.setOnClickListener {
            val cam = camera ?: return@setOnClickListener
            if (!cam.cameraInfo.hasFlashUnit()) {
                Toast.makeText(this, "Flash indisponível nesta lente.", Toast.LENGTH_SHORT).show()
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
            bindCameraUseCases()
            updateButtonsUI()
        }

        btnToggleMic.setOnClickListener {
            isMicMuted = !isMicMuted
            saveSettings()
            updateButtonsUI()
            if (isStreaming) {
                if (isMicMuted) stopAudioCapture() else startAudioCapture()
            }
        }

        btnToggleResolution.setOnClickListener {
            selectedResolution = selectedResolution.next()
            saveSettings()
            updateButtonsUI()
            bindCameraUseCases()
        }

        btnToggleFps.setOnClickListener {
            targetFps = when (targetFps) {
                24 -> 30
                30 -> 60
                else -> 24
            }
            saveSettings()
            updateButtonsUI()
            bindCameraUseCases()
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
        exposurePanelLayout.visibility = if (!enable && isForce30FpsLock) View.VISIBLE else View.GONE
        btnRestoreHud.visibility = if (enable) View.VISIBLE else View.GONE
    }

    @SuppressLint("HardwareIds")
    private fun getProDeviceId(): String =
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "0000000000000000"

    private fun activatePro() {
        isProUser = true
        saveSettings()
        runOnUiThread { setupAdMobAndProStatus() }
    }

    private fun toggleEcoMode(enable: Boolean) {
        if (isEcoMode == enable) return
        isEcoMode = enable
        val layoutParams = window.attributes
        if (enable) {
            layoutParams.screenBrightness = 0.01f
            window.attributes = layoutParams
            ecoOverlayView.visibility = View.VISIBLE
            exposurePanelLayout.visibility = View.GONE
            tvEcoStatus.text = if (isStreaming) {
                "⚡ MODO ECO ATIVO (GPU/PREVIEW OFF)\nLiberando 100% do sensor para 30 FPS...\nToque na tela para restaurar."
            } else {
                "⚡ MODO ECO ATIVO (CÂMERA EM PAUSA)\nToque na tela para restaurar."
            }
            bindCameraUseCases()
        } else {
            layoutParams.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = layoutParams
            ecoOverlayView.visibility = View.GONE
            updateButtonsUI()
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
                    val results = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("results")
                    if (results != null && results.length() > 0) {
                        activatePro()
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "🎉 Modo PRO ativado!", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun openMercadoPagoCheckout() {
        val token = getMpToken()
        if (token.isBlank()) return
        hasCheckedProOnSession = false
        Toast.makeText(this, "Abrindo Mercado Pago...", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val conn = (URL("https://api.mercadopago.com/checkout/preferences").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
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
                    val initPoint = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("init_point", "")
                    if (initPoint.isNotBlank()) {
                        runOnUiThread {
                            CustomTabsIntent.Builder().build().launchUrl(this@MainActivity, Uri.parse(initPoint))
                        }
                    }
                }
            } catch (_: Exception) {}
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
            val tapHandled = if (!scaleGestureDetector.isInProgress) gestureDetector.onTouchEvent(event) else false
            scaleHandled || tapHandled || true
        }
    }

    private fun triggerFocusAndMetering(x: Float, y: Float, lockFocus: Boolean) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val flags = if (isForce30FpsLock) FocusMeteringAction.FLAG_AF else (FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
        val actionBuilder = FocusMeteringAction.Builder(point, flags)

        if (lockFocus) {
            actionBuilder.disableAutoCancel()
            isFocusLocked = true
            focusRingDrawable.setStroke(6, Color.parseColor("#FF6D00"))
        } else {
            actionBuilder.setAutoCancelDuration(5, TimeUnit.SECONDS)
            isFocusLocked = false
            focusRingDrawable.setStroke(5, Color.parseColor("#FFD600"))
        }

        uiHandler.removeCallbacks(hideFocusRingRunnable)
        val ringRadius = focusRingView.layoutParams.width / 2f
        focusRingView.x = x - ringRadius
        focusRingView.y = y - ringRadius
        focusRingView.visibility = View.VISIBLE
        cam.cameraControl.startFocusAndMetering(actionBuilder.build())
        if (!lockFocus) uiHandler.postDelayed(hideFocusRingRunnable, 1500)
    }

    private fun checkAndRequestPermissions() {
        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (camGranted && micGranted) {
            initCameraProvider()
        } else {
            requestPermissionsLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun startNdiStream() {
        try { adView?.pause() } catch (_: Exception) {}
        adContainer.visibility = View.GONE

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
            acquire(4 * 60 * 60 * 1000L)
        }

        val deviceName = "${Build.MODEL}-NDIFlash"
        if (ndiSender.nativeInit(deviceName)) {
            isStreaming = true
            camFramesInWindow = 0
            ndiFramesInWindow = 0
            currentCamFps = 0
            currentNdiFps = 0
            bytesSentInWindow = 0L
            currentBitrateMbps = 0f
            lastTallyMask = -1
            lastHudTextUpdateMs = 0L
            lastFpsTime = System.currentTimeMillis()
            lastBitrateTime = lastFpsTime
            lastPacerTimestampNs = 0L
            pacerCarryNs = 0L
            avgSendTimeMs = 0f

            updateButtonsUI()
            bindCameraUseCases()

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

        bindCameraUseCases()

        if (!isProUser) {
            adContainer.visibility = View.VISIBLE
            try { adView?.resume() } catch (_: Exception) {}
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
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val samplesPerFrame = 2048
            val bufferSizeInBytes = maxOf(minBufSize, samplesPerFrame * 2 * 2)

            val recorder = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, sampleRate, channelConfig, audioFormat, bufferSizeInBytes)
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return
            }

            audioRecord = recorder
            isAudioCapturing = true
            recorder.startRecording()

            audioThread = Thread {
                val pcmBuffer = ShortArray(samplesPerFrame)
                while (isAudioCapturing && isStreaming && !isMicMuted) {
                    val readSamples = try { recorder.read(pcmBuffer, 0, samplesPerFrame) } catch (_: Exception) { -1 }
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

        if (now - lastHudTextUpdateMs >= 950L) {
            lastHudTextUpdateMs = now
            val resLabel = if (actualOutWidth > 0 && actualOutHeight > 0) {
                "${actualOutWidth}x${actualOutHeight}"
            } else {
                "${selectedResolution.width}x${selectedResolution.height}"
            }
            val proSuffix = if (isProUser) " [PRO]" else ""
            val coolSuffix = if (effFps < targetFps) " ❄️$effFps" else ""
            val standbyLabel = if (connections == 0) " | STANDBY" else ""

            val batLvl = telemetryHelper.batteryLevel
            val batTemp = String.format(Locale.US, "%.1f°C", telemetryHelper.batteryTempCelsius)
            val thermal = telemetryHelper.currentThermalStatusText
            val encMs = String.format(Locale.US, "%.1fms", avgSendTimeMs)
            val rangeStr = activeSensorFpsRange?.let { "[${it.lower}-${it.upper}]" } ?: ""
            val lockTag = if (isForce30FpsLock) " 🔒" else ""

            if (isEcoMode) {
                tvEcoStatus.text = "⚡ MODO ECO (GPU OFF) | $resLabel\n" +
                        "Cam: $currentCamFps | NDI: $currentNdiFps/$effFps $rangeStr$lockTag\n" +
                        "Enc: $encMs | Recv: $connections$standbyLabel\n" +
                        "Bat: $batLvl% ($batTemp - $thermal)\n\n" +
                        "Toque na tela para restaurar."
            } else if (!isCleanFeed) {
                tvStatus.text = "ON: ${Build.MODEL}$proSuffix ($resLabel) | $ndiVersionShort\n" +
                        "Cam: $currentCamFps | NDI: $currentNdiFps/$targetFps$coolSuffix $rangeStr$lockTag | Enc: $encMs$standbyLabel\n" +
                        "Bat: $batLvl% ($batTemp) | Termal: $thermal | Recv: $connections"
            }
        }

        if (tallyMask != lastTallyMask) {
            lastTallyMask = tallyMask
            val onProgram = (tallyMask and 1) != 0
            val onPreview = (tallyMask and 2) != 0
            when {
                onProgram -> {
                    tallyBorderDrawable.setStroke(18, Color.parseColor("#E53935"))
                    tvTallyBadge.visibility = View.VISIBLE
                    tvTallyBadge.text = "PGM"
                    tvTallyBadge.setBackgroundColor(Color.parseColor("#E53935"))
                }
                onPreview -> {
                    tallyBorderDrawable.setStroke(18, Color.parseColor("#43A047"))
                    tvTallyBadge.visibility = View.VISIBLE
                    tvTallyBadge.text = "PVW"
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
     * Consulta caracteristicas reais da lente ativa (frontal ou traseira):
     * ranges de FPS, suporte a manual exposure (1/33s), faixa ISO e compensacao EV.
     */
    private fun queryActiveLensCharacteristicsAndFps(desiredFps: Int): Range<Int>? {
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

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                lensSupportsManualSensor = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
                chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { lensIsoRange = it }
                chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { lensExposureRangeNs = it }
                chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { lensAeCompRange = it }

                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null

                // 1) Range FIXO exato [desired, desired] (ex: [30, 30] CFR!)
                ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }?.let { return it }

                // 2) Menor range FIXO acima do alvo (ex: [30, 30] para alvo 24)
                ranges.filter { it.lower == it.upper && it.upper >= desiredFps }
                    .minByOrNull { it.upper }
                    ?.let { return it }

                // 3) Range variavel com upper == desired e MAIOR piso (lower) possivel
                ranges.filter { it.upper == desiredFps }
                    .maxByOrNull { it.lower }
                    ?.let { return it }

                // 4) Menor teto >= desired com maior piso possivel
                ranges.filter { it.upper >= desiredFps }
                    .minWithOrNull(compareBy<Range<Int>> { it.upper }.thenByDescending { it.lower })
                    ?.let { return it }

                return ranges.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
            }
            null
        } catch (e: Exception) {
            Log.w("NdiCamera", "Erro ao consultar CameraCharacteristics", e)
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

        val fpsRange = queryActiveLensCharacteristicsAndFps(getEffectiveFps())
        activeSensorFpsRange = fpsRange
        updateExposureLabel()

        val targetSize = Size(selectedResolution.width, selectedResolution.height)
        val analysisSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    targetSize,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        // Preview ultra-leve em 640x360 -> reduz carga do ISP na camera frontal do A14 em ate 75%!
        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 360),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .build()

        val useCases = mutableListOf<UseCase>()

        // 1. Preview (desligado no Modo Eco para liberar 100% do ISP/GPU!)
        if (!isEcoMode) {
            val previewBuilder = Preview.Builder()
                .setResolutionSelector(previewSelector)
            applyCamera2Fast30FpsOptions(Camera2Interop.Extender(previewBuilder), fpsRange)
            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            useCases.add(preview)
        }

        // 2. ImageAnalysis (ligado apenas durante a transmissao NDI)
        if (isStreaming) {
            val imageAnalysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(analysisSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            applyCamera2Fast30FpsOptions(Camera2Interop.Extender(imageAnalysisBuilder), fpsRange)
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
                camera = provider.bindToLifecycle(this, cameraSelector, *useCases.toTypedArray())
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
            Log.e("NdiCamera", "Erro ao vincular CameraX", e)
        }
    }

    /**
     * Configuracao Camera2 agressiva para Samsung Galaxy A14 (especialmente camera frontal):
     * - CONTROL_CAPTURE_INTENT_VIDEO_RECORD: tira o ISP da Samsung do modo selfie/foto lento (24fps)
     * - Desliga Face Detection, OIS, EIS, filtros de ruido/nitidez/tonemap pesados
     * - Se "Trava 30FPS" estiver ligada: fixa exposicao em <= 1/33s (30ms) para impedir queda de FPS no escuro!
     */
    @SuppressLint("UnsafeOptInUsageError")
    private fun <T> applyCamera2Fast30FpsOptions(ext: Camera2Interop.Extender<T>, fpsRange: Range<Int>?) {
        ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
        )
        if (fpsRange != null) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }

        // Desliga recursos pesados do ISP que derrubam FPS na camera frontal do A14
        ext.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF)
        ext.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        ext.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        ext.setCaptureRequestOption(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_FAST)
        ext.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
        ext.setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_FAST)
        ext.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ)

        if (isForce30FpsLock) {
            if (lensSupportsManualSensor) {
                // Trava fisicamente exposicao em ~1/33s (30ms) para captar maximo de luz SEM cair abaixo de 30 FPS!
                val effFps = getEffectiveFps()
                val desiredExpNs = (1_000_000_000L / effFps) - 3_333_333L // ~30.0ms para 30 FPS
                val clampedExpNs = desiredExpNs.coerceIn(lensExposureRangeNs.lower, lensExposureRangeNs.upper)
                val frameDurationNs = 1_000_000_000L / effFps
                val clampedIso = computeSelectedIso().coerceIn(lensIsoRange.lower, lensIsoRange.upper)

                ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                ext.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExpNs)
                ext.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
                ext.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            } else {
                // Sensor frontal LIMITED/LEGACY: reduz EV para forcar o AE a encurtar o shutter e manter 30 FPS
                ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, computeSelectedEv())
            }
        }
    }

    private fun processFrame(image: ImageProxy) {
        try {
            if (!isStreaming) return

            camFramesInWindow++

            val effFps = getEffectiveFps()
            val imgTimestampNs = image.imageInfo.timestamp

            // So aplica frame pacer quando o sensor opera ACIMA do FPS escolhido
            val sensorUpper = activeSensorFpsRange?.upper ?: effFps
            if (sensorUpper > effFps) {
                val targetPeriodNs = 1_000_000_000L / effFps
                if (lastPacerTimestampNs != 0L) {
                    val deltaNs = (imgTimestampNs - lastPacerTimestampNs).coerceIn(0L, 200_000_000L)
                    pacerCarryNs += deltaNs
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

            val srcW = image.width
            val srcH = image.height
            val targetW = selectedResolution.width
            val targetH = selectedResolution.height
            val outW = if (targetW < srcW) (targetW and 3.inv()) else (srcW and 1.inv())
            val outH = if (targetH < srcH) (targetH and 3.inv()) else (srcH and 1.inv())
            actualOutWidth = outW
            actualOutHeight = outH

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val t0 = System.nanoTime()
            val actuallySent = ndiSender.nativeSendFrameYUV420888(
                yPlane.buffer, yPlane.rowStride,
                uPlane.buffer, uPlane.rowStride, uPlane.pixelStride,
                vPlane.buffer, vPlane.rowStride, vPlane.pixelStride,
                srcW, srcH, targetW, targetH,
                effFps * 1000, 1000, isMirror
            )
            val sendMs = (System.nanoTime() - t0) / 1_000_000f

            if (actuallySent) {
                ndiFramesInWindow++
                avgSendTimeMs = if (avgSendTimeMs == 0f) sendMs else (avgSendTimeMs * 0.85f + sendMs * 0.15f)
                bytesSentInWindow += (outW * outH * 3 / 2).toLong()
            }

            val currentTime = System.currentTimeMillis()
            val elapsedFpsMs = currentTime - lastFpsTime
            if (elapsedFpsMs >= 1000L) {
                currentCamFps = ((camFramesInWindow * 1000L) / elapsedFpsMs).toInt()
                currentNdiFps = ((ndiFramesInWindow * 1000L) / elapsedFpsMs).toInt()
                camFramesInWindow = 0
                ndiFramesInWindow = 0
                lastFpsTime = currentTime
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

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
        telemetryHelper.stopMonitoring()
        if (isStreaming) stopNdiStream() else releaseLocks()
        try { adView?.destroy() } catch (_: Exception) {}
        cameraExecutor.shutdown()
    }
}
