package com.batterytwin.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ───────────────────────── DATA MODELS ─────────────────────────

data class BatteryInfo(
    val level: Int = 100,
    val status: String = "Checking",
    val health: String = "Unknown",
    val temperature: Float = 0f
)

data class RamInfo(
    val total: Long = 0,
    val used: Long = 0,
    val available: Long = 0,
    val appRam: Int = 0
)

data class BatterySample(val timestamp: Long, val level: Int)

data class BatteryForecast(
    val drainRatePerHour: Double?,
    val minutesRemaining: Long?,
    val message: String
)

// A task the user may plan to run. ratePerHour = estimated battery % per hour.
data class TaskProfile(
    val name: String,
    val ratePerHour: Double,
    val usesNetwork: Boolean,
    val adaptiveFactor: Double,   // multiplier after adaptive optimisation (<1 = saving)
    val adaptiveAction: String
)

data class PlanResult(
    val totalRate: Double,        // % / hour while tasks run
    val idleRate: Double,         // % / hour after tasks finish
    val levels: List<Double>,     // battery level per minute (unclamped)
    val finalLevel: Double,       // level when the charger is reached
    val failMinute: Int?,         // minute at which battery hits 0 (null = survives)
    val probability: Double       // probability the plan completes
)

// ───────────────────────── CONSTANTS ─────────────────────────

private const val BASELINE_RATE = 2.5       // % / hour background drain
private const val ADAPTIVE_BASELINE = 0.6   // adaptive plan cuts background drain by 40%
private const val RESERVE_PERCENT = 5.0     // keep a safety reserve
private const val OVERLAP_FACTOR = 0.85     // screen/radio shared between concurrent tasks
private const val SAVER_THRESHOLD = 20.0    // conventional battery saver trigger
private const val SAVER_FACTOR = 0.85       // conventional saver only trims ~15%

private const val PREFS = "batterytwin_prefs"
private const val ADAPTIVE_BRIGHTNESS = 80  // 0-255 scale, about 31%

val taskCatalog = listOf(
    TaskProfile("Navigation", 9.0, true, 0.75, "Lower GPS update rate, dark map theme"),
    TaskProfile("Camera", 11.0, false, 0.85, "Disable flash/HDR, dim preview"),
    TaskProfile("Video Recording", 15.0, false, 0.80, "Record 1080p/30fps instead of 4K"),
    TaskProfile("Video Streaming", 12.0, true, 0.80, "Cap resolution to 720p, lower brightness"),
    TaskProfile("Gaming", 20.0, true, 0.70, "Cap frame rate to 30 FPS"),
    TaskProfile("Hotspot", 10.0, true, 0.85, "Limit connected devices, lower tx power"),
    TaskProfile("Video Call", 16.0, true, 0.80, "Disable HD video, noise-reduction off"),
    TaskProfile("Music", 3.0, false, 0.90, "Use offline playback, screen off")
)

