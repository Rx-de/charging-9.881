package com.chargingmonitor.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.math.abs

object BatteryHelper {

    enum class AccessMode(val label: String) {
        ROOT("ROOT (KERNEL)"),
        SHIZUKU("SHIZUKU"),
        NONE("NON-ROOT (API)")
    }

    data class BatteryData(
        val accessMode: AccessMode,
        val hasRoot: Boolean,
        val hasShizuku: Boolean,
        val statusLabel: String,
        val watt: Double,
        val usbWatt: Double?,
        val voltage: Double,
        val vbusText: String,
        val vbusShort: String,
        val vbusVolt: Double?,
        val usbAmp: Double?,
        val currentAmp: Double,
        val currentMa: Int,
        val protocolText: String,
        val level: Int,
        val temp: Double,
        val cpuTemp: Double?,
        val thermalDebug: String,
        val sourceText: String,
        val healthText: String,
        val cyclesText: String,
        val batteryHealthPercentText: String,
        val deviceName: String
    )

    private var cachedRoot: Boolean? = null
    private var bypassLocked = false
    private var highPowerStartMs = 0L
    private var lowPowerStartMs = 0L
    private var dischargingStartMs = 0L
    private var notChargingStartMs = 0L
    private var lowPowerChargeStartMs = 0L
    private var lastPluggedStatusLabel: String = "DISCHARGING"
    private var smoothedAmp: Double? = null
    private var smoothedWatt: Double? = null
    private var lastPluggedState: Boolean? = null
    private var plugChangeMs = 0L
    private var lastSmoothStepMs = 0L
    private var smoothedUsbWatt: Double? = null

    private data class UsbReading(
        val vbusVolt: Double?,
        val powerVolt: Double?,
        val amp: Double?
    )

    private var cachedUsbReading: UsbReading? = null
    private var lastUsbReadMs = 0L

    private var cachedBhText: String = "N/A"
    private var cachedCyclesText: String = "N/A"
    private var lastDumpsysCheckMs = 0L

    private var cachedCpuTemp: Double? = null
    private var lastCpuTempReadMs = 0L
    private var cpuThermalZones: List<String> = emptyList()
    private var socThermalZones: List<String> = emptyList()
    private var allThermalZones: List<String> = emptyList()
    private val thermalZoneTypes = mutableMapOf<String, String>()
    private var cachedDumpCpuTemp: Double? = null
    private var cachedDumpMs = 0L
    private var lastThermalMapMs = 0L
    private var thermalDebugText = ""

    private fun normalizeUsbVoltage(raw: Long): Double = when {
        raw > 100000 -> raw / 1_000_000.0
        raw > 100 -> raw / 1000.0
        else -> raw.toDouble()
    }

    private fun normalizeUsbCurrent(raw: Long): Double? {
        val value = abs(raw).toDouble()
        if (value <= 0.0) return null
        // Nodes report amps, milliamps or microamps depending on the vendor and even
        // per supply. Try every scale and keep the plausibly largest one: a tiny
        // microamp value must not be read as milliamps (0.025 A -> 25 A -> 225 W).
        val candidates = listOf(value / 1_000_000.0, value / 1000.0, value)
        return candidates.filter { it in 0.01..12.0 }.maxOrNull()
    }

    // Throttled because denied sysfs nodes are retried through su/Shizuku commands.
    private fun readUsbReadingCached(
        hasRoot: Boolean,
        hasShizuku: Boolean,
        isPlugged: Boolean,
        nowMs: Long
    ): UsbReading {
        if (!isPlugged) return UsbReading(null, null, null)
        if (lastUsbReadMs != 0L && nowMs - lastUsbReadMs < 2000L) {
            return cachedUsbReading ?: UsbReading(null, null, null)
        }
        lastUsbReadMs = nowMs

        var vbusVolt: Double? = null
        var powerVolt: Double? = null
        var powerVoltDir: String? = null
        val voltPaths = arrayOf(
            "/sys/class/power_supply/usb/voltage_now",
            "/sys/class/power_supply/main/voltage_now",
            "/sys/class/power_supply/dc/voltage_now",
            "/sys/class/power_supply/pd/voltage_now",
            "/sys/class/power_supply/pps/voltage_now",
            "/sys/class/power_supply/usb/voltage_max"
        )
        for (path in voltPaths) {
            val raw = readSysfsNode(path, hasRoot, hasShizuku)?.toLongOrNull() ?: continue
            if (raw <= 0) continue
            val normalized = normalizeUsbVoltage(raw)
            if (normalized !in 2.5..30.0) continue
            if (vbusVolt == null) vbusVolt = normalized
            // voltage_max is a negotiated ceiling, not the live VBUS used for power.
            if (!path.contains("voltage_max") && powerVolt == null) {
                powerVolt = normalized
                powerVoltDir = File(path).parent
            }
            if (vbusVolt != null && powerVolt != null) break
        }

        var amp: Double? = null
        if (powerVolt != null) {
            val currentPaths = mutableListOf<String>()
            // Prefer the current node of the same supply that gave us the voltage,
            // otherwise a 9 V VBUS could get multiplied by a 4.4 V battery current.
            if (powerVoltDir != null) {
                currentPaths.add("$powerVoltDir/current_now")
                currentPaths.add("$powerVoltDir/input_current_now")
            }
            currentPaths.addAll(
                arrayOf(
                    "/sys/class/power_supply/usb/current_now",
                    "/sys/class/power_supply/usb/input_current_now",
                    "/sys/class/power_supply/pd/current_now",
                    "/sys/class/power_supply/pps/current_now",
                    "/sys/class/power_supply/dc/current_now",
                    "/sys/class/power_supply/main/current_now",
                    "/sys/class/power_supply/battery/input_current_now"
                )
            )
            for (path in currentPaths.distinct()) {
                val raw = readSysfsNode(path, hasRoot, hasShizuku)?.toLongOrNull() ?: continue
                val normalized = normalizeUsbCurrent(raw) ?: continue
                amp = normalized
                break
            }
        }

        val reading = UsbReading(vbusVolt, powerVolt, amp)
        cachedUsbReading = reading
        return reading
    }

