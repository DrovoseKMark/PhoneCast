package com.phonecast.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.phonecast.app.START"
        const val ACTION_STOP = "com.phonecast.app.STOP"
        const val ACTION_STATUS = "com.phonecast.app.STATUS"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_MODE = "mode"

        const val EXTRA_STATUS_RUNNING = "running"
        const val EXTRA_STATUS_MESSAGE = "message"

        private const val CHANNEL_ID = "phonecast_stream"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var webSocket: WebSocket? = null

    private val stopping = AtomicBoolean(false)
    private val maxSidePx = AtomicInteger(960)
    private val jpegQuality = AtomicInteger(74)
    private val targetFps = AtomicInteger(30)
    private val lastFrameMs = AtomicLong(0L)

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var screenDensity = 320

    private var currentHost = ""
    private var currentPort = 8765
    private var currentToken = ""
    private var currentMode = "lan"

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopStreaming("Захват экрана остановлен системой")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopStreaming("Трансляция остановлена")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                currentHost = intent.getStringExtra(EXTRA_HOST) ?: "127.0.0.1"
                currentPort = intent.getIntExtra(EXTRA_PORT, 8765)
                currentToken = intent.getStringExtra(EXTRA_TOKEN) ?: ""
                currentMode = intent.getStringExtra(EXTRA_MODE) ?: "lan"

                if (resultCode != Activity.RESULT_OK || resultData == null || currentToken.isEmpty()) {
                    stopStreaming("Не удалось получить разрешение на захват экрана")
                    return START_NOT_STICKY
                }

                startForegroundCompat("Подключение к $currentHost:$currentPort...")
                stopping.set(false)
                isRunning = true
                broadcastStatus(true, "Подключение к ноутбуку...")

                handlerThread = HandlerThread("PhoneCastCapture").apply { start() }
                handler = Handler(handlerThread!!.looper)

                updateScreenMetrics()
                val projectionManager =
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
                mediaProjection?.registerCallback(projectionCallback, handler)

                connectWebSocket()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Трансляция экрана PhoneCast",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("PhoneCast — трансляция активна")
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopPending)
            .build()
    }

    private fun updateScreenMetrics() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels.coerceAtLeast(320)
        screenHeight = metrics.heightPixels.coerceAtLeast(320)
        screenDensity = metrics.densityDpi.coerceAtLeast(160)
    }

    private fun connectWebSocket() {
        val url = "ws://$currentHost:$currentPort/ws?token=$currentToken&mode=$currentMode"
        val request = Request.Builder().url(url).build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val hello = JSONObject().apply {
                    put("type", "hello")
                    put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                    put("android", Build.VERSION.RELEASE)
                    put("width", screenWidth)
                    put("height", screenHeight)
                    put("mode", currentMode)
                }
                webSocket.send(hello.toString())

                val modeLabel = if (currentMode == "usb") "USB-кабель" else currentHost
                broadcastStatus(true, "Идёт трансляция ($modeLabel)")
                startVirtualDisplay()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "config" -> {
                            val newMax = obj.optInt("maxSize", maxSidePx.get()).coerceIn(480, 1440)
                            val newQuality = obj.optInt("quality", jpegQuality.get()).coerceIn(35, 95)
                            val newFps = obj.optInt("fps", targetFps.get()).coerceIn(5, 60)
                            val resizeNeeded = newMax != maxSidePx.get()
                            maxSidePx.set(newMax)
                            jpegQuality.set(newQuality)
                            targetFps.set(newFps)
                            if (resizeNeeded) {
                                handler?.post { recreateVirtualDisplay() }
                            }
                        }
                        "ping" -> {
                            val pong = JSONObject().apply {
                                put("type", "pong")
                                put("t", obj.optLong("t", 0L))
                            }
                            webSocket.send(pong.toString())
                        }
                        "stop" -> {
                            stopStreaming(obj.optString("reason", "Ноутбук завершил трансляцию"))
                        }
                    }
                } catch (_: Exception) {
                    // ignore malformed control message
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!stopping.get()) {
                    stopStreaming("Ошибка связи: ${t.localizedMessage ?: "соединение потеряно"}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!stopping.get()) {
                    stopStreaming(if (reason.isNotBlank()) reason else "Соединение закрыто")
                }
            }
        })
    }

    private fun computeCaptureSize(): Pair<Int, Int> {
        val maxSide = maxSidePx.get()
        val largest = maxOf(screenWidth, screenHeight).toFloat()
        val scale = if (largest > maxSide) maxSide / largest else 1f
        val w = ((screenWidth * scale).toInt() / 2) * 2
        val h = ((screenHeight * scale).toInt() / 2) * 2
        return Pair(w.coerceAtLeast(320), h.coerceAtLeast(320))
    }

    private fun startVirtualDisplay() {
        val projection = mediaProjection ?: return
        val (capW, capH) = computeCaptureSize()

        imageReader?.close()
        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        val jpegOut = ByteArrayOutputStream(128 * 1024)

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                if (stopping.get()) return@setOnImageAvailableListener
                val ws = webSocket ?: return@setOnImageAvailableListener
                // Backpressure: skip frame if socket send buffer is congested
                if (ws.queueSize() > 512 * 1024) return@setOnImageAvailableListener

                val now = System.currentTimeMillis()
                val minInterval = (1000L / targetFps.get().coerceAtLeast(5))
                if (now - lastFrameMs.get() < minInterval) return@setOnImageAvailableListener
                lastFrameMs.set(now)

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width

                val paddedBitmap = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                paddedBitmap.copyPixelsFromBuffer(buffer)

                val finalBitmap = if (rowPadding == 0) {
                    paddedBitmap
                } else {
                    Bitmap.createBitmap(paddedBitmap, 0, 0, image.width, image.height).also {
                        paddedBitmap.recycle()
                    }
                }

                jpegOut.reset()
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.get(), jpegOut)
                finalBitmap.recycle()

                ws.send(jpegOut.toByteArray().toByteString())
            } catch (_: Exception) {
                // skip bad frame
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay?.release()
        virtualDisplay = projection.createVirtualDisplay(
            "PhoneCastDisplay",
            capW,
            capH,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            handler
        )
    }

    private fun recreateVirtualDisplay() {
        if (stopping.get() || mediaProjection == null) return
        updateScreenMetrics()
        startVirtualDisplay()
    }

    private fun stopStreaming(reason: String) {
        if (!stopping.compareAndSet(false, true)) return
        isRunning = false

        try {
            webSocket?.close(1000, reason)
        } catch (_: Exception) {
        }
        webSocket = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        handlerThread?.quitSafely()
        handlerThread = null
        handler = null

        broadcastStatus(false, reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun broadcastStatus(running: Boolean, message: String) {
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_RUNNING, running)
            putExtra(EXTRA_STATUS_MESSAGE, message)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        stopStreaming("Сервис завершён")
        super.onDestroy()
    }
}