// ───────────────────────── ACTIVITY ─────────────────────────

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BatteryTwinApp(applicationContext)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatteryTwinApp(context: Context) {

    var batteryInfo by remember { mutableStateOf(BatteryInfo()) }
    var cpuUsage by remember { mutableFloatStateOf(0f) }
    var ramInfo by remember { mutableStateOf(RamInfo()) }
    var batteryHistory by remember { mutableStateOf<List<BatterySample>>(emptyList()) }
    var cpuHistory by remember { mutableStateOf<List<Float>>(emptyList()) }

    // Planner inputs
    var selectedTasks by remember {
        mutableStateOf(setOf("Navigation", "Camera", "Video Recording"))
    }
    var durationMin by remember { mutableFloatStateOf(90f) }
    var chargeInMin by remember { mutableFloatStateOf(180f) }
    var weakSignal by remember { mutableStateOf(false) }

    // Calibration + adaptive state
    var calibrated by remember { mutableStateOf(loadCalibration(context)) }
    var calTask by remember { mutableStateOf(taskCatalog.first().name) }
    var calStartTime by remember { mutableStateOf<Long?>(null) }
    var calStartLevel by remember { mutableIntStateOf(0) }
    var calMessage by remember { mutableStateOf("") }
    var adaptiveActive by remember {
        mutableStateOf(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("adaptive_active", false)
        )
    }
    var autoApply by remember { mutableStateOf(false) }

    // Monitoring loop
    LaunchedEffect(Unit) {

        var previousCpu = Process.getElapsedCpuTime()
        var previousTime = SystemClock.elapsedRealtime()

        while (true) {

            val batteryIntent = context.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )

            batteryIntent?.let { intent ->
                val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val percentage = if (scale > 0) {
                    (rawLevel * 100f / scale).roundToInt().coerceIn(0, 100)
                } else 100

                val status = when (intent.getIntExtra(
                    BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN
                )) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                    BatteryManager.BATTERY_STATUS_FULL -> "Fully Charged"
                    BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not Charging"
                    else -> "Unknown"
                }

                val health = when (intent.getIntExtra(
                    BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN
                )) {
                    BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
                    BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
                    BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
                    BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
                    BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
                    else -> "Unknown"
                }

                val temperature =
                    intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f

                batteryInfo = BatteryInfo(percentage, status, health, temperature)

                batteryHistory = (
                        batteryHistory + BatterySample(SystemClock.elapsedRealtime(), percentage)
                        ).takeLast(1800)
            }

            // CPU
            val currentCpu = Process.getElapsedCpuTime()
            val currentTime = SystemClock.elapsedRealtime()
            val cpuDifference = currentCpu - previousCpu
            val timeDifference = currentTime - previousTime

            if (timeDifference > 0) {
                cpuUsage = (cpuDifference.toFloat() / timeDifference.toFloat() * 100f)
                    .coerceIn(0f, 100f)
                cpuHistory = (cpuHistory + cpuUsage).takeLast(30)
            }
            previousCpu = currentCpu
            previousTime = currentTime

            // RAM
            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)

            val totalRam = memoryInfo.totalMem / (1024 * 1024)
            val availableRam = memoryInfo.availMem / (1024 * 1024)
            val usedRam = (totalRam - availableRam).coerceAtLeast(0)

            val processMemory = Debug.MemoryInfo()
            Debug.getMemoryInfo(processMemory)

            ramInfo = RamInfo(totalRam, usedRam, availableRam, processMemory.totalPss / 1024)

            delay(2000)
        }
    }

    val charging = batteryInfo.status == "Charging" || batteryInfo.status == "Fully Charged"

    val forecast = remember(batteryHistory, batteryInfo.status, batteryInfo.level) {
        calculateBatteryForecast(batteryHistory, batteryInfo.level, charging)
    }

    // Workload prediction from CPU history (average + trend)
    val avgCpu = if (cpuHistory.isEmpty()) 0f else cpuHistory.average().toFloat()
    val cpuTrend = if (cpuHistory.size >= 10) {
        cpuHistory.takeLast(5).average().toFloat() -
                cpuHistory.dropLast(5).takeLast(5).average().toFloat()
    } else 0f
    val predictedCpu = (avgCpu + cpuTrend).coerceIn(0f, 100f)
    val workloadLabel = when {
        predictedCpu > 70f -> "High Workload"
        predictedCpu > 30f -> "Moderate Workload"
        else -> "Light Workload"
    }

    // Future-task simulation: conventional vs BatteryTwin adaptive plan.
    // Calibrated (measured) rates replace the default estimates.
    val tasks = taskCatalog.filter { it.name in selectedTasks }.map { t ->
        calibrated[t.name]?.let { t.copy(ratePerHour = it) } ?: t
    }
    val duration = durationMin.roundToInt()
    val chargeIn = max(chargeInMin.roundToInt(), duration)

    val conventional = remember(tasks, duration, chargeIn, weakSignal, batteryInfo.level, batteryInfo.temperature) {
        simulatePlan(tasks, batteryInfo.level, duration, chargeIn,
            weakSignal, batteryInfo.temperature, adaptive = false)
    }
    val adaptive = remember(tasks, duration, chargeIn, weakSignal, batteryInfo.level, batteryInfo.temperature) {
        simulatePlan(tasks, batteryInfo.level, duration, chargeIn,
            weakSignal, batteryInfo.temperature, adaptive = true)
    }

    val canWrite = Settings.System.canWrite(context)
    val atRisk = tasks.isNotEmpty() && conventional.probability < 0.8

    // Dynamic behaviour change: when the plan is at risk, apply the adaptive action automatically.
    LaunchedEffect(autoApply, atRisk, canWrite) {
        if (autoApply && atRisk && canWrite && !adaptiveActive) {
            if (applyAdaptiveBrightness(context)) adaptiveActive = true
        }
    }

    fun startCalibration() {
        val now = readBatteryNow(context)
        if (now == null || now.second) {
            calMessage = "Unplug the charger first. Calibration needs the battery to discharge."
        } else {
            calStartLevel = now.first
            calStartTime = SystemClock.elapsedRealtime()
            calMessage = ""
        }
    }

    fun finishCalibration() {
        val start = calStartTime ?: return
        val now = readBatteryNow(context)
        val minutes = (SystemClock.elapsedRealtime() - start) / 60000.0
        calStartTime = null

        if (now == null) {
            calMessage = "Could not read the battery. Try again."
            return
        }
        val drop = calStartLevel - now.first
        calMessage = when {
            now.second -> "Device was charging. Calibration discarded."
            minutes < 5.0 || drop < 2 ->
                "Too little data (%.1f min, %d%% drop). Run the task for 10+ minutes."
                    .format(Locale.getDefault(), minutes, drop)
            else -> {
                val measured = drop / (minutes / 60.0)
                // Subtract background drain so only the task's own cost is stored.
                val rate = (measured - BASELINE_RATE).coerceAtLeast(1.0)
                saveCalibration(context, calTask, rate)
                calibrated = calibrated + (calTask to rate)
                "Saved: $calTask costs about %.1f%%/hr (measured %.1f%%/hr in total)."
                    .format(Locale.getDefault(), rate, measured)
            }
        }
    }

    val background = Brush.verticalGradient(
        listOf(Color(0xFF0878E8), Color(0xFF0754B8), Color(0xFF063C91))
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(background)
            .verticalScroll(rememberScrollState())
            .padding(18.dp)
    ) {

        Spacer(Modifier.height(12.dp))
        Text("BatteryTwin", fontSize = 27.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(Modifier.height(24.dp))

        InfoCard(
            title = "Current Battery",
            value = "${batteryInfo.level}%",
            description = "Battery Status: ${batteryInfo.status}"
        )

        Spacer(Modifier.height(20.dp))
        SectionTitle("Battery Intelligence")

        InfoCard(
            title = "Battery Drain Rate",
            value = forecast.drainRatePerHour?.let {
                String.format(Locale.getDefault(), "%.2f%% / hour", it)
            } ?: "Collecting discharge data",
            description = when {
                charging -> "Forecast paused while charging"
                forecast.drainRatePerHour == null -> "Waiting for measurable battery discharge"
                else -> "Estimated from recent actual battery readings"
            }
        )

        InfoCard(
            title = "Battery Forecast",
            value = forecast.minutesRemaining?.let { formatDuration(it) } ?: when {
                batteryInfo.level <= 0 -> "Battery empty"
                charging -> "Charging"
                else -> "Not enough data"
            },
            description = forecast.message
        )

        // History graph
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Battery Consumption History", color = Color.White,
                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(15.dp))
                BatteryGraph(batteryHistory.takeLast(120))
                Spacer(Modifier.height(12.dp))
                Text("Session readings: ${batteryHistory.size}", color = Color.White, fontSize = 12.sp)
                Text("Graph uses actual readings collected while the app is running",
                    color = Color.White, fontSize = 11.sp)
            }
        }

        // ───────── WORKLOAD ─────────
        SectionTitle("Workload Intelligence")

        InfoCard(
            title = "Workload Prediction",
            value = workloadLabel,
            description = String.format(
                Locale.getDefault(),
                "Avg CPU %.1f%%, trend %+.1f%% → predicted next-minute CPU %.1f%% (app process)",
                avgCpu, cpuTrend, predictedCpu
            )
        )

        // ───────── FUTURE TASK SIMULATION ─────────
        SectionTitle("Future Task Simulation")

        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
        ) {
            Column(Modifier.padding(16.dp)) {

                Text("What do you plan to do?", color = Color.White,
                    fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))

                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    taskCatalog.forEach { task ->
                        FilterChip(
                            selected = task.name in selectedTasks,
                            onClick = {
                                selectedTasks = if (task.name in selectedTasks)
                                    selectedTasks - task.name else selectedTasks + task.name
                            },
                            label = { Text(task.name) },
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                Text("Task duration: $duration min", color = Color.White, fontSize = 13.sp)
                Slider(
                    value = durationMin,
                    onValueChange = { durationMin = it },
                    valueRange = 15f..240f
                )

                Text("Next charging opportunity in: $chargeIn min", color = Color.White, fontSize = 13.sp)
                Slider(
                    value = chargeInMin,
                    onValueChange = { chargeInMin = it },
                    valueRange = 30f..480f
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = weakSignal, onCheckedChange = { weakSignal = it })
                    Spacer(Modifier.width(10.dp))
                    Text("Weak network signal (+15% radio power)",
                        color = Color.White, fontSize = 12.sp)
                }
            }
        }

        val verdictColor = when {
            adaptive.probability >= 0.8 -> Color(0xFFB9F6CA)
            adaptive.probability >= 0.5 -> Color(0xFFFFE082)
            else -> Color(0xFFFF8A80)
        }

        InfoCard(
            title = "Can the device finish the workload?",
            value = if (tasks.isEmpty()) "Select tasks" else
                String.format(Locale.getDefault(), "%.0f%% likely (BatteryTwin)",
                    adaptive.probability * 100),
            description = if (tasks.isEmpty()) "Pick at least one task above." else
                String.format(
                    Locale.getDefault(),
                    "Without management: %.0f%% likely. Tasks need ~%.1f%%/hr combined.",
                    conventional.probability * 100, conventional.totalRate
                ),
            valueColor = verdictColor
        )

        // ───────── ADAPTIVE RESOURCE MANAGEMENT ─────────
        SectionTitle("Adaptive Resource Management")

        InfoCard(
            title = "Recommended Actions",
            value = if (tasks.isEmpty()) "No tasks" else "${tasks.size + 1} optimisations",
            description = (tasks.map { "• ${it.name}: ${it.adaptiveAction}" } +
                    "• Background: restrict sync, enable battery saver").joinToString("\n")
        )

        InfoCard(
            title = "Estimated Saving",
            value = String.format(
                Locale.getDefault(), "%.1f%% battery",
                (adaptive.levels.last() - conventional.levels.last()).coerceAtLeast(0.0)
            ),
            description = "Extra battery left at the charger compared with no management. " +
                    "Of the recommended actions, BatteryTwin applies only screen brightness (below)."
        )

        // ───────── LIVE ADAPTIVE MODE ─────────
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Live Adaptive Mode", color = Color.White,
                    fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(
                    if (adaptiveActive) "ACTIVE: screen brightness reduced" else "Off",
                    color = if (adaptiveActive) Color(0xFFB9F6CA) else Color(0xFFB9F5FF),
                    fontSize = 25.sp, fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Lowers system brightness to about 31% (never raises it) and restores " +
                            "your original setting when you tap Restore.",
                    color = Color.White, fontSize = 12.sp
                )
                Spacer(Modifier.height(10.dp))

                if (!canWrite) {
                    Text("Permission needed: allow BatteryTwin to modify system settings.",
                        color = Color(0xFFFFE082), fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = { openWriteSettings(context) }) {
                        Text("Grant permission")
                    }
                } else {
                    Row {
                        Button(
                            onClick = {
                                if (applyAdaptiveBrightness(context)) adaptiveActive = true
                            },
                            enabled = !adaptiveActive
                        ) { Text("Apply") }
                        Spacer(Modifier.width(10.dp))
                        OutlinedButton(
                            onClick = {
                                restoreBrightness(context)
                                adaptiveActive = false
                            },
                            enabled = adaptiveActive
                        ) { Text("Restore", color = Color.White) }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = autoApply, onCheckedChange = { autoApply = it })
                        Spacer(Modifier.width(10.dp))
                        Text("Auto-apply when the plan is at risk (<80% likely)",
                            color = Color.White, fontSize = 12.sp)
                    }
                }
            }
        }

        // ───────── CALIBRATION ─────────
        SectionTitle("Calibration (learn real task cost)")

        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Measure a task's real battery cost", color = Color.White,
                    fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "1) Pick a task and tap Start.  2) Leave this app and use that task, " +
                            "unplugged, for 10+ minutes.  3) Come back and tap Stop. " +
                            "The measured rate replaces the default estimate in all simulations.",
                    color = Color.White, fontSize = 12.sp
                )
                Spacer(Modifier.height(8.dp))

                val startedAt = calStartTime

                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    taskCatalog.forEach { t ->
                        FilterChip(
                            selected = calTask == t.name,
                            onClick = { if (startedAt == null) calTask = t.name },
                            label = { Text(t.name) },
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))

                if (startedAt == null) {
                    Button(onClick = { startCalibration() }) { Text("Start calibration") }
                } else {
                    val mins = (SystemClock.elapsedRealtime() - startedAt) / 60000.0
                    Text(
                        String.format(
                            Locale.getDefault(),
                            "Calibrating %s: %.1f min, %d%% used so far",
                            calTask, mins, calStartLevel - batteryInfo.level
                        ),
                        color = Color(0xFFFFE082), fontSize = 13.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = { finishCalibration() }) { Text("Stop and save") }
                }

                if (calMessage.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(calMessage, color = Color.White, fontSize = 12.sp)
                }

                Spacer(Modifier.height(10.dp))
                Text("Calibrated tasks", color = Color.White,
                    fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (calibrated.isEmpty()) {
                    Text("None yet. Using default estimates.", color = Color.White, fontSize = 12.sp)
                } else {
                    calibrated.forEach { (name, rate) ->
                        Text(String.format(Locale.getDefault(), "• %s: %.1f%% / hour", name, rate),
                            color = Color(0xFFB9F6CA), fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = {
                        clearCalibration(context)
                        calibrated = emptyMap()
                    }) { Text("Reset calibration", color = Color.White) }
                }
            }
        }

        // ───────── COMPARISON ─────────
        SectionTitle("BatteryTwin vs Conventional")

        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Projected battery until charging", color = Color.White,
                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                ComparisonGraph(conventional.levels, adaptive.levels)
                Spacer(Modifier.height(8.dp))
                Text("■ Yellow: conventional (reacts at ${SAVER_THRESHOLD.toInt()}%)",
                    color = Color(0xFFFFE082), fontSize = 12.sp)
                Text("■ Green: BatteryTwin adaptive plan",
                    color = Color(0xFFB9F6CA), fontSize = 12.sp)
            }
        }

        ComparisonRow("Battery when charger reached",
            formatLevel(conventional.finalLevel), formatLevel(adaptive.finalLevel))
        ComparisonRow("Battery dies at",
            conventional.failMinute?.let { "$it min" } ?: "Survives",
            adaptive.failMinute?.let { "$it min" } ?: "Survives")
        ComparisonRow("Completion probability",
            String.format(Locale.getDefault(), "%.0f%%", conventional.probability * 100),
            String.format(Locale.getDefault(), "%.0f%%", adaptive.probability * 100))
        ComparisonRow("Approach", "Reactive (low-battery alert)", "Predictive (plans ahead)")

        // ───────── CPU / RAM / DETAILS ─────────
        Spacer(Modifier.height(20.dp))
        SectionTitle("CPU Monitoring")
        InfoCard(
            title = "Application CPU Usage",
            value = String.format(Locale.getDefault(), "%.1f%%", cpuUsage),
            description = "CPU usage by BatteryTwin app process, not total device CPU"
        )

        SectionTitle("RAM Monitoring")
        InfoCard("Total RAM", "${ramInfo.total} MB", "Total device memory")
        InfoCard("Used RAM", "${ramInfo.used} MB", "Estimated memory currently in use")
        InfoCard("Available RAM", "${ramInfo.available} MB", "Memory currently available")
        InfoCard("BatteryTwin App RAM", "${ramInfo.appRam} MB", "Memory used by this application (PSS)")

        Spacer(Modifier.height(20.dp))
        SectionTitle("Battery Details")
        InfoCard("Battery Health", batteryInfo.health, "Health status reported by Android")
        InfoCard(
            "Temperature",
            String.format(Locale.getDefault(), "%.1f °C", batteryInfo.temperature),
            "Battery temperature reported by Android"
        )

        Spacer(Modifier.height(20.dp))
        Text(
            "BatteryTwin | Predictive Battery Intelligence",
            color = Color.LightGray, fontSize = 12.sp, modifier = Modifier.padding(8.dp)
        )
    }
}