    private fun normalizeThermal(raw: Long): Double? {
        if (raw <= 0) return null
        var celsius = when {
            raw >= 1000 -> raw / 1000.0
            raw >= 100 -> raw / 10.0
            else -> raw.toDouble()
        }
        // Some vendor nodes use 0.01°C instead of millidegrees.
        if (celsius < 10.0 && raw >= 1000) celsius = raw / 100.0
        return celsius.takeIf { it in 1.0..150.0 }
    }

    // Substring list of thermal zones that are never the CPU (battery, charger,
    // GPU, display, modem ...). Vendor names are inconsistent, hence substrings.
    private val nonCpuThermalTokens = arrayOf(
        "gpu", "battery", "batt", "charger", "chg", "usb", "disp", "modem", "wifi",
        "camera", "flash", "case", "ambient", "ntc", "quiet", "xo", "spkr", "ifpmic",
        "vbat", "skin", "pmic", "back", "pa_", "pa-", "_pa", "power_amp", "ldo", "smb"
    )

    // 2 = real CPU/cluster sensor, 1 = generic SoC/AP sensor, 0 = not the CPU.
    private fun thermalTier(type: String): Int {
        if (type.isBlank()) return 0
        val t = type.lowercase()
        if (nonCpuThermalTokens.any { t.contains(it) }) return 0
        val cpuTokens = arrayOf(
            "cpu", "core", "cluster", "tsens", "cpuss", "big", "little", "mid",
            "prime", "gold", "silver"
        )
        if (cpuTokens.any { t.contains(it) }) return 2
        val socTokens = arrayOf("soc", "apc", "ap-", "ap_", "_ap", "exynos", "mtk")
        if (t == "ap" || socTokens.any { t.contains(it) }) return 1
        return 0
    }

    private fun normalizeDumpTemp(value: Double?): Double? {
        if (value == null) return null
        val celsius = if (value > 1000.0) value / 1000.0 else value
        return celsius.takeIf { it in 1.0..150.0 }
    }

    // dumpsys format varies by Android version:
    //   Temperature{cpu=45.0, type=0, status=0}            (Android 13+)
    //   Temperature{mValue=45.0, mType=0, mName=cpu, ...}  (older)
    private fun parseThermalDump(dump: String): List<Pair<String, Double>> {
        val result = mutableListOf<Pair<String, Double>>()
        val compactRegex = Regex("""\{([A-Za-z0-9_\-]+)=([-+]?[0-9]*\.?[0-9]+)""")
        val valueRegex = Regex("""mValue=([-+]?[0-9]*\.?[0-9]+)""")
        val nameRegex = Regex("""mName=([^,}]+)""")
        dump.lineSequence().forEach { line ->
            if (line.contains("Temperature{")) {
                compactRegex.findAll(line).forEach { m ->
                    val name = m.groupValues[1].trim()
                    val skip = name == "type" || name == "status" ||
                        name == "mType" || name == "mStatus" || name == "mValue"
                    if (!skip && name.isNotEmpty()) {
                        normalizeDumpTemp(m.groupValues[2].toDoubleOrNull())?.let { result.add(name to it) }
                    }
                }
            }
            if (line.contains("mValue") && line.contains("mName")) {
                val name = nameRegex.find(line)?.groupValues?.get(1)?.trim()?.trim('"')
                val value = valueRegex.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                if (!name.isNullOrEmpty()) {
                    normalizeDumpTemp(value)?.let { result.add(name to it) }
                }
            }
        }
        return result
    }

