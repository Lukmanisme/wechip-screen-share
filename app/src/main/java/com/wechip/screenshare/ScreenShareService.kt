package com.wechip.screenshare

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ShareStateBus {
    interface Listener {
        fun onStateChanged(running: Boolean, statusText: String, logLine: String?)
        fun onAccessChanged(enabled: Boolean)
    }

    @Volatile
    var isRunning = false
    @Volatile
    var currentStatus = "Siap pairing"

    private val listeners = mutableSetOf<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun register(listener: Listener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
        listener.onStateChanged(isRunning, currentStatus, null)
        listener.onAccessChanged(RemoteAccessibilityService.instance != null)
    }

    fun unregister(listener: Listener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    fun update(running: Boolean, status: String, log: String? = null) {
        isRunning = running
        currentStatus = status
        mainHandler.post {
            synchronized(listeners) {
                listeners.forEach { it.onStateChanged(running, status, log) }
            }
        }
    }

    fun notifyAccessChanged(enabled: Boolean) {
        mainHandler.post {
            synchronized(listeners) {
                listeners.forEach { it.onAccessChanged(enabled) }
            }
        }
    }
}

class ScreenShareService : Service() {

    companion object {
        const val ACTION_START = "com.wechip.screenshare.START"
        const val ACTION_STOP = "com.wechip.screenshare.STOP"
        const val ACTION_SEND_CLIPBOARD = "com.wechip.screenshare.SEND_CLIPBOARD"
        const val EXTRA_WS_URL = "ws_url"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "wechip_screen_share"
        private const val NOTIF_ID = 8140
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    @Volatile
    private var encoding = false
    private var encoderThread: Thread? = null
    private var currentEncW = 0
    private var currentEncH = 0
    private var displayListenerRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || mediaProjection == null || webSocket == null) return
            val (sw, sh) = getPhysicalScreenSize()
            val (newW, newH) = computeEncoderSize(sw, sh)
            if (newW != currentEncW || newH != currentEncH) {
                ShareStateBus.update(true, "Terhubung (Terkunci)", "Orientasi berubah: ${newW}x${newH}")
                sendHello(webSocket, sw, sh)
                restartEncoder(sw, sh)
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            ShareStateBus.update(false, "Dihentikan oleh sistem", "MediaProjection dihentikan")
            stopEverything()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                sendByeAndStop()
                return START_NOT_STICKY
            }
            ACTION_SEND_CLIPBOARD -> {
                sendCurrentClipboard()
                return START_STICKY
            }
            ACTION_START -> {
                val wsUrl = intent.getStringExtra(EXTRA_WS_URL)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (wsUrl.isNullOrBlank() || resultCode != Activity.RESULT_OK || resultData == null) {
                    ShareStateBus.update(false, "Gagal memulai capture", "Parameter izin layar tidak lengkap")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat()
                startSession(wsUrl, resultCode, resultData)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "WeCHIP Screen Share",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenShareService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WeCHIP Screen Share Aktif")
            .setContentText("Layar HP sedang dibagikan ke portal")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startSession(wsUrl: String, resultCode: Int, resultData: Intent) {
        stopCaptureOnly()
        ShareStateBus.update(true, "Menghubungkan ke WeCHIP...", "Connect: $wsUrl")

        val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projMgr.getMediaProjection(resultCode, resultData)?.apply {
            registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        }
        if (mediaProjection == null) {
            ShareStateBus.update(false, "MediaProjection gagal", "Tidak bisa mendapatkan sesi layar")
            stopSelf()
            return
        }

        val req = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val (sw, sh) = getPhysicalScreenSize()
                sendHello(webSocket, sw, sh)
                ShareStateBus.update(true, "Terhubung & Streaming", "WebSocket terhubung")
                registerDisplayListener()
                startEncoder(sw, sh)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleControlMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ShareStateBus.update(false, "Terputus ($reason)", "Sesi selesai: $reason")
                stopEverything()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ShareStateBus.update(false, "Koneksi gagal", "Error: ${t.message}")
                stopEverything()
            }
        })
    }

    private fun sendHello(ws: WebSocket?, sw: Int, sh: Int) {
        val hello = JSONObject().apply {
            put("type", "hello")
            put("name", Build.MODEL ?: "Android")
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("width", sw)
            put("height", sh)
            put("rotation", 0)
        }
        ws?.send(hello.toString())
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    private fun getPhysicalScreenSize(): Pair<Int, Int> {
        val raw = RemoteAccessibilityService.instance?.getScreenSize()
            ?: (resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels)
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val isLandscape = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270 ||
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val low = min(raw.first, raw.second)
        val high = max(raw.first, raw.second)
        return if (isLandscape) (high to low) else (low to high)
    }

    private fun computeEncoderSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        val maxDim = 1600.0
        val scale = if (max(srcW, srcH) > maxDim) maxDim / max(srcW, srcH) else 1.0
        val w = (((srcW * scale) / 16.0).roundToInt() * 16).coerceAtLeast(320)
        val h = (((srcH * scale) / 16.0).roundToInt() * 16).coerceAtLeast(320)
        return w to h
    }

    private fun restartEncoder(screenW: Int, screenH: Int) {
        stopEncoderOnly()
        startEncoder(screenW, screenH)
    }

    private fun startEncoder(screenW: Int, screenH: Int) {
        val (encW, encH) = computeEncoderSize(screenW, screenH)
        currentEncW = encW
        currentEncH = encH
        val density = resources.displayMetrics.densityDpi

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()

        mediaCodec = codec
        inputSurface = surface
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "WechipScreenShare",
            encW,
            encH,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        encoding = true
        encoderThread = Thread({ drainCodecLoop(codec) }, "WechipH264Drain").apply { start() }
    }

    private fun drainCodecLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (encoding) {
            try {
                val outIdx = codec.dequeueOutputBuffer(info, 25_000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val pktType: Byte = when {
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> 0x01
                            (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 -> 0x02
                            else -> 0x03
                        }
                        val ws = webSocket
                        if (ws != null && (pktType != 0x03.toByte() || ws.queueSize() < 1_500_000)) {
                            val packet = ByteArray(info.size + 1)
                            packet[0] = pktType
                            outBuf.get(packet, 1, info.size)
                            ws.send(packet.toByteString(0, packet.size))
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
            } catch (_: IllegalStateException) {
                break
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun handleControlMessage(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        val acc = RemoteAccessibilityService.instance
        when (msg.optString("type")) {
            "paired" -> ShareStateBus.update(true, "Terhubung (Terkunci)", msg.optString("message"))
            "error" -> {
                val err = msg.optString("message", "Pairing ditolak")
                ShareStateBus.update(false, err, err)
                stopEverything()
            }
            "bye" -> {
                ShareStateBus.update(false, "Diputuskan oleh portal", "Disconnect dari portal")
                stopEverything()
            }
            "request_keyframe" -> {
                try {
                    val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                    mediaCodec?.setParameters(b)
                } catch (_: Exception) {}
            }
            "touch" -> acc?.handleTouch(
                msg.optString("action"),
                msg.optDouble("x", 0.5),
                msg.optDouble("y", 0.5)
            )
            "scroll" -> acc?.handleScroll(
                msg.optDouble("x", 0.5),
                msg.optDouble("y", 0.5),
                msg.optInt("dx", 0),
                msg.optInt("dy", 0)
            )
            "text" -> acc?.handleText(msg.optString("text"))
            "key" -> acc?.handleKey(msg.optString("code"))
            "clipboard_set" -> {
                val clipText = msg.optString("text")
                val pasteNow = msg.optBoolean("paste", false)
                if (acc != null) {
                    acc.setClipboard(clipText, pasteNow)
                } else {
                    Handler(Looper.getMainLooper()).post {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("WeCHIP", clipText))
                    }
                }
            }
            "clipboard_get" -> sendCurrentClipboard()
        }
    }

    private fun sendCurrentClipboard() {
        val accText = RemoteAccessibilityService.instance?.readClipboard() ?: ""
        val clipText = accText.ifEmpty {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString() ?: ""
            } else {
                ""
            }
        }
        val payload = JSONObject().apply {
            put("type", "clipboard")
            put("text", clipText)
        }
        webSocket?.send(payload.toString())
    }

    private fun sendByeAndStop() {
        try {
            webSocket?.send(JSONObject().put("type", "bye").toString())
        } catch (_: Exception) {}
        ShareStateBus.update(false, "Disconnected", "Sesi diputuskan dari HP")
        stopEverything()
    }

    private fun stopEncoderOnly() {
        encoding = false
        try {
            encoderThread?.join(500)
        } catch (_: InterruptedException) {}
        encoderThread = null

        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null

        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        currentEncW = 0
        currentEncH = 0
    }

    private fun stopCaptureOnly() {
        unregisterDisplayListener()
        stopEncoderOnly()

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null
    }

    private fun stopEverything() {
        stopCaptureOnly()
        try {
            webSocket?.close(1000, "closed")
        } catch (_: Exception) {}
        webSocket = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        stopCaptureOnly()
        super.onDestroy()
    }
}