// ───────────────────────── CALIBRATION + ADAPTIVE HELPERS ─────────────────────────

private fun loadCalibration(context: Context): Map<String, Double> {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return taskCatalog.mapNotNull { t ->
        val v = prefs.getFloat("rate_${t.name}", -1f)
        if (v > 0f) t.name to v.toDouble() else null
    }.toMap()
}

private fun saveCalibration(context: Context, task: String, rate: Double) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putFloat("rate_$task", rate.toFloat()).apply()
}

private fun clearCalibration(context: Context) {
    val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
    taskCatalog.forEach { editor.remove("rate_${it.name}") }
    editor.apply()
}

// Reads the battery directly, so calibration doesn't depend on the 2-second loop.
// Returns Pair(levelPercent, isCharging) or null.
private fun readBatteryNow(context: Context): Pair<Int, Boolean>? {
    val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?: return null
    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
    if (level < 0 || scale <= 0) return null
    val pct = (level * 100f / scale).roundToInt().coerceIn(0, 100)
    val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
    val charging = st == BatteryManager.BATTERY_STATUS_CHARGING ||
            st == BatteryManager.BATTERY_STATUS_FULL
    return Pair(pct, charging)
}

private fun openWriteSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_MANAGE_WRITE_SETTINGS,
        Uri.parse("package:${context.packageName}")
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

