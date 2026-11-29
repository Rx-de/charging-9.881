package com.chargingmonitor.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.chargingmonitor.app.ACTION_STOP"
        const val ACTION_UNLOCK = "com.chargingmonitor.app.ACTION_UNLOCK"
        const val ACTION_TOGGLE = "com.chargingmonitor.app.ACTION_TOGGLE"
        private const val CHANNEL_ID = "charging_monitor_overlay"
        private const val NOTIF_ID = 1001
        @Volatile
        var isRunning = false
    }

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: View
    private lateinit var params: WindowManager.LayoutParams

    private lateinit var rootLayout: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnCloseLock: TextView
    private lateinit var tvWatt: TextView
    private lateinit var tvDetails: TextView
    private lateinit var tvLevelTemp: TextView

    private var isLocked = false
    private var lastTapTime = 0L
    private var isReceiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) updateOverlayData(intent)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        startForegroundSafe()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayView = LayoutInflater.from(this).inflate(R.layout.overlay_view, null)

        rootLayout = overlayView.findViewById(R.id.overlayRoot)
        tvStatus = overlayView.findViewById(R.id.tvOverlayStatus)
        btnCloseLock = overlayView.findViewById(R.id.btnOverlayClose)
        tvWatt = overlayView.findViewById(R.id.tvOverlayWatt)
        tvDetails = overlayView.findViewById(R.id.tvOverlayDetails)
        tvLevelTemp = overlayView.findViewById(R.id.tvOverlayLevelTemp)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        loadSavedPosition(resources.configuration.orientation)
        applyOrientationSizing(resources.configuration.orientation)
        setupTouchAndLock()

        overlayView.visibility = View.INVISIBLE
        try {
            windowManager.addView(overlayView, params)
        } catch (e: Exception) {
            e.printStackTrace()
            stopSelf()
            return
        }

        registerBatteryReceiverSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UNLOCK -> {
                setLockedState(false)
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        loadSavedPosition(newConfig.orientation)
        applyOrientationSizing(newConfig.orientation)
        try {
            windowManager.updateViewLayout(overlayView, params)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        stopFastUpdates()
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
        try {
            if (::overlayView.isInitialized) {
                windowManager.removeView(overlayView)
            }
        } catch (_: Exception) {
        }
        try { updateThread.quitSafely() } catch (_: Exception) {}
    }

    private fun startForegroundSafe() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val unlockIntent = Intent(this, OverlayService::class.java).apply { action = ACTION_UNLOCK }
        val pendingIntent = PendingIntent.getService(
            this,
            0,
            unlockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (isLocked) "Overlay Terkunci (Tembus Sentuhan)" else "Charging Monitor Aktif"
        val text = if (isLocked) "Ketuk notifikasi ini untuk membuka kunci posisi" else "Ketuk 2x pada kapsul untuk mengunci tembus sentuhan"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Charging Monitor Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private val updateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val updateThread = android.os.HandlerThread("overlay-update").apply { start() }
    private val bgHandler = android.os.Handler(updateThread.looper)
    @Volatile private var latestInfo: BatteryHelper.BatteryData? = null
    @Volatile private var refreshBusy = false
    private val fastUpdateRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (!refreshBusy) {
                refreshBusy = true
                bgHandler.post {
                    try {
                        val info = readBatteryInfoNow()
                        if (info != null) {
                            latestInfo = info
                            updateHandler.post { renderOverlay(info) }
                        }
                    } catch (_: Exception) {
                    } finally {
                        refreshBusy = false
                    }
                }
            }
            updateHandler.postDelayed(this, 1000L)
        }
    }

    private fun startFastUpdates() {
        updateHandler.removeCallbacks(fastUpdateRunnable)
        updateHandler.post(fastUpdateRunnable)
    }

    private fun stopFastUpdates() {
        updateHandler.removeCallbacks(fastUpdateRunnable)
        bgHandler.removeCallbacksAndMessages(null)
    }

    private fun refreshOverlayNow() {
        bgHandler.post {
            val info = readBatteryInfoNow() ?: return@post
            latestInfo = info
            updateHandler.post { renderOverlay(info) }
        }
    }

    private fun readBatteryInfoNow(): BatteryHelper.BatteryData? {
        return try {
            val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
            BatteryHelper.getBatteryInfo(this, sticky)
        } catch (_: Exception) {
            null
        }
    }

    private fun renderOverlay(info: BatteryHelper.BatteryData) {
        try {
            val icon = when (info.statusLabel) {
                "CHARGING" -> "⚡"
                "DISCHARGING" -> "↓"
                "BYPASS" -> "⏸"
                "FULL" -> "⚡"
                else -> "●"
            }
            tvStatus.text = "$icon ${info.statusLabel}"
            tvWatt.text = String.format("%.2f W", info.watt)
            when (info.statusLabel) {
                "CHARGING" -> tvWatt.setTextColor(Color.parseColor("#00E676"))
                "DISCHARGING" -> tvWatt.setTextColor(Color.parseColor("#FFD54F"))
                else -> tvWatt.setTextColor(Color.parseColor("#4FC3F7"))
            }
            tvDetails.text = if (info.usbAmp != null && info.vbusVolt != null) {
                String.format("USB %.2fV | %.2fA | PPS: %s", info.vbusVolt, info.usbAmp, info.vbusShort)
            } else {
                String.format("%.2f V | %.2f A | PPS: %s", info.voltage, info.currentAmp, info.vbusShort)
            }
            tvLevelTemp.text = "${info.level}% | ${String.format("%.1f", info.temp)} °C"
            if (overlayView.visibility != View.VISIBLE) overlayView.visibility = View.VISIBLE
        } catch (_: Exception) {
        }
    }

    private fun registerBatteryReceiverSafe() {
        if (isReceiverRegistered) return
        try {
            // Render immediately from sticky intent to avoid default "CHARGING" flash on first show.
            refreshOverlayNow()
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(batteryReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(batteryReceiver, filter)
            }
            isReceiverRegistered = true
            if (sticky != null) updateOverlayData(sticky)
            startFastUpdates()
        } catch (_: Exception) {
        }
    }

    private fun setupTouchAndLock() {
        btnCloseLock.setOnClickListener {
            if (!isLocked) stopSelf()
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        var lastMoveApplyMs = 0L

        rootLayout.setOnTouchListener { _, event ->
            if (isLocked) return@setOnTouchListener false

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastTapTime < 300L) {
                        setLockedState(true)
                        lastTapTime = 0L
                        return@setOnTouchListener true
                    }
                    lastTapTime = now
                    isDragging = false
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(3))) {
                        isDragging = true
                    }
                    if (!isDragging) return@setOnTouchListener true
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMoveApplyMs < 16L) return@setOnTouchListener true
                    lastMoveApplyMs = now
                    val metrics = resources.displayMetrics
                    val maxX = (metrics.widthPixels - overlayView.width).coerceAtLeast(0)
                    val maxY = (metrics.heightPixels - overlayView.height).coerceAtLeast(0)
                    params.x = (initialX + dx.toInt()).coerceIn(0, maxX)
                    params.y = (initialY + dy.toInt()).coerceIn(0, maxY)
                    try {
                        windowManager.updateViewLayout(overlayView, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        savePosition(resources.configuration.orientation, params.x, params.y)
                    }
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun setLockedState(locked: Boolean) {
        isLocked = locked
        if (locked) {
            btnCloseLock.text = "🔒"
            btnCloseLock.setTextColor(Color.parseColor("#FFD54F"))
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            btnCloseLock.text = "✕"
            btnCloseLock.setTextColor(Color.parseColor("#FF5252"))
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        try {
            windowManager.updateViewLayout(overlayView, params)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun applyOrientationSizing(orientation: Int) {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val padH = dp(if (isLandscape) 9 else 11)
        val padV = dp(if (isLandscape) 5 else 7)
        rootLayout.setPadding(padH, padV, padH, padV)

        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isLandscape) 9.5f else 10.5f)
        btnCloseLock.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isLandscape) 11f else 12f)
        tvWatt.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isLandscape) 15.5f else 17.5f)
        tvDetails.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isLandscape) 8.5f else 9.5f)
        tvLevelTemp.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isLandscape) 9f else 9.8f)
    }

    private fun loadSavedPosition(orientation: Int) {
        val prefs = getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            params.x = prefs.getInt("land_x", dp(16))
            params.y = prefs.getInt("land_y", dp(16))
        } else {
            params.x = prefs.getInt("port_x", dp(24))
            params.y = prefs.getInt("port_y", dp(80))
        }
    }

    private fun savePosition(orientation: Int, x: Int, y: Int) {
        val prefs = getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE).edit()
        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            prefs.putInt("land_x", x).putInt("land_y", y)
        } else {
            prefs.putInt("port_x", x).putInt("port_y", y)
        }
        prefs.apply()
    }

    private fun updateOverlayData(intent: Intent) {
        bgHandler.post {
            try {
                val info = BatteryHelper.getBatteryInfo(this, intent)
                latestInfo = info
                updateHandler.post { renderOverlay(info) }
            } catch (_: Exception) {
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}