    private fun refreshThermalZoneMap(hasRoot: Boolean, hasShizuku: Boolean) {
        val privileged = hasRoot || hasShizuku
        val zones = try {
            File("/sys/class/thermal")
                .listFiles { f -> f.name.startsWith("thermal_zone") }
                ?.sortedBy { zoneIndex(it.name) }
        } catch (_: Exception) {
            null
        }

        val map = linkedMapOf<String, String>()
        if (!zones.isNullOrEmpty()) {
            allThermalZones = zones.map { it.absolutePath }
            val unknown = mutableListOf<File>()
            zones.forEach { zone ->
                val type = try {
                    File(zone, "type").readText().trim()
                } catch (_: Exception) {
                    ""
                }
                if (type.isEmpty()) unknown.add(zone) else map[zone.absolutePath] = type
            }

            // Zone types are static, so a single shell round-trip labels every zone
            // and the 2s refresh afterwards only reads temp files.
            if (unknown.isNotEmpty() && privileged) {
                val out = runPrivilegedCommand(
                    "for z in /sys/class/thermal/thermal_zone*; do t=\$(cat \"\$z/type\" 2>/dev/null); echo \"\$z|\$t\"; done",
                    hasRoot,
                    hasShizuku
                )
                out?.lines()?.forEach { line ->
                    val parts = line.split("|", limit = 2)
                    if (parts.size < 2) return@forEach
                    val type = parts[1].trim()
                    if (type.isNotEmpty()) map[parts[0].trim()] = type
                }
            }
        } else if (privileged) {
            // Some ROMs deny directory listing to apps but allow the shell.
            val out = runPrivilegedCommand(
                "for z in /sys/class/thermal/thermal_zone*; do t=\$(cat \"\$z/type\" 2>/dev/null); echo \"\$z|\$t\"; done",
                hasRoot,
                hasShizuku
            )
            out?.lines()?.forEach { line ->
                val parts = line.split("|", limit = 2)
                if (parts.isEmpty()) return@forEach
                val path = parts[0].trim()
                if (path.isEmpty()) return@forEach
                map[path] = parts.getOrNull(1)?.trim().orEmpty()
            }
            if (map.isNotEmpty()) {
                allThermalZones = map.keys.sortedBy { zoneIndex(File(it).name) }
            }
        }

        if (map.isEmpty()) return
        thermalZoneTypes.clear()
        thermalZoneTypes.putAll(map)
        // Keep numeric zone order so the first CPU zone is thermal_zone0-class
        // (little cluster), which is what AnTuTu displays on Samsung.
        val ordered = map.entries.sortedBy { zoneIndex(File(it.key).name) }
        cpuThermalZones = ordered.filter { thermalTier(it.value) == 2 }.map { it.key }
        socThermalZones = ordered.filter { thermalTier(it.value) == 1 }.map { it.key }
    }

    private fun zoneIndex(name: String): Int =
        name.removePrefix("thermal_zone").toIntOrNull() ?: Int.MAX_VALUE

    private fun readZoneTemp(path: String): Double? = try {
        val raw = File(path, "temp").readText().trim().toLongOrNull()
        if (raw == null) null else normalizeThermal(raw)
    } catch (_: Exception) {
        null
    }

    // Last resort when even the raw zone list cannot be read. CPU clusters are the
    // majority of thermal zones, so the median is closer than "highest of all".
    private fun heuristicCpuTemp(
        batteryTemp: Double,
        hasRoot: Boolean,
        hasShizuku: Boolean
    ): Double? {
        var pairs = allThermalZones.mapNotNullTo(mutableListOf()) { path ->
            readZoneTemp(path)?.let { path to it }
        }
        if (pairs.isEmpty() && (hasRoot || hasShizuku)) {
            val out = runPrivilegedCommand(
                "for z in /sys/class/thermal/thermal_zone*; do v=\$(cat \"\$z/temp\" 2>/dev/null); echo \"\$z|\$v\"; done",
                hasRoot,
                hasShizuku
            )
            out?.lines()?.forEach { line ->
                val parts = line.split("|", limit = 2)
                if (parts.size < 2) return@forEach
                val raw = parts[1].trim().toLongOrNull() ?: return@forEach
                normalizeThermal(raw)?.let { pairs.add(parts[0].trim() to it) }
            }
        }
        thermalDebugText = "med ${pairs.size}z " + formatZonePairs(pairs)
        val values = pairs.map { it.second }.filter { it in 12.0..118.0 }.sorted()
        if (values.isEmpty()) return null
        val withoutBattery = values.filter { abs(it - batteryTemp) > 0.7 }
        val pool = if (withoutBattery.size >= 3) withoutBattery else values
        return pool[pool.size / 2]
    }