// Lowers system brightness and remembers the original values so they can be restored.
private fun applyAdaptiveBrightness(context: Context): Boolean {
    if (!Settings.System.canWrite(context)) return false
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val cr = context.contentResolver

    if (!prefs.getBoolean("adaptive_active", false)) {
        prefs.edit()
            .putInt("orig_brightness",
                Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128))
            .putInt("orig_mode",
                Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
            .putBoolean("adaptive_active", true)
            .apply()
    }

    val original = prefs.getInt("orig_brightness", 128)
    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS,
        minOf(original, ADAPTIVE_BRIGHTNESS))
    return true
}

private fun restoreBrightness(context: Context) {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (Settings.System.canWrite(context) && prefs.getBoolean("adaptive_active", false)) {
        val cr = context.contentResolver
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS,
            prefs.getInt("orig_brightness", 128))
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
            prefs.getInt("orig_mode", Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
    }
    prefs.edit().putBoolean("adaptive_active", false).apply()
}

// ───────────────────────── SIMULATION ENGINE ─────────────────────────

private fun simulatePlan(
    tasks: List<TaskProfile>,
    startLevel: Int,
    durationMin: Int,
    chargeInMin: Int,
    weakSignal: Boolean,
    temperature: Float,
    adaptive: Boolean
): PlanResult {

    val tempFactor = if (temperature > 38f) 1.10 else 1.0

    val taskRate = tasks.sumOf { t ->
        var r = t.ratePerHour
        if (weakSignal && t.usesNetwork) r *= 1.15
        if (adaptive) r *= t.adaptiveFactor
        r
    } * (if (tasks.size > 1) OVERLAP_FACTOR else 1.0)

    val idleRate = BASELINE_RATE * (if (adaptive) ADAPTIVE_BASELINE else 1.0) * tempFactor
    val totalRate = (taskRate * tempFactor) + idleRate

    // Minute-by-minute projection until the next charging opportunity
    val levels = ArrayList<Double>(chargeInMin + 1)
    var level = startLevel.toDouble()
    levels.add(level)
    var failMinute: Int? = null

    for (m in 1..chargeInMin) {
        var rate = if (m <= durationMin) totalRate else idleRate
        // Conventional systems only react at the saver threshold.
        if (!adaptive && level <= SAVER_THRESHOLD) rate *= SAVER_FACTOR
        level -= rate / 60.0
        levels.add(level)
        if (failMinute == null && level <= 0.0) failMinute = m
    }

    val finalLevel = levels.last()
    val consumed = (startLevel - finalLevel).coerceAtLeast(0.1)
    val sigma = max(1.0, consumed * 0.20)   // ±20% uncertainty in consumption
    val probability = normalCdf((finalLevel - RESERVE_PERCENT) / sigma)

    return PlanResult(totalRate, idleRate, levels, finalLevel, failMinute, probability)
}

