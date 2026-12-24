package com.phonecast.app

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.phonecast.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(900, TimeUnit.MILLISECONDS)
        .readTimeout(900, TimeUnit.MILLISECONDS)
        .build()

    private var pendingHost: String? = null
    private var pendingPort: Int = 8765
    private var pendingToken: String? = null
    private var pendingMode: String = "lan"

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = intent?.getBooleanExtra(ScreenCaptureService.EXTRA_STATUS_RUNNING, false) ?: false
            val message = intent?.getStringExtra(ScreenCaptureService.EXTRA_STATUS_MESSAGE) ?: ""
            updateUi(running, message)
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Continue regardless; notification is optional on some ROMs
        }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchQrScanner()
            } else {
                Toast.makeText(this, "Нужен доступ к камере для сканирования QR-кода", Toast.LENGTH_LONG).show()
            }
        }

    private val qrScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val payload = QrPayload.parse(raw)
        if (payload == null) {
            Toast.makeText(this, "Это не QR-код PhoneCast", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        binding.portInput.setText(payload.port.toString())
        binding.tokenInput.setText(payload.token)
        probeAndConnect(payload)
    }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                val host = pendingHost ?: return@registerForActivityResult
                val token = pendingToken ?: return@registerForActivityResult
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, res.resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, res.data)
                    putExtra(ScreenCaptureService.EXTRA_HOST, host)
                    putExtra(ScreenCaptureService.EXTRA_PORT, pendingPort)
                    putExtra(ScreenCaptureService.EXTRA_TOKEN, token)
                    putExtra(ScreenCaptureService.EXTRA_MODE, pendingMode)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(this, serviceIntent)
                } else {
                    startService(serviceIntent)
                }
            } else {
                updateUi(false, "Разрешение на захват экрана отменено")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.scanQrButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                launchQrScanner()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        binding.stopButton.setOnClickListener {
            val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            }
            startService(stopIntent)
        }

        binding.manualConnectButton.setOnClickListener {
            val host = binding.hostInput.text?.toString()?.trim().orEmpty()
            val port = binding.portInput.text?.toString()?.trim()?.toIntOrNull() ?: 8765
            val token = binding.tokenInput.text?.toString()?.trim().orEmpty()
            if (host.isEmpty() || token.length < 4) {
                Toast.makeText(this, "Введите IP ноутбука и код с экрана", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            probeAndConnect(QrPayload(port = port, token = token, hosts = listOf(host), usb = host == "127.0.0.1"))
        }

        updateUi(ScreenCaptureService.isRunning, if (ScreenCaptureService.isRunning) "Трансляция активна" else "")
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ScreenCaptureService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Наведите камеру на QR-код в PhoneCast на ноутбуке")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrScannerLauncher.launch(options)
    }

    private fun probeAndConnect(payload: QrPayload) {
        binding.statusTitle.text = "Поиск ноутбука..."
        binding.statusSubtitle.text = "Проверяем подключение (USB-туннель и сеть)..."
        binding.scanQrButton.isEnabled = false
        binding.manualConnectButton.isEnabled = false

        scope.launch {
            val found = withContext(Dispatchers.IO) {
                for (host in payload.hosts) {
                    val url = "http://$host:${payload.port}/ping?token=${payload.token}"
                    try {
                        val req = Request.Builder().url(url).get().build()
                        probeClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val body = resp.body?.string().orEmpty()
                                val json = JSONObject(body)
                                if (json.optBoolean("ok", false)) {
                                    val mode = if (host == "127.0.0.1") "usb" else "lan"
                                    return@withContext Triple(host, json.optString("name", host), mode)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // try next host
                    }
                }
                null
            }

            binding.scanQrButton.isEnabled = true
            binding.manualConnectButton.isEnabled = true

            if (found == null) {
                updateUi(
                    false,
                    "Не удалось достучаться до ноутбука. Проверьте USB-кабель (Отладка по USB или USB-модем) или один Wi-Fi."
                )
                return@launch
            }

            val (host, name, mode) = found
            pendingHost = host
            pendingPort = payload.port
            pendingToken = payload.token
            pendingMode = mode
            binding.hostInput.setText(host)

            val modeLabel = if (mode == "usb") "USB-кабель" else host
            binding.statusTitle.text = "Найден $name"
            binding.statusSubtitle.text = "Подключение через $modeLabel. Разрешите захват экрана..."

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    private fun updateUi(running: Boolean, message: String) {
        if (running) {
            binding.statusTitle.text = "Трансляция идёт"
            binding.statusSubtitle.text = message.ifBlank { "Экран телефона передаётся на ноутбук" }
            binding.scanQrButton.visibility = View.GONE
            binding.stopButton.visibility = View.VISIBLE
        } else {
            binding.statusTitle.text = "Готов к подключению"
            binding.statusSubtitle.text = message.ifBlank {
                "Подключите телефон к ноутбуку по USB-кабелю и отсканируйте QR-код на экране PhoneCast."
            }
            binding.scanQrButton.visibility = View.VISIBLE
            binding.stopButton.visibility = View.GONE
        }
    }
}