    // CPU temp like AnTuTu: thermal_zone temp with zone names. Order of trust:
    // labelled CPU zones -> ThermalService names -> median heuristic.
    private fun readCpuTempCached(
        hasRoot: Boolean,
        hasShizuku: Boolean,
        batteryTemp: Double,
        nowMs: Long
    ): Double? {
        if (lastCpuTempReadMs != 0L && nowMs - lastCpuTempReadMs < 2000L) {
            return cachedCpuTemp
        }
        lastCpuTempReadMs = nowMs

        val needMap = lastThermalMapMs == 0L ||
            (cpuThermalZones.isEmpty() && socThermalZones.isEmpty() && nowMs - lastThermalMapMs >= 60_000L)
        if (needMap) {
            lastThermalMapMs = nowMs
            refreshThermalZoneMap(hasRoot, hasShizuku)
        }

        val privileged = hasRoot || hasShizuku

        // 1) Zones whose type is clearly a CPU cluster (most reliable).
        val cpuPairs = readZonePairs(cpuThermalZones)
        if (cpuPairs.isNotEmpty()) {
            thermalDebugText = "cpu " + formatZonePairs(cpuPairs)
            cachedCpuTemp = cpuPairs.first().second.takeIf { it in 5.0..125.0 }
            return cachedCpuTemp
        }

        // 2) Raw thermal_zone order. AnTuTu shows the first CPU cluster sensor
        // (thermal_zone0-class), and that value stays readable even when the
        // "type" file is blocked. dumpsys only exposes the AP/SoC hotspot here,
        // which reads ~20 °C hotter.
        val allZones = readAllZonesOrdered(hasRoot, hasShizuku)
        val rawPick = allZones.firstOrNull { (path, value) ->
            val knownNonCpu = thermalZoneTypes[path]
                ?.let { it.isNotBlank() && thermalTier(it) == 0 } == true
            !knownNonCpu && value in 12.0..118.0 && abs(value - batteryTemp) > 0.7
        }
        if (rawPick != null) {
            thermalDebugText = "raw " + formatZonePairs(allZones)
            cachedCpuTemp = rawPick.second
            return cachedCpuTemp
        }

        val socPairs = readZonePairs(socThermalZones)
        if (socPairs.isNotEmpty()) {
            thermalDebugText = "soc " + formatZonePairs(socPairs)
            cachedCpuTemp = socPairs.first().second.takeIf { it in 5.0..125.0 }
            return cachedCpuTemp
        }

        if (privileged && (cachedDumpMs == 0L || nowMs - cachedDumpMs >= 2_000L)) {
            cachedDumpMs = nowMs
            cachedDumpCpuTemp = null
            for (cmd in arrayOf("dumpsys thermalservice", "dumpsys thermal")) {
                val dump = runPrivilegedCommand(cmd, hasRoot, hasShizuku) ?: continue
                val parsed = parseThermalDump(dump).filter { it.second in 5.0..125.0 }
                val cpu = parsed.filter { thermalTier(it.first) == 2 }
                val soc = parsed.filter { thermalTier(it.first) == 1 }
                val chosen = if (cpu.isNotEmpty()) cpu else soc
                if (chosen.isNotEmpty()) {
                    // Samsung exposes several zones all named "AP": the first is the
                    // SoC hotspot (~45 °C), the cooler one tracks the CPU cluster and
                    // matches AnTuTu (~32–37 °C). Use the coolest generic AP/SoC entry,
                    // but keep the first entry when names are real CPU clusters.
                    cachedDumpCpuTemp = if (cpu.isNotEmpty()) {
                        chosen.first().second
                    } else {
                        chosen.minOf { it.second }
                    }
                    thermalDebugText = "svc " + chosen.take(8).joinToString(" ") {
                        "${it.first}=${String.format("%.1f", it.second)}"
                    } + " → " + String.format("%.1f", cachedDumpCpuTemp)
                    break
                }
            }
        }
        if (privileged && cachedDumpCpuTemp != null && nowMs - cachedDumpMs < 4_000L) {
            cachedCpuTemp = cachedDumpCpuTemp
            return cachedCpuTemp
        }

        val heuristic = heuristicCpuTemp(batteryTemp, hasRoot, hasShizuku)
        if (heuristic != null) {
            cachedCpuTemp = heuristic
            return cachedCpuTemp
        }
        return cachedCpuTemp
    }

    private fun readAllZonesOrdered(
        hasRoot: Boolean,
        hasShizuku: Boolean
    ): List<Pair<String, Double>> {
        val ordered = allThermalZones.sortedBy { zoneIndex(File(it).name) }
        var pairs = readZonePairs(ordered).toMutableList()
        if (pairs.isEmpty() && (hasRoot || hasShizuku)) {
            val out = runPrivilegedCommand(
                "for z in /sys/class/thermal/thermal_zone*; do v=\$(cat \"\$z/temp\" 2>/dev/null); echo \"\$z|\$v\"; done",
                hasRoot,
                hasShizuku
            )
            out?.lines()?.forEach { line ->
                val parts = line.split("|", limit = 2)
                if (parts.size < 2) return@forEach
                val raw = parts[1].trim().toLongOrNull() ?: return@forEach
                normalizeThermal(raw)?.let { pairs.add(parts[0].trim() to it) }
            }
            pairs = pairs.sortedBy { zoneIndex(File(it.first).name) }.toMutableList()
        }
        return pairs
    }

    private fun readZonePairs(paths: List<String>): List<Pair<String, Double>> =
        paths.mapNotNull { path -> readZoneTemp(path)?.let { path to it } }

    private fun formatZonePairs(pairs: List<Pair<String, Double>>): String =
        pairs.take(8).joinToString(" ") { (path, value) ->
            val label = thermalZoneTypes[path]?.takeIf { it.isNotBlank() }
                ?: ("z" + zoneIndex(File(path).name))
            "$label=${String.format("%.1f", value)}"
        }

