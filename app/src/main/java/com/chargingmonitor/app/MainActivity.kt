package com.chargingmonitor.app

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var tvAccessBadge: TextView
    private lateinit var switchOverlay: Switch
    private lateinit var tvStatus: TextView
    private lateinit var tvWatt: TextView
    private lateinit var tvVoltage: TextView
    private lateinit var tvVbus: TextView
    private lateinit var tvCurrent: TextView
    private lateinit var tvProtocol: TextView
    private lateinit var tvLevelTemp: TextView
    private lateinit var tvSourceHealth: TextView
    private lateinit var tvCycles: TextView
    private lateinit var tvBatteryHealth: TextView
    private lateinit var tvDeviceName: TextView
    private lateinit var tvThermalDebug: TextView

    private var isReceiverRegistered = false
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val bgThread = android.os.HandlerThread("main-battery").apply { start() }
    private val bgHandler = android.os.Handler(bgThread.looper)
    @Volatile private var lastRenderMs = 0L
    @Volatile private var refreshBusy = false
    private val fastUpdateRunnable = object : Runnable {
        override fun run() {
            if (!refreshBusy) {
                refreshBusy = true
                bgHandler.post {
                    try {
                        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        if (sticky != null) {
                            val info = BatteryHelper.getBatteryInfo(this@MainActivity, sticky)
                            uiHandler.post { renderInfo(info) }
                        }
                    } catch (_: Exception) {
                    } finally {
                        refreshBusy = false
                    }
                }
            }
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val shizukuPermissionResultListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Izin Shizuku diberikan", Toast.LENGTH_SHORT).show()
            }
            refreshBatteryFromSticky()
        }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) {
                updateUI(intent)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvAccessBadge = findViewById(R.id.tvAccessBadge)
        switchOverlay = findViewById(R.id.switchOverlay)
        tvStatus = findViewById(R.id.tvStatus)
        tvWatt = findViewById(R.id.tvWatt)
        tvVoltage = findViewById(R.id.tvVoltage)
        tvVbus = findViewById(R.id.tvVbus)
        tvCurrent = findViewById(R.id.tvCurrent)
        tvProtocol = findViewById(R.id.tvProtocol)
        tvLevelTemp = findViewById(R.id.tvLevelTemp)
        tvSourceHealth = findViewById(R.id.tvSourceHealth)
        tvCycles = findViewById(R.id.tvCycles)
        tvBatteryHealth = findViewById(R.id.tvBatteryHealth)
        tvDeviceName = findViewById(R.id.tvDeviceName)
        tvThermalDebug = findViewById(R.id.tvThermalDebug)

        requestNotificationPermissionIfNeeded()
        setupShizuku()

        if (intent?.action == OverlayService.ACTION_TOGGLE) {
            toggleOverlayFromTile()
            finish()
            return
        }

        switchOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                    switchOverlay.isChecked = false
                    Toast.makeText(this, "Aktifkan izin 'Muncul di atas aplikasi lain'", Toast.LENGTH_LONG).show()
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(permIntent)
                } else {
                    startOverlayService()
                }
            } else {
                stopOverlayService()
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.action == OverlayService.ACTION_TOGGLE) {
            toggleOverlayFromTile()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        switchOverlay.isChecked = OverlayService.isRunning
        if (OverlayService.isRunning) {
            val unlockIntent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UNLOCK
            }
            startServiceSafe(unlockIntent)
        }
        registerBatteryReceiverSafe()
        refreshBatteryFromSticky()
        uiHandler.removeCallbacks(fastUpdateRunnable)
        uiHandler.post(fastUpdateRunnable)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(fastUpdateRunnable)
        unregisterBatteryReceiverSafe()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { bgThread.quitSafely() } catch (_: Exception) {}
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionResultListener)
        } catch (_: Throwable) {
        }
    }

    private fun setupShizuku() {
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionResultListener)
            if (Shizuku.pingBinder()) {
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    Shizuku.requestPermission(1002)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun refreshBatteryFromSticky() {
        bgHandler.post {
            try {
                val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return@post
                val info = BatteryHelper.getBatteryInfo(this, sticky)
                uiHandler.post { renderInfo(info) }
            } catch (_: Exception) {
            }
        }
    }

    private fun registerBatteryReceiverSafe() {
        if (isReceiverRegistered) return
        try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(batteryReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(batteryReceiver, filter)
            }
            isReceiverRegistered = true
            if (sticky != null) {
                updateUI(sticky)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun unregisterBatteryReceiverSafe() {
        if (!isReceiverRegistered) return
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        } finally {
            isReceiverRegistered = false
        }
    }

    private fun toggleOverlayFromTile() {
        if (OverlayService.isRunning) {
            stopOverlayService()
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
            startOverlayService()
        }
    }

    private fun startOverlayService() {
        val intent = Intent(this, OverlayService::class.java)
        startServiceSafe(intent)
    }

    private fun stopOverlayService() {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STOP
        }
        startServiceSafe(intent)
    }

    private fun startServiceSafe(intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
            try {
                startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun updateUI(intent: Intent) {
        bgHandler.post {
            try {
                val info = BatteryHelper.getBatteryInfo(this, intent)
                uiHandler.post { renderInfo(info) }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun renderInfo(info: BatteryHelper.BatteryData) {
        try {
            when (info.accessMode) {
                BatteryHelper.AccessMode.ROOT -> {
                    tvAccessBadge.text = "ROOT (KERNEL)"
                    tvAccessBadge.setTextColor(Color.parseColor("#00E676"))
                }
                BatteryHelper.AccessMode.SHIZUKU -> {
                    tvAccessBadge.text = "SHIZUKU"
                    tvAccessBadge.setTextColor(Color.parseColor("#B388FF"))
                }
                BatteryHelper.AccessMode.NONE -> {
                    tvAccessBadge.text = "NON-ROOT (API)"
                    tvAccessBadge.setTextColor(Color.parseColor("#81D4FA"))
                }
            }

            tvStatus.text = info.statusLabel
            tvWatt.text = String.format("%.2f W", info.watt)
            when (info.statusLabel) {
                "CHARGING" -> tvWatt.setTextColor(Color.parseColor("#00E676"))
                "DISCHARGING" -> tvWatt.setTextColor(Color.parseColor("#FFD54F"))
                else -> tvWatt.setTextColor(Color.parseColor("#4FC3F7"))
            }

            tvVoltage.text = String.format("%.2f V", info.voltage)
            tvVbus.text = info.vbusText
            tvCurrent.text = String.format("%.2f A (%d mA)", info.currentAmp, info.currentMa)
            tvCurrent.setTextColor(Color.parseColor("#00E676"))
            tvProtocol.text = info.protocolText
            val cpuTempText = info.cpuTemp?.let { String.format("%.1f °C", it) } ?: "N/A"
            tvLevelTemp.text = "Battery ${String.format("%.1f", info.temp)} °C / CPU $cpuTempText"
            if (info.cpuTemp == null && info.thermalDebug.isNotBlank()) {
                tvThermalDebug.text = info.thermalDebug
                tvThermalDebug.visibility = View.VISIBLE
            } else {
                tvThermalDebug.visibility = View.GONE
            }
            tvSourceHealth.text = "${info.sourceText}  •  ${info.healthText}"
            tvCycles.text = info.cyclesText
            tvBatteryHealth.text = info.batteryHealthPercentText
            tvDeviceName.text = "Device: ${info.deviceName}"
        } catch (_: Exception) {
        }
    }
}