private fun normalCdf(z: Double): Double = 0.5 * (1.0 + erf(z / sqrt(2.0)))

private fun erf(x: Double): Double {
    val sign = if (x < 0) -1.0 else 1.0
    val ax = abs(x)
    val t = 1.0 / (1.0 + 0.3275911 * ax)
    val y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t
            - 0.284496736) * t + 0.254829592) * t * exp(-ax * ax)
    return sign * y
}

private fun formatLevel(v: Double): String =
    if (v <= 0.0) "0% (empty)" else String.format(Locale.getDefault(), "%.0f%%", v)

// ───────────────────────── FORECAST ─────────────────────────

private fun calculateBatteryForecast(
    samples: List<BatterySample>,
    currentLevel: Int,
    charging: Boolean
): BatteryForecast {

    if (charging) return BatteryForecast(null, null, "Battery forecasting is paused while charging.")
    if (currentLevel <= 0) return BatteryForecast(null, 0, "The reported battery level is 0%.")
    if (samples.size < 2) return BatteryForecast(null, null, "Keep BatteryTwin running while the battery discharges.")

    val newestTime = samples.last().timestamp
    val windowStart = newestTime - 15L * 60L * 1000L
    val recent = samples.filter { it.timestamp >= windowStart }

    if (recent.size < 2) return BatteryForecast(null, null, "Collect more readings before estimating remaining time.")

    val oldest = recent.first()
    val newest = recent.last()
    val elapsedMillis = newest.timestamp - oldest.timestamp
    val actualDrop = oldest.level - newest.level

    if (elapsedMillis < 60_000L || actualDrop <= 0) {
        return BatteryForecast(null, null, "Waiting for a measurable battery decrease over at least one minute.")
    }

    val origin = oldest.timestamp.toDouble()
    val points = recent.map { Pair((it.timestamp - origin) / 3_600_000.0, it.level.toDouble()) }
    val meanX = points.map { it.first }.average()
    val meanY = points.map { it.second }.average()

    var numerator = 0.0
    var denominator = 0.0
    for ((x, y) in points) {
        numerator += (x - meanX) * (y - meanY)
        denominator += (x - meanX) * (x - meanX)
    }

    if (denominator <= 0.0) return BatteryForecast(null, null, "Not enough time-separated readings for a stable estimate.")

    val drainRate = -(numerator / denominator)
    if (!drainRate.isFinite() || drainRate <= 0.0) {
        return BatteryForecast(null, null, "No consistent discharge trend has been detected yet.")
    }

    val minutes = ((currentLevel / drainRate) * 60.0).toLong().coerceAtLeast(1L)
    return BatteryForecast(
        drainRate, minutes,
        "Estimated from recent discharge. Actual time varies with workload, screen use, signal and temperature."
    )
}

