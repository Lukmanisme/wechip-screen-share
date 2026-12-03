package com.wechip.screenshare

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.wechip.screenshare.databinding.ActivityMainBinding
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity(), ShareStateBus.Listener {

    private lateinit var binding: ActivityMainBinding
    private var pendingWsUrl: String? = null

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        if (!raw.isNullOrBlank()) {
            handleScannedPayload(raw)
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val wsUrl = pendingWsUrl
        pendingWsUrl = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null && !wsUrl.isNullOrBlank()) {
            val svcIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_WS_URL, wsUrl)
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, svcIntent)
        } else {
            Toast.makeText(this, "Izin Screen Capture dibatalkan", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshShizukuUi() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshShizukuUi() }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        runOnUiThread { refreshShizukuUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecorder()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        showLastCrashIfAny()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnShizuku.setOnClickListener {
            handleShizukuAction()
        }

        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        refreshShizukuUi()

        binding.btnScanQr.setOnClickListener {
            val opts = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Arahkan ke QR Code di WeCHIP Portal")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            qrLauncher.launch(opts)
        }

        binding.btnDisconnect.setOnClickListener {
            startService(Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_STOP
            })
        }

        binding.btnSyncClipboard.setOnClickListener {
            startService(Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_SEND_CLIPBOARD
            })
            Toast.makeText(this, "Clipboard dikirim ke laptop", Toast.LENGTH_SHORT).show()
        }

        handleDeepLink(intent)
    }

    private fun installCrashRecorder() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = android.util.Log.getStackTraceString(throwable).take(1500)
                getSharedPreferences("wechip_crash", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_trace", "${thread.name}: $trace")
                    .commit()
            } catch (_: Throwable) {}
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun showLastCrashIfAny() {
        val prefs = getSharedPreferences("wechip_crash", Context.MODE_PRIVATE)
        val trace = prefs.getString("last_trace", null) ?: return
        binding.tvLog.text = "Log crash terakhir:\n$trace"
        prefs.edit().remove("last_trace").apply()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    override fun onStart() {
        super.onStart()
        ShareStateBus.register(this)
        refreshShizukuUi()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuBinderListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        super.onDestroy()
    }

    private fun refreshShizukuUi() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!alive) {
            binding.tvShizukuStatus.text = "Layar Mati (Shizuku): Belum Aktif (opsional)"
            binding.tvShizukuStatus.setTextColor(0xFF93A1C2.toInt())
            binding.btnShizuku.text = "Buka / Pasang Shizuku"
            return
        }
        val granted = try {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (granted) {
            binding.tvShizukuStatus.text = "Layar Mati (Shizuku): Aktif ✓"
            binding.tvShizukuStatus.setTextColor(0xFF86EFAC.toInt())
            binding.btnShizuku.text = "Shizuku Sudah Siap"
        } else {
            binding.tvShizukuStatus.text = "Layar Mati (Shizuku): Perlu Izin"
            binding.tvShizukuStatus.setTextColor(0xFFFCD34D.toInt())
            binding.btnShizuku.text = "Izinkan Shizuku"
        }
    }

    private fun handleShizukuAction() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (alive) {
            val granted = try {
                !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
            if (granted) {
                Toast.makeText(this, "Shizuku sudah aktif & diizinkan", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                Shizuku.requestPermission(1001)
            } catch (t: Throwable) {
                Toast.makeText(this, "Gagal minta izin Shizuku: ${t.message}", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            startActivity(launch)
        } else {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
        }
    }

    override fun onStop() {
        ShareStateBus.unregister(this)
        super.onStop()
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "wechipshare" && data.host == "pair") {
            val wsParam = data.getQueryParameter("ws")
            val serverParam = data.getQueryParameter("server")
            val token = data.getQueryParameter("token")
            if (!token.isNullOrBlank()) {
                val wsUrl = when {
                    !wsParam.isNullOrBlank() -> "$wsParam?token=${Uri.encode(token)}"
                    !serverParam.isNullOrBlank() -> buildWsFromServer(serverParam, token)
                    else -> null
                }
                if (wsUrl != null) {
                    beginScreenCapture(wsUrl)
                }
            }
        }
    }

    private fun handleScannedPayload(raw: String) {
        val uri = try {
            Uri.parse(raw.trim())
        } catch (_: Exception) {
            null
        }

        val wsUrl = when {
            uri?.scheme == "wechipshare" && uri.host == "pair" -> {
                val ws = uri.getQueryParameter("ws")
                val server = uri.getQueryParameter("server")
                val token = uri.getQueryParameter("token") ?: ""
                when {
                    !ws.isNullOrBlank() && token.isNotBlank() -> "$ws?token=${Uri.encode(token)}"
                    !server.isNullOrBlank() && token.isNotBlank() -> buildWsFromServer(server, token)
                    else -> null
                }
            }
            uri?.scheme in listOf("http", "https") -> {
                val token = uri?.getQueryParameter("token")
                val host = uri?.authority
                if (!token.isNullOrBlank() && !host.isNullOrBlank()) {
                    val wsScheme = if (uri.scheme == "https") "wss" else "ws"
                    "$wsScheme://$host/screen-share/ws/device?token=${Uri.encode(token)}"
                } else {
                    null
                }
            }
            else -> null
        }

        if (wsUrl == null) {
            Toast.makeText(this, "QR Code tidak valid untuk WeCHIP", Toast.LENGTH_LONG).show()
            return
        }
        beginScreenCapture(wsUrl)
    }

    private fun buildWsFromServer(serverUrl: String, token: String): String? {
        val parsed = Uri.parse(serverUrl)
        val host = parsed.authority ?: return null
        val wsScheme = if (parsed.scheme == "https") "wss" else "ws"
        return "$wsScheme://$host/screen-share/ws/device?token=${Uri.encode(token)}"
    }

    private fun beginScreenCapture(wsUrl: String) {
        if (ShareStateBus.isRunning) {
            Toast.makeText(this, "Putuskan sesi aktif dulu sebelum pairing ulang", Toast.LENGTH_SHORT).show()
            return
        }
        pendingWsUrl = wsUrl
        val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projMgr.createScreenCaptureIntent())
    }

    override fun onStateChanged(running: Boolean, statusText: String, logLine: String?) {
        binding.tvStatus.text = "Status: $statusText"
        binding.btnScanQr.visibility = if (running) View.GONE else View.VISIBLE
        binding.btnDisconnect.visibility = if (running) View.VISIBLE else View.GONE
        binding.btnSyncClipboard.visibility = if (running) View.VISIBLE else View.GONE
        if (!logLine.isNullOrBlank()) {
            binding.tvLog.text = logLine
        }
    }

    override fun onAccessChanged(enabled: Boolean) {
        if (enabled) {
            binding.tvAccessStatus.text = "Kontrol Mouse & Keyboard: Aktif ✓"
            binding.tvAccessStatus.setTextColor(0xFF86EFAC.toInt())
        } else {
            binding.tvAccessStatus.text = "Kontrol Mouse & Keyboard: Belum Aktif (hanya mirror)"
            binding.tvAccessStatus.setTextColor(0xFFFCD34D.toInt())
        }
    }
}