    fun deviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        return when {
            manufacturer.isEmpty() -> model.ifEmpty { "Unknown Device" }
            model.isEmpty() -> manufacturer
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "${manufacturer.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }} $model"
        }.trim()
    }

    fun isRootAvailable(): Boolean {
        cachedRoot?.let { return it }
        val result = try {
            val paths = arrayOf(
                "/system/bin/su",
                "/system/xbin/su",
                "/sbin/su",
                "/su/bin/su",
                "/data/adb/ksu/bin/su",
                "/data/adb/ap/bin/su"
            )
            paths.any { File(it).exists() } || runRootCommand("id")?.contains("uid=0") == true
        } catch (_: Exception) {
            false
        }
        cachedRoot = result
        return result
    }

    fun isShizukuAvailable(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) return false
            val granted = try { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }
            if (granted) return true
            // Some Samsung/Shizuku setups may allow shell command even if app permission check is flaky; probe lightly.
            val probe = runShizukuCommandRaw("id")
            probe?.contains("uid=") == true
        } catch (_: Throwable) {
            false
        }
    }

    fun accessMode(): AccessMode {
        return when {
            isRootAvailable() -> AccessMode.ROOT
            isShizukuAvailable() -> AccessMode.SHIZUKU
            else -> AccessMode.NONE
        }
    }

    private fun runRootCommand(cmd: String): String? {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val out = reader.readText().trim()
            process.waitFor()
            out.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun runShizukuCommandRaw(cmd: String): String? {
        return try {
            if (!Shizuku.pingBinder()) return null
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) ?: return null
            val inputStream = process.javaClass.getMethod("getInputStream").invoke(process) as java.io.InputStream
            val reader = BufferedReader(InputStreamReader(inputStream))
            val out = reader.readText().trim()
            try { process.javaClass.getMethod("waitFor").invoke(process) } catch (_: Exception) {}
            try { process.javaClass.getMethod("destroy").invoke(process) } catch (_: Exception) {}
            out.ifEmpty { null }
        } catch (_: Throwable) {
            null
        }
    }

    private fun runShizukuCommand(cmd: String): String? {
        return try {
            if (!isShizukuAvailable()) return null
            runShizukuCommandRaw(cmd)
        } catch (_: Throwable) {
            null
        }
    }

    private fun runPrivilegedCommand(cmd: String, hasRoot: Boolean, hasShizuku: Boolean): String? {
        if (hasRoot) runRootCommand(cmd)?.let { return it }
        if (hasShizuku) runShizukuCommand(cmd)?.let { return it }
        return null
    }

    private fun readSysfsNode(path: String, hasRoot: Boolean, hasShizuku: Boolean): String? {
        try {
            val f = File(path)
            if (f.exists() && f.canRead()) {
                val content = f.readText().trim()
                if (content.isNotEmpty()) return content
            }
        } catch (_: Exception) {
        }
        return runPrivilegedCommand("cat $path 2>/dev/null", hasRoot, hasShizuku)
    }

    @Synchronized
    fun getBatteryInfo(context: Context, intent: Intent): BatteryData {
        val hasRoot = isRootAvailable()
        val hasShizuku = isShizukuAvailable()
        val mode = when {
            hasRoot -> AccessMode.ROOT
            hasShizuku -> AccessMode.SHIZUKU
            else -> AccessMode.NONE
        }
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

        val rawVoltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val voltage = if (rawVoltage > 100) rawVoltage / 1000.0 else rawVoltage.toDouble()

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = (level * 100) / scale

        val tempRaw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        val temp = tempRaw / 10.0

        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val rawStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val health = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)

        val isUsbPc = plugged == BatteryManager.BATTERY_PLUGGED_USB
        val isAc = plugged == BatteryManager.BATTERY_PLUGGED_AC
        val isWireless = plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS
        val isPlugged = plugged != 0

        var rawCurrent = 0L
        try {
            if (bm != null) {
                rawCurrent = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                if (rawCurrent == Long.MIN_VALUE) rawCurrent = 0L
            }
        } catch (_: Exception) {
        }

        if (rawCurrent == 0L) {
            val sysCurrent = readSysfsNode("/sys/class/power_supply/battery/current_now", hasRoot, hasShizuku)?.toLongOrNull()
            if (sysCurrent != null) rawCurrent = sysCurrent
        }

        val absRaw = abs(rawCurrent)
        var ampMagnitude = when {
            absRaw >= 10000L -> absRaw / 1_000_000.0
            absRaw > 0L -> absRaw / 1000.0
            else -> 0.0
        }

        if (isUsbPc && ampMagnitude > 3.0) {
            ampMagnitude = (ampMagnitude / 10.0).coerceAtMost(2.5)
        } else if (ampMagnitude > 30.0) {
            ampMagnitude = ampMagnitude / 10.0
        }

        val isDischargingState = !isPlugged || rawStatus == BatteryManager.BATTERY_STATUS_DISCHARGING
        val rawSignedAmp = if (isDischargingState) -ampMagnitude else ampMagnitude
        val rawWatt = if (voltage > 0) rawSignedAmp * voltage else 0.0

        // Stable slow ramp; plug/unplug uses an extra-gentle slope.
        // Battery broadcasts can fire many times while the screen is off, so only
        // advance the ramp once per ~1s. Otherwise those bursts make the number rush.
        val nowMs = SystemClock.elapsedRealtime()
        if (lastPluggedState != isPlugged) {
            lastPluggedState = isPlugged
            plugChangeMs = nowMs
            lastUsbReadMs = 0L
            cachedUsbReading = null
            // Do not carry the previous cable's USB wattage into the new session.
            smoothedUsbWatt = null
        }
        val usbReading = readUsbReadingCached(hasRoot, hasShizuku, isPlugged, nowMs)
        val cpuTemp = readCpuTempCached(hasRoot, hasShizuku, temp, nowMs)
        val vbusVolt = usbReading.vbusVolt
        val powerVolt = usbReading.powerVolt
        var usbAmp = usbReading.amp
        // Samsung's usb/current_now often reports a tiny port current (e.g. 34 mA)
        // even while the battery is taking 2.2 A over PPS. When VBUS is high and the
        // battery current is clearly larger, use the battery current for the USB
        // wattage instead of showing a bogus 0.3 W.
        if (isPlugged && vbusVolt != null && vbusVolt > 6.5 &&
            ampMagnitude > 0.5 && (usbAmp == null || usbAmp < 0.1)
        ) {
            usbAmp = ampMagnitude
        }
        val rawUsbWatt = if (isPlugged && powerVolt != null && usbAmp != null && usbAmp > 0) {
            val product = powerVolt * usbAmp
            // Reject impossible products instead of showing e.g. 300 W from a bad node.
            if (product in 0.05..150.0) product else null
        } else {
            null
        }
        val settling = plugChangeMs != 0L && (nowMs - plugChangeMs) < 12000L
        val canAdvanceRamp = lastSmoothStepMs == 0L || (nowMs - lastSmoothStepMs) >= 900L
        if (canAdvanceRamp) {
            lastSmoothStepMs = nowMs
            val prevAmp = smoothedAmp ?: rawSignedAmp
            val prevWatt = smoothedWatt ?: rawWatt
            val alpha = if (settling) 0.08 else 0.12
            var nextAmp = prevAmp + alpha * (rawSignedAmp - prevAmp)
            var nextWatt = prevWatt + alpha * (rawWatt - prevWatt)
            val maxAmpStep = if (settling) 0.15 else 0.25
            val maxWattStep = if (settling) 0.6 else 1.0
            val ampDiff = nextAmp - prevAmp
            val wattDiff = nextWatt - prevWatt
            if (abs(ampDiff) > maxAmpStep) nextAmp = prevAmp + if (ampDiff > 0) maxAmpStep else -maxAmpStep
            if (abs(wattDiff) > maxWattStep) nextWatt = prevWatt + if (wattDiff > 0) maxWattStep else -maxWattStep
            smoothedAmp = nextAmp
            smoothedWatt = nextWatt

            if (rawUsbWatt != null) {
                val prevUsbWatt = smoothedUsbWatt ?: rawUsbWatt
                // PPS negotiation causes large jumps (0.3 W -> 19 W). Ramping those
                // at 1 W/900 ms looks stuck, so snap on big changes and smooth only
                // small fluctuations.
                if (abs(rawUsbWatt - prevUsbWatt) > 5.0) {
                    smoothedUsbWatt = rawUsbWatt
                } else {
                    var nextUsbWatt = prevUsbWatt + alpha * (rawUsbWatt - prevUsbWatt)
                    val usbDiff = nextUsbWatt - prevUsbWatt
                    if (abs(usbDiff) > maxWattStep) {
                        nextUsbWatt = prevUsbWatt + if (usbDiff > 0) maxWattStep else -maxWattStep
                    }
                    smoothedUsbWatt = nextUsbWatt
                }
            } else {
                smoothedUsbWatt = null
            }
        }

        val signedAmp = smoothedAmp ?: rawSignedAmp
        val signedMa = (signedAmp * 1000.0).toInt()
        val batteryWatt = smoothedWatt ?: rawWatt
        val absBatteryWatt = abs(batteryWatt)
        // Main watt stays battery-derived. USB/VBUS watt goes to the PPS/charger column.
        val watt = batteryWatt
        val usbWatt = if (isPlugged && rawUsbWatt != null) (smoothedUsbWatt ?: rawUsbWatt) else null
        val vbusText = if (usbWatt != null) {
            if (vbusVolt != null) {
                String.format("%.1fW · %.1fV", usbWatt, vbusVolt)
            } else {
                String.format("%.1fW", usbWatt)
            }
        } else if (vbusVolt != null && isPlugged) {
            String.format("%.2f V", vbusVolt)
        } else {
            "N/A"
        }
        val vbusShort = if (usbWatt != null) {
            String.format("%.1fW", usbWatt)
        } else if (vbusVolt != null && isPlugged) {
            String.format("%.1fV", vbusVolt)
        } else {
            "N/A"
        }

        val isLandscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val hwPassThrough = if (hasRoot || hasShizuku) {
            val pt1 = readSysfsNode("/sys/class/power_supply/battery/pass_through", hasRoot, hasShizuku)
            val pt2 = readSysfsNode("/sys/class/power_supply/sec-direct-charger/pass_through", hasRoot, hasShizuku)
            pt1 == "1" || pt2 == "1"
        } else {
            false
        }

        val usbRealType = readSysfsNode("/sys/class/power_supply/usb/real_type", hasRoot, hasShizuku)
            ?: readSysfsNode("/sys/class/power_supply/usb/type", hasRoot, hasShizuku)
            ?: readSysfsNode("/sys/class/power_supply/battery/charge_type", hasRoot, hasShizuku)

        val statusLabel: String
        if (!isPlugged) {
            bypassLocked = false
            highPowerStartMs = 0L
            lowPowerStartMs = 0L
            dischargingStartMs = 0L
            notChargingStartMs = 0L
            lowPowerChargeStartMs = 0L
            statusLabel = "DISCHARGING"
        } else {
            val now = SystemClock.elapsedRealtime()
            val isReportedDischarging = rawStatus == BatteryManager.BATTERY_STATUS_DISCHARGING
            val isReportedNotCharging = rawStatus == BatteryManager.BATTERY_STATUS_NOT_CHARGING
            val isReportedCharging = rawStatus == BatteryManager.BATTERY_STATUS_CHARGING
            // Landscape bypass is easier to trigger: Samsung pause-PD can still
            // report a small battery draw while the phone is laid on its side.
            val lowPowerAmpLimit = if (isLandscape) 0.35 else 0.25
            val lowPowerWattLimit = if (isLandscape) 2.0 else 1.2
            val isLowPowerCharge = isReportedCharging &&
                (ampMagnitude <= lowPowerAmpLimit || absBatteryWatt <= lowPowerWattLimit || rawSignedAmp <= 0.05)
            if (isReportedDischarging) {
                if (dischargingStartMs == 0L) dischargingStartMs = now
            } else {
                dischargingStartMs = 0L
            }
            if (isReportedNotCharging) {
                if (notChargingStartMs == 0L) notChargingStartMs = now
            } else {
                notChargingStartMs = 0L
            }
            if (isLowPowerCharge) {
                if (lowPowerChargeStartMs == 0L) lowPowerChargeStartMs = now
            } else {
                lowPowerChargeStartMs = 0L
            }
            // Debounce transient status while charger is still plugged (prevents flicker/fast status switch).
            val statusDebounceMs = when {
                bypassLocked -> 3000L
                lastPluggedStatusLabel == "CHARGING" -> 4500L
                else -> 3000L
            }
            val stableDischarging = isReportedDischarging && (now - dischargingStartMs >= statusDebounceMs)
            val stableNotCharging = isReportedNotCharging && (now - notChargingStartMs >= statusDebounceMs)
            val stableLowPowerCharge = isLowPowerCharge && (now - lowPowerChargeStartMs >= statusDebounceMs)
            val stableLowPowerState = stableDischarging || stableNotCharging || stableLowPowerCharge

            if (isUsbPc) {
                highPowerStartMs = 0L
                // Samsung "pause USB PD" may still be reported as USB plugged; allow inferred bypass here.
                val likelyUsbPcBypass = pct < 95 && stableLowPowerState &&
                    (ampMagnitude <= lowPowerAmpLimit || absBatteryWatt <= lowPowerWattLimit)
                if (likelyUsbPcBypass) {
                    if (lowPowerStartMs == 0L) lowPowerStartMs = now
                    if (now - lowPowerStartMs >= 1500L) bypassLocked = true
                } else {
                    bypassLocked = false
                    lowPowerStartMs = 0L
                }
                statusLabel = when {
                    bypassLocked -> "BYPASS"
                    stableDischarging -> "DISCHARGING"
                    else -> "CHARGING"
                }
            } else if (hwPassThrough) {
                bypassLocked = true
                statusLabel = "BYPASS"
            } else {
                val likelyUsbPpsBypass = (isAc || usbRealType?.contains("PD", ignoreCase = true) == true || usbRealType?.contains("PPS", ignoreCase = true) == true) &&
                    pct < 95 &&
                    (ampMagnitude <= lowPowerAmpLimit || absBatteryWatt <= lowPowerWattLimit || isReportedNotCharging || rawSignedAmp <= 0.05) &&
                    stableLowPowerState
                val canTriggerNonRootBypass = likelyUsbPpsBypass ||
                    (isLandscape && absBatteryWatt <= lowPowerWattLimit && stableLowPowerState)

                if (canTriggerNonRootBypass) {
                    if (lowPowerStartMs == 0L) lowPowerStartMs = now
                    if (now - lowPowerStartMs >= 1500L) {
                        bypassLocked = true
                        highPowerStartMs = 0L
                    }
                } else {
                    lowPowerStartMs = 0L
                }

                if (bypassLocked) {
                    if (!isLandscape && absBatteryWatt > 5.5) {
                        if (highPowerStartMs == 0L) highPowerStartMs = now
                        if (now - highPowerStartMs >= 2000L) {
                            bypassLocked = false
                            highPowerStartMs = 0L
                            lowPowerStartMs = 0L
                        }
                    } else if (isLandscape && absBatteryWatt > 24.0) {
                        if (highPowerStartMs == 0L) highPowerStartMs = now
                        if (now - highPowerStartMs >= 8000L) {
                            bypassLocked = false
                            highPowerStartMs = 0L
                            lowPowerStartMs = 0L
                        }
                    } else {
                        highPowerStartMs = 0L
                    }
                }

                statusLabel = when {
                    bypassLocked -> "BYPASS"
                    rawStatus == BatteryManager.BATTERY_STATUS_FULL || pct >= 100 -> "FULL"
                    stableDischarging -> "DISCHARGING"
                    else -> "CHARGING"
                }
            }
            lastPluggedStatusLabel = statusLabel
        }

        val protocolText = when {
            !isPlugged -> "Tidak Terhubung"
            isUsbPc -> "USB PC (Standard 5V)"
            isWireless -> "Wireless Charging"
            usbRealType?.contains("PPS", ignoreCase = true) == true -> "USB-PD PPS"
            usbRealType?.contains("PD", ignoreCase = true) == true -> "USB-PD"
            statusLabel == "BYPASS" -> "Samsung Pause USB PD (Bypass)"
            (vbusVolt != null && vbusVolt > 6.5) || abs(watt) > 15.0 -> "USB-PD / Fast Charging"
            else -> "AC Charger (Standard 5V)"
        }

        val sourceText = when {
            isAc -> "AC Charger"
            isUsbPc -> "USB PC"
            isWireless -> "Wireless"
            else -> "Battery"
        }

        val healthText = when (health) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Baik (Good)"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Panas (Overheat)"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Rusak (Dead)"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Dingin (Cold)"
            else -> "Baik (Good)"
        }

        updateCyclesAndHealth(intent, bm, hasRoot, hasShizuku)

        return BatteryData(
            accessMode = mode,
            hasRoot = hasRoot,
            hasShizuku = hasShizuku,
            statusLabel = statusLabel,
            watt = watt,
            usbWatt = usbWatt,
            voltage = voltage,
            vbusText = vbusText,
            vbusShort = vbusShort,
            vbusVolt = vbusVolt,
            usbAmp = usbAmp,
            currentAmp = signedAmp,
            currentMa = signedMa,
            protocolText = protocolText,
            level = pct,
            temp = temp,
            cpuTemp = cpuTemp,
            thermalDebug = thermalDebugText,
            sourceText = sourceText,
            healthText = healthText,
            cyclesText = cachedCyclesText,
            batteryHealthPercentText = cachedBhText,
            deviceName = deviceName()
        )
    }

    private fun updateCyclesAndHealth(intent: Intent, bm: BatteryManager?, hasRoot: Boolean, hasShizuku: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // Throttle expensive sysfs/dumpsys reads; prevents irregular UI lag when values are unavailable.
        if (lastDumpsysCheckMs != 0L && now - lastDumpsysCheckMs < 30000L) {
            return
        }
        lastDumpsysCheckMs = now

        var cycles: Int? = null
        var bhPercent: Int? = null

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val cExtra = intent.getIntExtra("android.os.extra.CYCLE_COUNT", -1)
                if (cExtra > 0) cycles = cExtra
                if (bm != null) {
                    val soh = bm.getIntProperty(10)
                    if (soh in 1..100) bhPercent = soh
                }
            }
        } catch (_: Exception) {
        }

        if (cycles == null) {
            val cStr = readSysfsNode("/sys/class/power_supply/battery/cycle_count", hasRoot, hasShizuku)
                ?: readSysfsNode("/sys/class/power_supply/bms/cycle_count", hasRoot, hasShizuku)
                ?: readSysfsNode("/sys/class/power_supply/battery/battery_cycle", hasRoot, hasShizuku)
            val cVal = cStr?.toIntOrNull()
            if (cVal != null && cVal > 0) cycles = cVal
        }

        if (bhPercent == null) {
            val sohStr = readSysfsNode("/sys/class/power_supply/battery/soh", hasRoot, hasShizuku)
                ?: readSysfsNode("/sys/class/power_supply/bms/soh", hasRoot, hasShizuku)
                ?: readSysfsNode("/sys/class/power_supply/battery/batt_soh", hasRoot, hasShizuku)
            val sohVal = sohStr?.toIntOrNull()
            if (sohVal != null && sohVal in 1..100) {
                bhPercent = sohVal
            } else {
                val full = readSysfsNode("/sys/class/power_supply/battery/charge_full", hasRoot, hasShizuku)?.toLongOrNull()
                val design = readSysfsNode("/sys/class/power_supply/battery/charge_full_design", hasRoot, hasShizuku)?.toLongOrNull()
                if (full != null && design != null && design > 0 && full > 0) {
                    val calc = ((full * 100L) / design).toInt()
                    if (calc in 1..105) bhPercent = calc.coerceAtMost(100)
                }
            }
        }

        if (cycles == null || bhPercent == null) {
            val dump = runPrivilegedCommand("dumpsys battery", hasRoot, hasShizuku)
                ?: runRootCommand("dumpsys battery")
                ?: runShizukuCommandRaw("dumpsys battery")
                ?: try {
                    val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys battery"))
                    val out = BufferedReader(InputStreamReader(p.inputStream)).readText().trim()
                    try { p.waitFor() } catch (_: Exception) {}
                    out.ifEmpty { null }
                } catch (_: Exception) { null }
            if (dump != null) {
                for (line in dump.lines()) {
                    val trimmed = line.trim()
                    val value = trimmed.substringAfter(":", "").trim()
                        .removePrefix("[").removeSuffix("]")
                        .trim().filter { it.isDigit() || it == '-' }.toIntOrNull()
                    if (bhPercent == null && (trimmed.startsWith("mSavedBatteryAsoc:") || trimmed.startsWith("battery_asoc:") || trimmed.startsWith("ASOC:"))) {
                        if (value != null && value in 1..100) bhPercent = value
                    }
                    // mSavedBatteryUsage on Samsung is not a reliable full charge-cycle count; skip ambiguous fields.
                    if (cycles == null && (trimmed.startsWith("cycle_count:") || trimmed.startsWith("battery_cycle:"))) {
                        if (value != null && value > 0) cycles = value
                    }
                    if (bhPercent == null && trimmed.lowercase().startsWith("battery health:")) {
                        if (value != null && value in 1..100) bhPercent = value
                    }
                }
            }
        }

        if (cycles != null && cycles > 0) {
            cachedCyclesText = "$cycles Kali"
        }
        if (bhPercent != null && bhPercent in 1..100) {
            cachedBhText = "$bhPercent%"
        }
    }
}