private fun formatDuration(totalMinutes: Long): String {
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) "$hours hr $minutes min" else "$minutes min"
}

// ───────────────────────── GRAPHS ─────────────────────────

@Composable
fun BatteryGraph(samples: List<BatterySample>) {
    Canvas(Modifier.fillMaxWidth().height(180.dp)) {
        val pad = 8f
        val w = size.width - 2 * pad
        val h = size.height - 2 * pad

        for (i in 0..4) {
            val y = pad + h * i / 4
            drawLine(Color(0x55FFFFFF), Offset(pad, y), Offset(size.width - pad, y), 1f)
        }
        if (samples.size < 2) return@Canvas

        val points = samples.mapIndexed { index, s ->
            Offset(
                pad + (index.toFloat() / (samples.size - 1)) * w,
                pad + ((100 - s.level.coerceIn(0, 100)) / 100f) * h
            )
        }
        for (i in 0 until points.size - 1) {
            drawLine(Color(0xFFFFE082), points[i], points[i + 1], 3f)
        }
        points.forEach { drawCircle(Color.White, 2.5f, it) }
    }
}

@Composable
fun ComparisonGraph(conventional: List<Double>, adaptive: List<Double>) {
    Canvas(Modifier.fillMaxWidth().height(180.dp)) {
        val pad = 8f
        val w = size.width - 2 * pad
        val h = size.height - 2 * pad

        for (i in 0..4) {
            val y = pad + h * i / 4
            drawLine(Color(0x55FFFFFF), Offset(pad, y), Offset(size.width - pad, y), 1f)
        }

        fun plot(values: List<Double>, color: Color) {
            if (values.size < 2) return
            val pts = values.mapIndexed { i, v ->
                Offset(
                    pad + (i.toFloat() / (values.size - 1)) * w,
                    pad + ((100.0 - v.coerceIn(0.0, 100.0)) / 100.0).toFloat() * h
                )
            }
            for (i in 0 until pts.size - 1) drawLine(color, pts[i], pts[i + 1], 4f)
        }

        plot(conventional, Color(0xFFFFE082))
        plot(adaptive, Color(0xFFB9F6CA))
    }
}

// ───────────────────────── UI COMPONENTS ─────────────────────────

@Composable
fun SectionTitle(title: String) {
    Text(
        text = title, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 10.dp, bottom = 12.dp)
    )
}

@Composable
fun InfoCard(
    title: String,
    value: String,
    description: String,
    valueColor: Color = Color(0xFFB9F5FF)
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(value, color = valueColor, fontSize = 25.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(5.dp))
            Text(description, color = Color.White, fontSize = 12.sp)
        }
    }
}

@Composable
fun ComparisonRow(label: String, conventional: String, adaptive: String) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF079FD9))
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Conventional: $conventional", color = Color(0xFFFFE082), fontSize = 12.sp)
                Text("BatteryTwin: $adaptive", color = Color(0xFFB9F6CA), fontSize = 12.sp)
            }
        }
    }
}
