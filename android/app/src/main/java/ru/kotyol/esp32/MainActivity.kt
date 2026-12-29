package ru.kotyol.esp32

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AreaChart
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GpsFixed
import androidx.compose.material.icons.rounded.Leaderboard
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

private val BgDark = Color(0xFF111318)
private val SurfaceCard = Color(0xFF1B1D24)
private val SurfaceHigh = Color(0xFF262932)
private val PrimaryBlue = Color(0xFFA8C7FA)
private val OnPrimaryBlue = Color(0xFF062E6F)
private val Emerald = Color(0xFF34D399)
private val Rose = Color(0xFFFB7185)
private val Amber = Color(0xFFFCD34D)
private val OutlineSoft = Color(0x17FFFFFF)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BoilerMonitorService.start(this)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgDark,
                    surface = SurfaceCard,
                    primary = PrimaryBlue,
                    onPrimary = OnPrimaryBlue
                )
            ) {
                BoilerAppRoot()
            }
        }
    }
}

@Composable
fun BoilerAppRoot() {
    val ctx = LocalContext.current
    var uiScale by remember { mutableStateOf(AppPrefs.getUiScale(ctx)) }
    var showSettings by remember { mutableStateOf(false) }
    var serverRefreshTick by remember { mutableStateOf(0) }

    val baseDensity = LocalDensity.current
    val scaledDensity = remember(baseDensity, uiScale) {
        Density(
            density = baseDensity.density * uiScale,
            fontScale = baseDensity.fontScale
        )
    }

    Box(modifier = Modifier.fillMaxSize().background(BgDark)) {
        // App content scales live via overridden density
        CompositionLocalProvider(LocalDensity provides scaledDensity) {
            BoilerDashboardScreen(
                onOpenSettings = { showSettings = true },
                serverRefreshTick = serverRefreshTick
            )
        }

        // Settings overlay lives OUTSIDE scaledDensity so the slider stays rock-steady under the thumb
        if (showSettings) {
            SettingsOverlay(
                initialUrl = AppPrefs.getServerUrl(ctx),
                uiScale = uiScale,
                onScaleChange = { next ->
                    uiScale = next
                    AppPrefs.setUiScale(ctx, next)
                },
                onSaveUrl = { url ->
                    AppPrefs.setServerUrl(ctx, url)
                    serverRefreshTick++
                    showSettings = false
                },
                onDismiss = { showSettings = false }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoilerDashboardScreen(
    onOpenSettings: () -> Unit = {},
    serverRefreshTick: Int = 0
) {
    val ctx = LocalContext.current
    val api = remember { BoilerApi(ctx) }
    val scope = rememberCoroutineScope()

    var status by remember { mutableStateOf<BoilerStatus?>(null) }
    var telemetry by remember { mutableStateOf<List<TelemetryPoint>>(emptyList()) }
    var stats by remember { mutableStateOf<BoilerStats?>(null) }
    var selectedStatPeriod by remember { mutableStateOf("last_24h") }
    var selectedStatsMonth by remember { mutableStateOf<String?>(null) }
    var selectedHours by remember { mutableStateOf<Int?>(24) }
    var selectedDate by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    var tempMinInput by remember { mutableStateOf(5.0) }
    var tempMaxInput by remember { mutableStateOf(8.0) }
    var hourlyInput by remember { mutableStateOf(true) }
    var alertsInput by remember { mutableStateOf(true) }
    var modeInput by remember { mutableStateOf("auto") }
    var inputsInitialized by remember { mutableStateOf(false) }

    var showLoginDialog by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var activeTab by remember { mutableStateOf(0) }
    var scrubMode by remember { mutableStateOf(false) }
    var showTempLayer by remember { mutableStateOf(true) }
    var showHeatingLayer by remember { mutableStateOf(true) }
    var showOfflineLayer by remember { mutableStateOf(true) }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun reloadAll() {
        scope.launch {
            runCatching { api.fetchStatus() }.onSuccess { s ->
                status = s
                if (!inputsInitialized) {
                    tempMinInput = s.tempMin
                    tempMaxInput = s.tempMax
                    hourlyInput = s.hourlyEnabled
                    alertsInput = s.alertsEnabled
                    modeInput = s.manualOverride
                    inputsInitialized = true
                }
                errorMsg = null
            }.onFailure { errorMsg = "Нет связи с сервером" }

            runCatching { api.fetchTelemetry(selectedHours, selectedDate) }.onSuccess {
                telemetry = it
            }
        }
    }

    fun reloadStats(dateOverride: String? = selectedDate, monthOverride: String? = selectedStatsMonth) {
        scope.launch {
            runCatching { api.fetchStats(dateOverride, monthOverride) }.onSuccess {
                stats = it
                if (selectedStatsMonth == null) selectedStatsMonth = it.selectedMonth
            }
        }
    }

    LaunchedEffect(selectedHours, selectedDate, serverRefreshTick) {
        while (true) {
            reloadAll()
            delay(5000)
        }
    }

    LaunchedEffect(selectedDate, selectedStatsMonth, serverRefreshTick) {
        while (true) {
            reloadStats(selectedDate, selectedStatsMonth)
            delay(30_000)
        }
    }

    Scaffold(
        containerColor = BgDark,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BgDark)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Газовый котёл", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    val online = status?.online == true
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (online) Emerald.copy(alpha = 0.15f) else Rose.copy(alpha = 0.15f))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(if (online) Emerald else Rose))
                        Text(if (online) "Онлайн" else "Оффлайн", fontSize = 11.sp, color = if (online) Emerald else Rose)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Настройки", tint = Color(0xFF94A3B8))
                    }
                    val auth = status?.authenticated == true
                    Button(
                        onClick = {
                            if (auth) scope.launch { api.logout(); reloadAll() } else showLoginDialog = true
                        },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (auth) SurfaceHigh else PrimaryBlue,
                            contentColor = if (auth) Color.White else OnPrimaryBlue
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(if (auth) "Выйти" else "Войти", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        bottomBar = {
            FloatingTabBar(
                activeTab = activeTab,
                onSelect = { activeTab = it }
            )
        }
    ) { pad ->
        AnimatedContent(
            targetState = activeTab,
            transitionSpec = {
                val forward = targetState > initialState
                (slideInHorizontally(animationSpec = tween(220)) { w -> if (forward) w / 6 else -w / 6 } +
                    fadeIn(animationSpec = tween(200))) togetherWith
                    (slideOutHorizontally(animationSpec = tween(180)) { w -> if (forward) -w / 8 else w / 8 } +
                        fadeOut(animationSpec = tween(140)))
            },
            label = "mainTabs",
            modifier = Modifier
                .padding(pad)
                .fillMaxSize()
        ) { tab ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (status != null && status?.online == false) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(Rose.copy(alpha = 0.12f))
                            .border(1.dp, Rose.copy(alpha = 0.3f), RoundedCornerShape(24.dp))
                            .padding(14.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Нет связи с контроллером ESP32", color = Color(0xFFFFE4E6), fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text("Данные могут быть устаревшими — котёл работает автономно", color = Rose.copy(alpha = 0.85f), fontSize = 12.sp)
                        }
                    }
                }

                errorMsg?.let {
                    Text(it, color = Rose, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp))
                }

                when (tab) {
                    0 -> {
                        // KPI 2x2
                        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            M3Card(Modifier.weight(1f).fillMaxHeight()) {
                                Text("ТЕМПЕРАТУРА", fontSize = 11.sp, color = Color(0xFF94A3B8), fontWeight = FontWeight.Medium)
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    status?.lastTemp?.let { String.format("%.1f °C", it) } ?: "-- °C",
                                    fontSize = 28.sp, fontWeight = FontWeight.Bold, color = PrimaryBlue
                                )
                            }
                            M3Card(Modifier.weight(1f).fillMaxHeight()) {
                                Text("СОСТОЯНИЕ", fontSize = 11.sp, color = Color(0xFF94A3B8), fontWeight = FontWeight.Medium)
                                Spacer(Modifier.height(6.dp))
                                val on = status?.boilerOn == true
                                Text(if (on) "ВКЛЮЧЁН" else "ВЫКЛЮЧЕН", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (on) Emerald else Color(0xFF94A3B8))
                                Spacer(Modifier.height(6.dp))
                                val reasonLabel = mapReason(status?.activeReason)
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (on) Emerald.copy(alpha = 0.15f) else Color.White.copy(alpha = 0.08f))
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(reasonLabel, fontSize = 11.sp, color = if (on) Emerald else Color(0xFFCBD5E1))
                                }
                            }
                        }

                        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            M3Card(Modifier.weight(1f).fillMaxHeight()) {
                                Text("ГИСТЕРЕЗИС", fontSize = 11.sp, color = Color(0xFF94A3B8), fontWeight = FontWeight.Medium)
                                Spacer(Modifier.height(6.dp))
                                val minT = status?.tempMin ?: 5.0
                                val maxT = status?.tempMax ?: 8.0
                                Text("$minT – $maxT °C", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Amber)
                                Spacer(Modifier.height(4.dp))
                                Text("перегрев ≥ ${status?.overheatLimit?.toInt() ?: 93} °C", fontSize = 11.sp, color = Color(0xFF94A3B8))
                            }
                            M3Card(Modifier.weight(1f).fillMaxHeight()) {
                                Text("ПРИОРИТЕТ", fontSize = 11.sp, color = Color(0xFF94A3B8), fontWeight = FontWeight.Medium)
                                Spacer(Modifier.height(6.dp))
                                listOf("Перегрев", "Прямая команда", "Почасовой (5 мин)", "Гистерезис").forEachIndexed { idx, item ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("${idx + 1}.", fontSize = 11.sp, color = Color(0xFF64748B), modifier = Modifier.width(14.dp))
                                        Text(item, fontSize = 11.sp, color = Color(0xFFCBD5E1))
                                    }
                                }
                            }
                        }

                        // Control card right on Home tab — zero scrolling to switch boiler!
                        val isAuth = status?.authenticated == true
                        M3Card(Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Управление", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                if (!isAuth) {
                                    Text("Нужен вход", fontSize = 11.sp, color = PrimaryBlue)
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            ModeSegmentedSelector(
                                current = modeInput,
                                enabled = isAuth,
                                onSelect = { mode ->
                                    modeInput = mode
                                    scope.launch {
                                        api.sendControl(manualOverride = mode).onSuccess { reloadAll() }
                                    }
                                }
                            )
                            Spacer(Modifier.height(14.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TempStepper("Мин. °C", tempMinInput, isAuth, Modifier.weight(1f)) { delta ->
                                    val next = round((tempMinInput + delta) * 10.0) / 10.0
                                    if (next >= 1.0 && next < tempMaxInput) {
                                        tempMinInput = next
                                        scope.launch { api.sendControl(tempMin = next, tempMax = tempMaxInput).onSuccess { reloadAll() } }
                                    }
                                }
                                TempStepper("Макс. °C", tempMaxInput, isAuth, Modifier.weight(1f)) { delta ->
                                    val next = round((tempMaxInput + delta) * 10.0) / 10.0
                                    if (next <= 85.0 && next > tempMinInput) {
                                        tempMaxInput = next
                                        scope.launch { api.sendControl(tempMin = tempMinInput, tempMax = next).onSuccess { reloadAll() } }
                                    }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            ToggleRow("Почасовой прогрев (5 мин/час)", hourlyInput, isAuth) { checked ->
                                hourlyInput = checked
                                scope.launch { api.sendControl(hourlyEnabled = checked).onSuccess { reloadAll() } }
                            }
                            Spacer(Modifier.height(8.dp))
                            ToggleRow("Уведомления", alertsInput, isAuth) { checked ->
                                alertsInput = checked
                                scope.launch { api.sendControl(alertsEnabled = checked).onSuccess { reloadAll() } }
                            }
                        }
                    }

                    1 -> {
                        // Compact live readout strip on Chart tab
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(22.dp))
                                .background(SurfaceCard)
                                .border(1.dp, OutlineSoft, RoundedCornerShape(22.dp))
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                status?.lastTemp?.let { String.format("%.1f °C", it) } ?: "-- °C",
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                                color = PrimaryBlue
                            )
                            val on = status?.boilerOn == true
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    if (on) "ВКЛЮЧЁН" else "ВЫКЛЮЧЕН",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (on) Emerald else Color(0xFF94A3B8)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (on) Emerald.copy(alpha = 0.15f) else Color.White.copy(alpha = 0.08f))
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        mapReason(status?.activeReason),
                                        fontSize = 11.sp,
                                        color = if (on) Emerald else Color(0xFFCBD5E1)
                                    )
                                }
                            }
                        }

                        // Chart card
                        M3Card(Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("График температуры", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(if (scrubMode) PrimaryBlue.copy(alpha = 0.22f) else SurfaceHigh)
                                            .border(
                                                1.dp,
                                                if (scrubMode) PrimaryBlue.copy(alpha = 0.5f) else OutlineSoft,
                                                CircleShape
                                            )
                                            .clickable { scrubMode = !scrubMode }
                                            .padding(horizontal = 10.dp, vertical = 5.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                Icons.Rounded.GpsFixed,
                                                contentDescription = "Режим прицела",
                                                tint = if (scrubMode) PrimaryBlue else Color(0xFF94A3B8),
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Text(
                                                "Замер",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = if (scrubMode) PrimaryBlue else Color(0xFFCBD5E1)
                                            )
                                        }
                                    }
                                    IconButton(onClick = { showDatePicker = true }, modifier = Modifier.size(32.dp)) {
                                        Icon(Icons.Rounded.CalendarMonth, contentDescription = "Дата", tint = PrimaryBlue)
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(SurfaceHigh)
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                listOf(6 to "6ч", 24 to "24ч", 72 to "3д").forEach { (h, label) ->
                                    val active = selectedDate == null && selectedHours == h
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(if (active) PrimaryBlue.copy(alpha = 0.2f) else Color.Transparent)
                                            .clickable { selectedDate = null; selectedHours = h }
                                            .padding(horizontal = 12.dp, vertical = 5.dp)
                                    ) {
                                        Text(label, fontSize = 12.sp, color = if (active) PrimaryBlue else Color(0xFFCBD5E1), fontWeight = FontWeight.Medium)
                                    }
                                }
                                if (selectedDate != null) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(PrimaryBlue.copy(alpha = 0.2f))
                                            .padding(horizontal = 12.dp, vertical = 5.dp)
                                    ) {
                                        Text(selectedDate!!, fontSize = 12.sp, color = PrimaryBlue, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                LegendToggleChip("Температура", PrimaryBlue, showTempLayer) { showTempLayer = !showTempLayer }
                                LegendToggleChip("Нагрев", Emerald, showHeatingLayer) { showHeatingLayer = !showHeatingLayer }
                                LegendToggleChip("Нет связи", Rose, showOfflineLayer) { showOfflineLayer = !showOfflineLayer }
                            }
                            Spacer(Modifier.height(8.dp))
                            TemperatureChart(
                                points = telemetry,
                                periodKey = "${selectedHours}_${selectedDate}",
                                scrubMode = scrubMode,
                                showTemp = showTempLayer,
                                showHeating = showHeatingLayer,
                                showOffline = showOfflineLayer,
                                onLoadRange = { startIso, endIso -> api.fetchTelemetryRange(startIso, endIso) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    else -> {
                        // Runtime & gas summary card
                        RuntimeStatsCard(
                            stats = stats,
                            activePeriod = selectedStatPeriod,
                            isAuth = status?.authenticated == true,
                            onSelectPeriod = { selectedStatPeriod = it },
                            onShiftMonth = { delta ->
                                val base = selectedStatsMonth ?: stats?.selectedMonth ?: return@RuntimeStatsCard
                                val curYm = java.time.YearMonth.now()
                                val nextYm = runCatching { java.time.YearMonth.parse(base).plusMonths(delta.toLong()) }.getOrNull()
                                    ?: return@RuntimeStatsCard
                                if (nextYm.isAfter(curYm)) return@RuntimeStatsCard
                                val nextKey = nextYm.toString()
                                selectedStatsMonth = nextKey
                                selectedStatPeriod = "month"
                                reloadStats(selectedDate, nextKey)
                            },
                            onSelectDay = { dateStr ->
                                // Keep summary scrubbing purely local; only sync when opening chart tab
                                selectedStatPeriod = "day"
                            },
                            onOpenDayChart = { dateStr ->
                                selectedDate = dateStr
                                selectedStatsMonth = dateStr.take(7)
                                selectedHours = null
                                selectedStatPeriod = "day"
                                activeTab = 1
                            },
                            onUpdateGas = { rate, tariff ->
                                scope.launch {
                                    api.sendControl(gasM3PerHour = rate, gasTariff = tariff)
                                        .onSuccess { reloadStats(selectedDate, selectedStatsMonth) }
                                }
                            }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showLoginDialog) {
        var user by remember { mutableStateOf("") }
        var pass by remember { mutableStateOf("") }
        var loginErr by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showLoginDialog = false },
            containerColor = SurfaceCard,
            title = { Text("Вход в управление", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    loginErr?.let { Text(it, color = Rose, fontSize = 12.sp) }
                    OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Логин") }, singleLine = true)
                    OutlinedTextField(value = pass, onValueChange = { pass = it }, label = { Text("Пароль") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            api.login(user, pass)
                                .onSuccess { showLoginDialog = false; reloadAll() }
                                .onFailure { loginErr = it.message }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = OnPrimaryBlue)
                ) { Text("Войти") }
            },
            dismissButton = {
                TextButton(onClick = { showLoginDialog = false }) { Text("Отмена") }
            }
        )
    }

    if (showDatePicker) {
        val state = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { ms ->
                        val dt = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
                        val picked = dt.format(DateTimeFormatter.ISO_LOCAL_DATE)
                        selectedDate = picked
                        selectedStatsMonth = picked.take(7)
                        selectedHours = null
                    }
                    showDatePicker = false
                }) { Text("Выбрать") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Отмена") }
            }
        ) {
            DatePicker(state = state)
        }
    }
}

@Composable
fun SettingsOverlay(
    initialUrl: String,
    uiScale: Float,
    onScaleChange: (Float) -> Unit,
    onSaveUrl: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var urlInput by remember { mutableStateOf(initialUrl) }
    var isDraggingScale by remember { mutableStateOf(false) }

    // Xiaomi-brightness behavior: fade out backdrop and dialog chrome while dragging scale slider
    val backdropAlpha by animateFloatAsState(
        targetValue = if (isDraggingScale) 0f else 0.58f,
        animationSpec = tween(160),
        label = "settingsBackdrop"
    )
    val chromeAlpha by animateFloatAsState(
        targetValue = if (isDraggingScale) 0f else 1f,
        animationSpec = tween(140),
        label = "settingsChrome"
    )
    val pillBgAlpha by animateFloatAsState(
        targetValue = if (isDraggingScale) 0.92f else 0f,
        animationSpec = tween(140),
        label = "sliderPillBg"
    )
    val percent = (uiScale * 100f).roundToInt()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = backdropAlpha))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !isDraggingScale
            ) { onDismiss() },
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {}
                .clip(RoundedCornerShape(28.dp))
                .background(SurfaceCard.copy(alpha = chromeAlpha))
                .border(1.dp, OutlineSoft.copy(alpha = chromeAlpha * OutlineSoft.alpha), RoundedCornerShape(28.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                "Настройки",
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                modifier = Modifier.graphicsLayer { alpha = chromeAlpha }
            )

            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                label = { Text("Адрес сервера") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = chromeAlpha }
            )

            // Scale slider stays fully opaque in its own floating pill while everything else fades away
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(SurfaceCard.copy(alpha = pillBgAlpha))
                    .border(
                        width = if (isDraggingScale) 1.dp else 0.dp,
                        color = PrimaryBlue.copy(alpha = if (isDraggingScale) 0.45f else 0f),
                        shape = RoundedCornerShape(20.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Масштаб интерфейса", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color(0xFFE2E8F0))
                    Text(
                        "$percent%",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = PrimaryBlue
                    )
                }
                Slider(
                    value = uiScale,
                    onValueChange = { raw ->
                        isDraggingScale = true
                        val snapped = if (abs(raw - 1.0f) < 0.02f) 1.0f else (raw * 100f).roundToInt() / 100f
                        onScaleChange(snapped.coerceIn(0.75f, 1.30f))
                    },
                    onValueChangeFinished = {
                        isDraggingScale = false
                    },
                    valueRange = 0.75f..1.30f,
                    colors = SliderDefaults.colors(
                        thumbColor = PrimaryBlue,
                        activeTrackColor = PrimaryBlue,
                        inactiveTrackColor = SurfaceHigh
                    )
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { alpha = chromeAlpha },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Потяните ползунок для предпросмотра", fontSize = 11.sp, color = Color(0xFF64748B))
                    TextButton(
                        onClick = { onScaleChange(1.0f) },
                        enabled = !isDraggingScale && abs(uiScale - 1.0f) > 0.005f,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("100%", fontSize = 11.sp, color = if (abs(uiScale - 1.0f) > 0.005f) PrimaryBlue else Color(0xFF475569))
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = chromeAlpha },
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !isDraggingScale
                ) { Text("Закрыть") }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onSaveUrl(urlInput) },
                    enabled = !isDraggingScale,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = OnPrimaryBlue)
                ) { Text("Сохранить") }
            }
        }
    }
}

@Composable
fun M3Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(28.dp))
            .background(SurfaceCard)
            .border(1.dp, OutlineSoft, RoundedCornerShape(28.dp))
            .padding(16.dp),
        content = content
    )
}

@Composable
fun ModeSegmentedSelector(current: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val modes = listOf("auto" to "Авто", "force_on" to "Вкл", "force_off" to "Выкл")
    val activeIdx = modes.indexOfFirst { it.first == current }.coerceAtLeast(0)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(SurfaceHigh)
            .border(1.dp, OutlineSoft, CircleShape)
            .padding(4.dp)
    ) {
        val segWidth = maxWidth / 3f
        val offset by animateDpAsState(
            targetValue = segWidth * activeIdx,
            animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow),
            label = "slider"
        )
        val sliderColor by animateColorAsState(
            targetValue = when (activeIdx) {
                1 -> Emerald.copy(alpha = 0.22f)
                2 -> Rose.copy(alpha = 0.22f)
                else -> PrimaryBlue.copy(alpha = 0.22f)
            },
            animationSpec = tween(250),
            label = "sliderColor"
        )
        Box(
            modifier = Modifier
                .offset(x = offset)
                .width(segWidth)
                .height(38.dp)
                .clip(CircleShape)
                .background(sliderColor)
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            modes.forEachIndexed { i, (key, label) ->
                val activeColor = when (i) {
                    1 -> Emerald
                    2 -> Rose
                    else -> PrimaryBlue
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(CircleShape)
                        .clickable(enabled = enabled) { onSelect(key) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (i == activeIdx) activeColor else Color(0xFF94A3B8)
                    )
                }
            }
        }
    }
}

@Composable
fun TempStepper(label: String, value: Double, enabled: Boolean, modifier: Modifier = Modifier, onStep: (Double) -> Unit) {
    Column(modifier = modifier) {
        Text(label, fontSize = 12.sp, color = Color(0xFF94A3B8))
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceHigh)
                .border(1.dp, OutlineSoft, RoundedCornerShape(16.dp))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = { onStep(-0.5) }, enabled = enabled, modifier = Modifier.size(32.dp)) {
                Text("−", fontSize = 18.sp, color = Color.White)
            }
            Text(String.format("%.1f", value), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            IconButton(onClick = { onStep(0.5) }, enabled = enabled, modifier = Modifier.size(32.dp)) {
                Text("+", fontSize = 18.sp, color = Color.White)
            }
        }
    }
}

@Composable
fun ToggleRow(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceHigh.copy(alpha = 0.7f))
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(title, fontSize = 13.sp, color = Color(0xFFE2E8F0))
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onChange else null,
            colors = SwitchDefaults.colors(checkedThumbColor = OnPrimaryBlue, checkedTrackColor = PrimaryBlue)
        )
    }
}

private fun pickNiceTimeStepMs(visSpanMs: Long, targetTicks: Int = 5): Long {
    val candidates = longArrayOf(
        60_000L, 2 * 60_000L, 5 * 60_000L, 10 * 60_000L, 15 * 60_000L, 30 * 60_000L,
        3_600_000L, 2 * 3_600_000L, 3 * 3_600_000L, 4 * 3_600_000L,
        6 * 3_600_000L, 12 * 3_600_000L, 24 * 3_600_000L
    )
    val ideal = (visSpanMs / targetTicks.coerceAtLeast(2)).coerceAtLeast(60_000L)
    return candidates.firstOrNull { it >= ideal } ?: candidates.last()
}

private fun computeTimeTicks(visStartMs: Long, visEndMs: Long, zone: ZoneId): List<Long> {
    val span = (visEndMs - visStartMs).coerceAtLeast(1L)
    val stepMs = pickNiceTimeStepMs(span, targetTicks = 4)
    val startDayStartMs = Instant.ofEpochMilli(visStartMs)
        .atZone(zone)
        .toLocalDate()
        .atStartOfDay(zone)
        .toInstant()
        .toEpochMilli()
    val offsetFromDay = (visStartMs - startDayStartMs).coerceAtLeast(0L)
    var tickMs = startDayStartMs + ((offsetFromDay + stepMs - 1) / stepMs) * stepMs
    val ticks = mutableListOf<Long>()
    while (tickMs <= visEndMs) {
        if (tickMs >= visStartMs) ticks.add(tickMs)
        tickMs += stepMs
    }
    if (ticks.isEmpty()) {
        ticks.add(visStartMs + span / 2L)
    }
    return ticks
}

@Composable
fun LegendToggleChip(label: String, color: Color, active: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (active) color.copy(alpha = 0.10f) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (active) color else color.copy(alpha = 0.28f))
        )
        Text(
            label,
            fontSize = 11.sp,
            color = if (active) Color(0xFFCBD5E1) else Color(0xFF64748B),
            textDecoration = if (active) TextDecoration.None else TextDecoration.LineThrough
        )
    }
}

@Composable
fun TemperatureChart(
    points: List<TelemetryPoint>,
    periodKey: String = "",
    scrubMode: Boolean = false,
    showTemp: Boolean = true,
    showHeating: Boolean = true,
    showOffline: Boolean = true,
    onLoadRange: (suspend (String, String) -> List<TelemetryPoint>)? = null,
    modifier: Modifier = Modifier
) {
    if (points.size < 2) {
        Box(modifier.height(230.dp), contentAlignment = Alignment.Center) {
            Text("Нет данных за выбранный период", color = Color(0xFF64748B), fontSize = 12.sp)
        }
        return
    }

    val haptic = LocalHapticFeedback.current
    val zone = remember { ZoneId.systemDefault() }
    val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm").withZone(zone) }
    val timeSecFmt = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone) }
    val dateFmt = remember { DateTimeFormatter.ofPattern("dd.MM").withZone(zone) }
    val fullFmt = remember { DateTimeFormatter.ofPattern("dd.MM, HH:mm").withZone(zone) }
    val fullSecFmt = remember { DateTimeFormatter.ofPattern("dd.MM, HH:mm:ss").withZone(zone) }

    val baseStartMs = remember(points) {
        runCatching { Instant.parse(points.first().timestampIso).toEpochMilli() }.getOrDefault(0L)
    }
    val baseEndMs = remember(points) {
        runCatching { Instant.parse(points.last().timestampIso).toEpochMilli() }.getOrDefault(baseStartMs + 1L)
    }
    val totalMs = (baseEndMs - baseStartMs).coerceAtLeast(1L)

    // Window-based zoom & pan: preserves crisp rendering and auto-scales Y axis to visible data
    var viewStart by remember(periodKey) { mutableStateOf(0f) }
    var viewSpan by remember(periodKey) { mutableStateOf(1f) }
    // Track selection by timestamp so live refreshes and HD loads keep the crosshair pinned to the same moment
    var selectedMs by remember(periodKey) { mutableStateOf<Long?>(null) }

    // High-resolution detail points loaded dynamically from server when zoomed in
    var detailPoints by remember(periodKey) { mutableStateOf<List<TelemetryPoint>>(emptyList()) }
    var detailStartMs by remember(periodKey) { mutableStateOf(0L) }
    var detailEndMs by remember(periodKey) { mutableStateOf(0L) }
    var isLoadingDetail by remember(periodKey) { mutableStateOf(false) }

    // Allow zooming down to ~5 minutes (or at least 1/200 of full period)
    val minSpan = remember(totalMs) { (300_000f / totalMs.toFloat()).coerceIn(0.005f, 0.25f) }
    val safeSpan = viewSpan.coerceIn(minSpan, 1f)
    val safeStart = viewStart.coerceIn(0f, (1f - safeSpan).coerceAtLeast(0f))

    val visStartMs = baseStartMs + (safeStart * totalMs).toLong()
    val visEndMs = baseStartMs + ((safeStart + safeSpan) * totalMs).toLong()
    val visSpanMs = (visEndMs - visStartMs).coerceAtLeast(1L)

    // Debounced high-res refetch when zoomed in
    LaunchedEffect(periodKey, safeStart, safeSpan) {
        if (onLoadRange == null || safeSpan >= 0.85f) {
            detailPoints = emptyList()
            isLoadingDetail = false
            return@LaunchedEffect
        }
        val covered = detailPoints.size >= 2 &&
            detailStartMs <= visStartMs &&
            detailEndMs >= visEndMs &&
            (detailEndMs - detailStartMs) <= visSpanMs * 2L
        if (covered) return@LaunchedEffect

        delay(220)
        val reqPad = (visSpanMs * 0.15).toLong()
        val reqStart = (visStartMs - reqPad).coerceAtLeast(baseStartMs)
        val reqEnd = (visEndMs + reqPad).coerceAtMost(baseEndMs)
        isLoadingDetail = true
        runCatching {
            onLoadRange(
                Instant.ofEpochMilli(reqStart).toString(),
                Instant.ofEpochMilli(reqEnd).toString()
            )
        }.onSuccess { fetched ->
            if (fetched.size >= 2) {
                detailPoints = fetched
                detailStartMs = reqStart
                detailEndMs = reqEnd
            }
        }
        isLoadingDetail = false
    }

    val useDetail = detailPoints.size >= 2 && detailStartMs <= visEndMs && detailEndMs >= visStartMs
    val sourcePoints = if (useDetail) detailPoints else points

    val activePointsWithMs = remember(sourcePoints, visStartMs, visEndMs) {
        val mapped = sourcePoints.mapNotNull { p ->
            val ms = runCatching { Instant.parse(p.timestampIso).toEpochMilli() }.getOrNull() ?: return@mapNotNull null
            p to ms
        }
        if (mapped.isEmpty()) emptyList()
        else {
            val firstIdx = mapped.indexOfFirst { it.second >= visStartMs }.let {
                if (it == -1) 0 else (it - 1).coerceAtLeast(0)
            }
            val lastIdx = mapped.indexOfLast { it.second <= visEndMs }.let {
                if (it == -1) mapped.lastIndex else (it + 1).coerceAtMost(mapped.lastIndex)
            }
            if (firstIdx <= lastIdx) mapped.subList(firstIdx, lastIdx + 1) else mapped
        }
    }

    val renderPoints = remember(activePointsWithMs) { activePointsWithMs.map { it.first } }
    val renderMs = remember(activePointsWithMs) { activePointsWithMs.map { it.second } }

    fun findClosestIdx(targetMs: Long, msList: List<Long>): Int {
        if (msList.isEmpty()) return 0
        var lo = 0
        var hi = msList.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (msList[mid] < targetMs) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && abs(msList[lo - 1] - targetMs) < abs(msList[lo] - targetMs)) return lo - 1
        return lo
    }

    val selectedIdx = remember(selectedMs, renderMs) {
        selectedMs?.let { target ->
            if (renderMs.isEmpty()) null else findClosestIdx(target, renderMs)
        }
    }

    val latestRenderCount by rememberUpdatedState(renderPoints.size)
    val latestSpan by rememberUpdatedState(safeSpan)
    val latestStart by rememberUpdatedState(safeStart)
    val latestMinSpan by rememberUpdatedState(minSpan)
    val latestVisStartMs by rememberUpdatedState(visStartMs)
    val latestVisSpanMs by rememberUpdatedState(visSpanMs)
    val latestRenderMs by rememberUpdatedState(renderMs)
    val latestScrubMode by rememberUpdatedState(scrubMode)

    val visibleTemps = remember(activePointsWithMs, visStartMs, visEndMs) {
        activePointsWithMs.filter { it.second in visStartMs..visEndMs }.mapNotNull { it.first.temp }
            .ifEmpty { activePointsWithMs.mapNotNull { it.first.temp } }
    }
    val rawMin = visibleTemps.minOrNull() ?: 0.0
    val rawMax = visibleTemps.maxOrNull() ?: 1.0
    val pad = ((rawMax - rawMin) * 0.18).coerceAtLeast(0.3)
    val minT = rawMin - pad
    val maxT = rawMax + pad

    val visSpanHours = visSpanMs / 3_600_000.0
    val showDate = visSpanHours > 26.0
    val showSeconds = visSpanMs < 30 * 60_000L
    val timeTicks = remember(visStartMs, visEndMs, zone) { computeTimeTicks(visStartMs, visEndMs, zone) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(modifier = Modifier.fillMaxWidth().height(216.dp)) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    // Single tap pins crosshair cleanly anywhere in column; double tap zooms 4x / resets
                    .pointerInput(periodKey) {
                        detectTapGestures(
                            onTap = { offset ->
                                val msList = latestRenderMs
                                if (msList.size < 2) return@detectTapGestures
                                val leftPad = 46.dp.toPx()
                                val rightPad = 10.dp.toPx()
                                val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                                val frac = ((offset.x - leftPad) / chartW).coerceIn(0f, 1f)
                                val targetMs = latestVisStartMs + (frac * latestVisSpanMs).toLong()
                                val idx = findClosestIdx(targetMs, msList)
                                selectedMs = msList[idx]
                            },
                            onDoubleTap = { offset ->
                                val leftPad = 46.dp.toPx()
                                val rightPad = 10.dp.toPx()
                                val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                                val anchor = ((offset.x - leftPad) / chartW).coerceIn(0f, 1f)
                                if (latestSpan < 0.98f) {
                                    viewSpan = 1f
                                    viewStart = 0f
                                    detailPoints = emptyList()
                                } else {
                                    val targetSpan = (1f / 4f).coerceAtLeast(latestMinSpan)
                                    val dataPos = latestStart + anchor * latestSpan
                                    viewSpan = targetSpan
                                    viewStart = (dataPos - anchor * targetSpan).coerceIn(0f, 1f - targetSpan)
                                }
                            }
                        )
                    }
                    // Pinch-to-zoom (2 fingers), long-press precision scrub (sticky!), scrubMode drag, or pan when zoomed
                    .pointerInput(periodKey) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val leftPad = 46.dp.toPx()
                            val rightPad = 10.dp.toPx()
                            val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)

                            fun snapToX(x: Float) {
                                val msList = latestRenderMs
                                if (latestRenderCount >= 2 && msList.isNotEmpty()) {
                                    val frac = ((x - leftPad) / chartW).coerceIn(0f, 1f)
                                    val targetMs = latestVisStartMs + (frac * latestVisSpanMs).toLong()
                                    selectedMs = msList[findClosestIdx(targetMs, msList)]
                                }
                            }

                            var isZooming = false
                            var isScrubbing = false
                            var isPanning = false

                            // Long-press triggers haptic precision scrub mode immediately
                            if (!latestScrubMode) {
                                val holdResult = withTimeoutOrNull(320L) {
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val pressed = ev.changes.filter { it.pressed }
                                        if (pressed.isEmpty()) return@withTimeoutOrNull "up"
                                        if (pressed.size >= 2) return@withTimeoutOrNull "pinch"
                                        val ch = pressed.first()
                                        if ((ch.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                            return@withTimeoutOrNull "move"
                                        }
                                    }
                                }
                                if (holdResult == "up") return@awaitEachGesture
                                if (holdResult == null) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    isScrubbing = true
                                    snapToX(down.position.x)
                                } else if (holdResult == "pinch") {
                                    isZooming = true
                                }
                            }

                            do {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                if (pressed.size >= 2) {
                                    isZooming = true
                                    isScrubbing = false
                                    isPanning = false
                                    val zoomChange = event.calculateZoom()
                                    val panChange = event.calculatePan()
                                    val centroid = event.calculateCentroid(useCurrent = false)
                                    val anchor = ((centroid.x - leftPad) / chartW).coerceIn(0f, 1f)

                                    val curSpan = latestSpan
                                    val curStart = latestStart
                                    val newSpan = (curSpan / zoomChange).coerceIn(latestMinSpan, 1f)
                                    val dataAtAnchor = curStart + anchor * curSpan
                                    val panFrac = panChange.x / chartW
                                    val newStart = (dataAtAnchor - anchor * newSpan - panFrac * newSpan)
                                        .coerceIn(0f, (1f - newSpan).coerceAtLeast(0f))

                                    viewSpan = newSpan
                                    viewStart = newStart
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                } else if (!isZooming) {
                                    val ch = pressed.first()
                                    val dx = ch.position.x - ch.previousPosition.x
                                    val dy = ch.position.y - ch.previousPosition.y
                                    if (!isPanning && !isScrubbing && (abs(dx) > 4f || abs(dy) > 4f)) {
                                        if (abs(dx) > abs(dy) * 1.05f) {
                                            if (latestScrubMode || latestSpan >= 0.995f) {
                                                isScrubbing = true
                                            } else {
                                                isPanning = true
                                            }
                                        }
                                    }
                                    if (isScrubbing) {
                                        snapToX(ch.position.x)
                                        ch.consume()
                                    } else if (isPanning) {
                                        val curSpan = latestSpan
                                        val newStart = (latestStart - (dx / chartW) * curSpan)
                                            .coerceIn(0f, (1f - curSpan).coerceAtLeast(0f))
                                        viewStart = newStart
                                        ch.consume()
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                            // Deliberately keep selectedMs pinned after lifting finger so reading values is effortless!
                        }
                    }
            ) {
                val leftPad = 46.dp.toPx()
                val rightPad = 10.dp.toPx()
                val bottomPad = if (showDate) 34.dp.toPx() else 22.dp.toPx()
                val topPad = 8.dp.toPx()
                val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                val chartH = (size.height - bottomPad - topPad).coerceAtLeast(1f)
                val xOfMs = { ms: Long ->
                    leftPad + ((ms - visStartMs).toFloat() / visSpanMs.toFloat()) * chartW
                }
                val bucketPx = if (renderMs.size >= 2) {
                    val avgStepMs = ((renderMs.last() - renderMs.first()).toFloat() / (renderMs.size - 1)).coerceAtLeast(1f)
                    (avgStepMs / visSpanMs.toFloat()) * chartW
                } else {
                    2f
                }

                val yTextPaint = android.graphics.Paint().apply {
                    color = android.graphics.Color.parseColor("#94A3B8")
                    textSize = 10.sp.toPx()
                    isAntiAlias = true
                    textAlign = android.graphics.Paint.Align.LEFT
                }
                val xTextPaint = android.graphics.Paint().apply {
                    color = android.graphics.Color.parseColor("#94A3B8")
                    textSize = 10.sp.toPx()
                    isAntiAlias = true
                    textAlign = android.graphics.Paint.Align.CENTER
                }

                // Axis hairlines
                drawLine(
                    color = Color.White.copy(alpha = 0.14f),
                    start = Offset(leftPad, topPad),
                    end = Offset(leftPad, topPad + chartH),
                    strokeWidth = 1.dp.toPx()
                )
                drawLine(
                    color = Color.White.copy(alpha = 0.14f),
                    start = Offset(leftPad, topPad + chartH),
                    end = Offset(size.width - rightPad, topPad + chartH),
                    strokeWidth = 1.dp.toPx()
                )

                // Horizontal grid lines + Y-axis major & minor ticks ("чёрточки") + temperature labels
                val ySteps = 4
                for (i in 0..ySteps) {
                    val frac = i / ySteps.toFloat()
                    val y = topPad + chartH * (1f - frac)
                    drawLine(
                        color = Color.White.copy(alpha = 0.06f),
                        start = Offset(leftPad, y),
                        end = Offset(size.width - rightPad, y),
                        strokeWidth = 1.dp.toPx()
                    )
                    if (showTemp && visibleTemps.isNotEmpty()) {
                        // Major tick mark
                        drawLine(
                            color = Color(0xFF94A3B8).copy(alpha = 0.6f),
                            start = Offset(leftPad - 5.dp.toPx(), y),
                            end = Offset(leftPad, y),
                            strokeWidth = 1.dp.toPx()
                        )
                        val tempVal = minT + (maxT - minT) * frac
                        drawContext.canvas.nativeCanvas.drawText(
                            String.format("%.1f°", tempVal),
                            2.dp.toPx(),
                            y + 3.5.dp.toPx(),
                            yTextPaint
                        )
                        // Intermediate minor tick marks between major temperature lines (25%, 50%, 75%)
                        if (i < ySteps) {
                            val nextY = topPad + chartH * (1f - (i + 1) / ySteps.toFloat())
                            for (s in 1..3) {
                                val subY = y + (nextY - y) * s / 4f
                                val tickLen = if (s == 2) 4.dp.toPx() else 2.2.dp.toPx()
                                val tickAlpha = if (s == 2) 0.42f else 0.24f
                                drawLine(
                                    color = Color(0xFF94A3B8).copy(alpha = tickAlpha),
                                    start = Offset(leftPad - tickLen, subY),
                                    end = Offset(leftPad, subY),
                                    strokeWidth = 1.dp.toPx()
                                )
                            }
                        }
                    }
                }

                // Vertical time grid lines + major & halfway minor tick marks + centered labels
                val minLabelGapPx = if (showSeconds) 58.dp.toPx() else 44.dp.toPx()
                var lastDrawnLabelX = Float.NEGATIVE_INFINITY
                var prevTickX: Float? = null
                for (tickMs in timeTicks) {
                    val x = xOfMs(tickMs)
                    if (x < leftPad - 1f || x > size.width - rightPad + 1f) continue
                    drawLine(
                        color = Color.White.copy(alpha = 0.06f),
                        start = Offset(x, topPad),
                        end = Offset(x, topPad + chartH),
                        strokeWidth = 1.dp.toPx()
                    )
                    drawLine(
                        color = Color(0xFF94A3B8).copy(alpha = 0.5f),
                        start = Offset(x, topPad + chartH),
                        end = Offset(x, topPad + chartH + 5.dp.toPx()),
                        strokeWidth = 1.dp.toPx()
                    )
                    prevTickX?.let { px ->
                        val midX = (px + x) / 2f
                        drawLine(
                            color = Color(0xFF94A3B8).copy(alpha = 0.28f),
                            start = Offset(midX, topPad + chartH),
                            end = Offset(midX, topPad + chartH + 3.dp.toPx()),
                            strokeWidth = 1.dp.toPx()
                        )
                    }
                    prevTickX = x
                    if (x - lastDrawnLabelX >= minLabelGapPx) {
                        val halfW = if (showSeconds) 24.dp.toPx() else 18.dp.toPx()
                        val drawX = x.coerceIn(leftPad + halfW * 0.4f, (size.width - rightPad - halfW * 0.4f).coerceAtLeast(leftPad))
                        val inst = Instant.ofEpochMilli(tickMs)
                        if (showDate) {
                            drawContext.canvas.nativeCanvas.drawText(
                                dateFmt.format(inst), drawX, topPad + chartH + 16.dp.toPx(), xTextPaint
                            )
                            drawContext.canvas.nativeCanvas.drawText(
                                timeFmt.format(inst), drawX, topPad + chartH + 29.dp.toPx(), xTextPaint
                            )
                        } else {
                            val fmt = if (showSeconds) timeSecFmt else timeFmt
                            drawContext.canvas.nativeCanvas.drawText(
                                fmt.format(inst), drawX, topPad + chartH + 16.dp.toPx(), xTextPaint
                            )
                        }
                        lastDrawnLabelX = drawX
                    }
                }

                clipRect(left = leftPad, top = topPad, right = size.width - rightPad, bottom = topPad + chartH) {
                    // Red offline background bands (exact real duration)
                    if (showOffline) {
                        var offStart: Int? = null
                        for (idx in renderPoints.indices) {
                            val isOff = renderPoints[idx].offline
                            if (isOff && offStart == null) {
                                offStart = idx
                            } else if (!isOff && offStart != null) {
                                val x0 = xOfMs(renderMs[offStart]) - bucketPx * 0.5f
                                val x1 = xOfMs(renderMs[idx]) - bucketPx * 0.5f
                                drawRect(
                                    color = Rose.copy(alpha = 0.28f),
                                    topLeft = Offset(x0, topPad),
                                    size = Size((x1 - x0).coerceAtLeast(1f), chartH)
                                )
                                offStart = null
                            }
                        }
                        if (offStart != null && renderPoints.isNotEmpty()) {
                            val x0 = xOfMs(renderMs[offStart]) - bucketPx * 0.5f
                            val x1 = xOfMs(renderMs.last()) + bucketPx * 0.5f
                            drawRect(
                                color = Rose.copy(alpha = 0.28f),
                                topLeft = Offset(x0, topPad),
                                size = Size((x1 - x0).coerceAtLeast(1f), chartH)
                            )
                        }
                    }

                    // Green heating background bands
                    if (showHeating) {
                        var runStart: Int? = null
                        for (idx in renderPoints.indices) {
                            val on = !renderPoints[idx].offline && renderPoints[idx].boilerOn
                            if (on && runStart == null) {
                                runStart = idx
                            } else if (!on && runStart != null) {
                                val x0 = xOfMs(renderMs[runStart]) - bucketPx * 0.5f
                                val x1 = xOfMs(renderMs[idx]) - bucketPx * 0.5f
                                drawRect(
                                    color = Emerald.copy(alpha = 0.22f),
                                    topLeft = Offset(x0, topPad),
                                    size = Size((x1 - x0).coerceAtLeast(1f), chartH)
                                )
                                runStart = null
                            }
                        }
                        if (runStart != null && renderPoints.isNotEmpty()) {
                            val x0 = xOfMs(renderMs[runStart]) - bucketPx * 0.5f
                            val x1 = xOfMs(renderMs.last()) + bucketPx * 0.5f
                            drawRect(
                                color = Emerald.copy(alpha = 0.22f),
                                topLeft = Offset(x0, topPad),
                                size = Size((x1 - x0).coerceAtLeast(1f), chartH)
                            )
                        }
                    }

                    // Smooth cubic Bezier path split cleanly across offline gaps
                    if (showTemp) {
                        val segment = mutableListOf<Offset>()
                        fun flushSegment() {
                            if (segment.isEmpty()) return
                            if (segment.size == 1) {
                                drawCircle(color = PrimaryBlue, radius = 2.8.dp.toPx(), center = segment.first())
                            } else {
                                val linePath = Path()
                                val fillPath = Path()
                                segment.forEachIndexed { i, pt ->
                                    if (i == 0) {
                                        linePath.moveTo(pt.x, pt.y)
                                        fillPath.moveTo(pt.x, topPad + chartH)
                                        fillPath.lineTo(pt.x, pt.y)
                                    } else {
                                        val prev = segment[i - 1]
                                        val midX = (prev.x + pt.x) / 2f
                                        linePath.cubicTo(midX, prev.y, midX, pt.y, pt.x, pt.y)
                                        fillPath.cubicTo(midX, prev.y, midX, pt.y, pt.x, pt.y)
                                    }
                                }
                                fillPath.lineTo(segment.last().x, topPad + chartH)
                                fillPath.close()
                                drawPath(
                                    path = fillPath,
                                    brush = Brush.verticalGradient(
                                        listOf(PrimaryBlue.copy(alpha = 0.20f), Color.Transparent),
                                        startY = topPad,
                                        endY = topPad + chartH
                                    )
                                )
                                drawPath(
                                    path = linePath,
                                    color = PrimaryBlue,
                                    style = Stroke(width = 2.3.dp.toPx(), cap = StrokeCap.Round)
                                )
                            }
                            segment.clear()
                        }

                        for (idx in renderPoints.indices) {
                            val p = renderPoints[idx]
                            val t = p.temp
                            if (p.offline || t == null) {
                                flushSegment()
                            } else {
                                val normY = ((t - minT) / (maxT - minT)).toFloat().coerceIn(0f, 1f)
                                val y = topPad + chartH * (1f - normY)
                                segment.add(Offset(xOfMs(renderMs[idx]), y))
                            }
                        }
                        flushSegment()
                    }

                    // Crosshair for selected point (vertical + subtle horizontal line + glowing dot)
                    selectedIdx?.let { idx ->
                        if (idx in renderPoints.indices) {
                            val p = renderPoints[idx]
                            val px = xOfMs(renderMs[idx])
                            val lineCol = if (p.offline) Rose.copy(alpha = 0.7f) else PrimaryBlue.copy(alpha = 0.6f)
                            drawLine(
                                color = lineCol,
                                start = Offset(px, topPad),
                                end = Offset(px, topPad + chartH),
                                strokeWidth = 1.25.dp.toPx()
                            )
                            p.temp?.let { t ->
                                if (showTemp && !p.offline) {
                                    val normY = ((t - minT) / (maxT - minT)).toFloat().coerceIn(0f, 1f)
                                    val py = topPad + chartH * (1f - normY)
                                    drawLine(
                                        color = PrimaryBlue.copy(alpha = 0.22f),
                                        start = Offset(leftPad, py),
                                        end = Offset(size.width - rightPad, py),
                                        strokeWidth = 1.dp.toPx()
                                    )
                                    drawCircle(color = PrimaryBlue.copy(alpha = 0.28f), radius = 9.dp.toPx(), center = Offset(px, py))
                                    drawCircle(color = PrimaryBlue, radius = 5.dp.toPx(), center = Offset(px, py))
                                    drawCircle(color = SurfaceCard, radius = 2.5.dp.toPx(), center = Offset(px, py))
                                }
                            }
                        }
                    }
                }
            }

            // Show compact zoom reset pill inside chart only when readout bar is occupied by selected point
            if (safeSpan < 0.98f && selectedIdx != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 50.dp, top = 4.dp)
                        .clip(CircleShape)
                        .background(SurfaceHigh.copy(alpha = 0.92f))
                        .border(1.dp, OutlineSoft, CircleShape)
                        .clickable {
                            viewSpan = 1f
                            viewStart = 0f
                            detailPoints = emptyList()
                        }
                        .padding(horizontal = 9.dp, vertical = 3.dp)
                ) {
                    val suffix = when {
                        isLoadingDetail -> " …"
                        useDetail -> " HD"
                        else -> ""
                    }
                    Text(
                        String.format("%.1f×%s · Сброс", 1f / safeSpan, suffix),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        color = PrimaryBlue
                    )
                }
            }
        }

        // Fixed readout bar below chart for cleaner top alignment
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceHigh.copy(alpha = if (selectedIdx != null) 0.92f else 0.45f))
                .border(1.dp, if (selectedIdx != null) OutlineSoft else Color.Transparent, RoundedCornerShape(14.dp))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (selectedIdx != null && selectedIdx in renderPoints.indices) {
                val p = renderPoints[selectedIdx]
                val fmt = if (showSeconds) fullSecFmt else fullFmt
                val tStr = runCatching { fmt.format(Instant.ofEpochMilli(renderMs[selectedIdx])) }.getOrDefault("")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(tStr, fontSize = 11.sp, color = Color(0xFF94A3B8))
                    if (p.offline || p.temp == null) {
                        Text("Нет связи", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Rose)
                    } else {
                        Text(
                            String.format("%.1f °C", p.temp),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryBlue
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (p.boilerOn) Emerald.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.08f))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                if (p.boilerOn) "Вкл" else "Выкл",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (p.boilerOn) Emerald else Color(0xFF94A3B8)
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val nextIdx = (selectedIdx - 1).coerceAtLeast(0)
                            selectedMs = renderMs[nextIdx]
                        },
                        enabled = selectedIdx > 0,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronLeft,
                            contentDescription = "Предыдущая точка",
                            tint = if (selectedIdx > 0) Color.White else Color(0xFF475569),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            val nextIdx = (selectedIdx + 1).coerceAtMost(renderMs.lastIndex)
                            selectedMs = renderMs[nextIdx]
                        },
                        enabled = selectedIdx < renderMs.lastIndex,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = "Следующая точка",
                            tint = if (selectedIdx < renderMs.lastIndex) Color.White else Color(0xFF475569),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = { selectedMs = null },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Скрыть замер",
                            tint = Color(0xFF94A3B8),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            } else {
                Text(
                    if (scrubMode) "Проведи пальцем по графику для замера" else "Тап или удержание — точный замер",
                    fontSize = 11.sp,
                    color = if (scrubMode) PrimaryBlue.copy(alpha = 0.9f) else Color(0xFF64748B),
                    modifier = Modifier.weight(1f)
                )
                if (safeSpan < 0.98f) {
                    val suffix = when {
                        isLoadingDetail -> " …"
                        useDetail -> " HD"
                        else -> ""
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(PrimaryBlue.copy(alpha = 0.16f))
                            .clickable {
                                viewSpan = 1f
                                viewStart = 0f
                                detailPoints = emptyList()
                                selectedMs = null
                            }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Text(
                            String.format("%.1f×%s · Сброс", 1f / safeSpan, suffix),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = PrimaryBlue
                        )
                    }
                }
            }
        }
    }
}

private fun formatBurnHours(hours: Double): String {
    val totalMins = (hours * 60.0).roundToInt().coerceAtLeast(0)
    val h = totalMins / 60
    val m = totalMins % 60
    return if (h == 0) "$m мин" else String.format("%d ч %02d м", h, m)
}

@Composable
fun FloatingTabBar(activeTab: Int, onSelect: (Int) -> Unit) {
    val items = listOf(
        Triple(0, "Главная", Icons.Rounded.LocalFireDepartment),
        Triple(1, "График", Icons.Rounded.AreaChart),
        Triple(2, "Сводка", Icons.Rounded.Leaderboard)
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(BgDark.copy(alpha = 0.92f))
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(30.dp))
                .background(SurfaceCard)
                .border(1.dp, OutlineSoft, RoundedCornerShape(30.dp))
                .padding(5.dp)
        ) {
            val tabWidth = maxWidth / items.size
            val offset by animateDpAsState(
                targetValue = tabWidth * activeTab,
                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow),
                label = "tabPillOffset"
            )
            Box(
                modifier = Modifier
                    .offset(x = offset)
                    .width(tabWidth)
                    .height(50.dp)
                    .clip(RoundedCornerShape(25.dp))
                    .background(PrimaryBlue.copy(alpha = 0.18f))
                    .border(1.dp, PrimaryBlue.copy(alpha = 0.34f), RoundedCornerShape(25.dp))
            )
            Row(modifier = Modifier.fillMaxWidth()) {
                items.forEach { (idx, label, icon) ->
                    val selected = idx == activeTab
                    val tint by animateColorAsState(
                        targetValue = if (selected) PrimaryBlue else Color(0xFF94A3B8),
                        animationSpec = tween(180),
                        label = "tabTint"
                    )
                    val iconScale by animateFloatAsState(
                        targetValue = if (selected) 1.09f else 0.95f,
                        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
                        label = "tabIconScale"
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .clip(RoundedCornerShape(25.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { onSelect(idx) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
                    ) {
                        Icon(
                            icon,
                            contentDescription = label,
                            tint = tint,
                            modifier = Modifier
                                .size(21.dp)
                                .graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                }
                        )
                        Text(
                            label,
                            fontSize = 10.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = tint
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RuntimeStatsCard(
    stats: BoilerStats?,
    activePeriod: String,
    isAuth: Boolean,
    onSelectPeriod: (String) -> Unit,
    onShiftMonth: (Int) -> Unit,
    onSelectDay: (String) -> Unit,
    onOpenDayChart: (String) -> Unit = {},
    onUpdateGas: (Double, Double) -> Unit
) {
    var showGasConfig by remember { mutableStateOf(false) }
    var barMetric by remember { mutableStateOf("burn_hours") }
    var rateText by remember(stats?.gasM3PerHour) { mutableStateOf(stats?.gasM3PerHour?.toString() ?: "1.8") }
    var tariffText by remember(stats?.gasTariff) { mutableStateOf(stats?.gasTariff?.toString() ?: "7.5") }

    // Local selection inside the loaded month makes bar scrubbing & arrow stepping instant (zero network calls)
    val daily = stats?.daily.orEmpty()
    var localDayDate by remember(stats?.selectedMonth) { mutableStateOf<String?>(null) }
    LaunchedEffect(stats?.selectedDate, stats?.selectedMonth) {
        val sd = stats?.selectedDate
        if (sd != null && daily.any { it.date == sd }) {
            localDayDate = sd
        } else if (localDayDate == null || daily.none { it.date == localDayDate }) {
            localDayDate = daily.lastOrNull { it.observedHours > 0.0 }?.date ?: daily.lastOrNull()?.date
        }
    }

    val activeBarIdx = daily.indexOfFirst { it.date == localDayDate }.takeIf { it >= 0 }
        ?: daily.indexOfLast { it.observedHours > 0.0 }.takeIf { it >= 0 }
    val activeBarDay = activeBarIdx?.let { daily.getOrNull(it) }

    val period = when (activePeriod) {
        "day" -> activeBarDay ?: stats?.day
        "week" -> stats?.week
        "month" -> stats?.month
        else -> stats?.last24h
    }

    M3Card(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Сводка работы", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(SurfaceHigh)
                    .border(1.dp, OutlineSoft, CircleShape)
                    .clickable { showGasConfig = !showGasConfig }
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                val badge = if (stats != null) "${stats.gasM3PerHour} м³/ч · ${stats.gasTariff} ₽" else "1.8 м³/ч · 7.5 ₽"
                Text(badge, fontSize = 11.sp, color = Color(0xFFCBD5E1))
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(SurfaceHigh)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val dayLabel = (if (activePeriod == "day") activeBarDay?.label else stats?.day?.label) ?: "День"
            val monthLabel = stats?.month?.label ?: "Месяц"
            listOf(
                "last_24h" to "24ч",
                "day" to dayLabel,
                "week" to "7д",
                "month" to monthLabel
            ).forEach { (key, label) ->
                val active = activePeriod == key
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .background(if (active) PrimaryBlue.copy(alpha = 0.2f) else Color.Transparent)
                        .clickable { onSelectPeriod(key) }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        fontSize = 11.sp,
                        maxLines = 1,
                        fontWeight = FontWeight.Medium,
                        color = if (active) PrimaryBlue else Color(0xFFCBD5E1)
                    )
                }
            }
        }

        if (showGasConfig) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(SurfaceHigh.copy(alpha = 0.78f))
                    .border(1.dp, OutlineSoft, RoundedCornerShape(18.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = rateText,
                        onValueChange = { rateText = it },
                        label = { Text("м³/ч", fontSize = 11.sp) },
                        singleLine = true,
                        enabled = isAuth,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = tariffText,
                        onValueChange = { tariffText = it },
                        label = { Text("₽/м³", fontSize = 11.sp) },
                        singleLine = true,
                        enabled = isAuth,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (isAuth) "Сохраняется на сервере" else "Войдите, чтобы изменить",
                        fontSize = 11.sp,
                        color = if (isAuth) Color(0xFF94A3B8) else PrimaryBlue
                    )
                    if (isAuth) {
                        Button(
                            onClick = {
                                val r = rateText.replace(',', '.').toDoubleOrNull()
                                val t = tariffText.replace(',', '.').toDoubleOrNull()
                                if (r != null && r in 0.1..20.0 && t != null && t in 0.0..500.0) {
                                    onUpdateGas(r, t)
                                    showGasConfig = false
                                }
                            },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = OnPrimaryBlue)
                        ) { Text("Применить", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile(
                label = "НАРАБОТКА",
                value = period?.let { formatBurnHours(it.burnHours) } ?: "--",
                sub = period?.let { String.format("%.1f%% времени", it.dutyPct) } ?: "--",
                valueColor = Emerald,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
            StatTile(
                label = "ПУСКИ",
                value = period?.starts?.toString() ?: "--",
                sub = "включений",
                valueColor = PrimaryBlue,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile(
                label = "РАСХОД ГАЗА",
                value = period?.let { String.format("~%.2f м³", it.gasM3) } ?: "--",
                sub = "оценка",
                valueColor = Amber,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
            StatTile(
                label = "СТОИМОСТЬ",
                value = period?.let { "~${it.costRub.roundToInt()} ₽" } ?: "--",
                sub = period?.let { String.format("%.1f ₽ расчёт", it.costRub) } ?: "--",
                valueColor = Color.White,
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }

        Spacer(Modifier.height(10.dp))
        val meta = if (period != null) {
            val tPart = if (period.avgTemp != null) {
                String.format("Средняя %.1f °C (%.1f–%.1f°)", period.avgTemp, period.minTemp ?: 0.0, period.maxTemp ?: 0.0)
            } else "Нет данных"
            val covPart = if (period.observedHours >= 48.0) {
                String.format("%.1f дн.", period.observedHours / 24.0)
            } else {
                String.format("%.1f ч", period.observedHours)
            }
            "${period.label} · $tPart · охват $covPart"
        } else {
            "Загрузка сводки..."
        }
        Text(meta, fontSize = 11.sp, color = Color(0xFF94A3B8))

        if (daily.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = Color.White.copy(alpha = 0.06f))
            Spacer(Modifier.height(10.dp))

            // Month navigation + metric toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(SurfaceHigh)
                        .border(1.dp, OutlineSoft, CircleShape)
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { onShiftMonth(-1) }, modifier = Modifier.size(26.dp)) {
                        Icon(
                            Icons.Rounded.ChevronLeft,
                            contentDescription = "Предыдущий месяц",
                            tint = Color(0xFFCBD5E1),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        stats?.monthLabel ?: "--",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFE2E8F0),
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    val canNext = stats?.canNextMonth == true
                    IconButton(
                        onClick = { onShiftMonth(1) },
                        enabled = canNext,
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = "Следующий месяц",
                            tint = if (canNext) Color(0xFFCBD5E1) else Color(0xFF475569),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(SurfaceHigh)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    listOf("burn_hours" to "Часы", "starts" to "Пуски", "cost_rub" to "₽").forEach { (k, lbl) ->
                        val active = barMetric == k
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) PrimaryBlue.copy(alpha = 0.2f) else Color.Transparent)
                                .clickable { barMetric = k }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                lbl,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (active) PrimaryBlue else Color(0xFF94A3B8)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            val activeBarDate = if (activePeriod == "day") activeBarDay?.date else null

            MonthlyBarChart(
                daily = daily,
                metric = barMetric,
                selectedDate = activeBarDate,
                onSelectDay = { dateStr ->
                    localDayDate = dateStr
                    if (activePeriod != "day") onSelectDay(dateStr)
                },
                modifier = Modifier.fillMaxWidth().height(158.dp)
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceHigh.copy(alpha = 0.78f))
                    .border(1.dp, OutlineSoft, RoundedCornerShape(16.dp))
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    IconButton(
                        onClick = {
                            val idx = ((activeBarIdx ?: 0) - 1).coerceAtLeast(0)
                            daily.getOrNull(idx)?.date?.let { dateStr ->
                                localDayDate = dateStr
                                if (activePeriod != "day") onSelectDay(dateStr)
                            }
                        },
                        enabled = (activeBarIdx ?: 0) > 0,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronLeft,
                            contentDescription = "Предыдущий день",
                            tint = if ((activeBarIdx ?: 0) > 0) Color.White else Color(0xFF475569),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            val cur = activeBarIdx ?: -1
                            val idx = (cur + 1).coerceAtMost(daily.lastIndex)
                            daily.getOrNull(idx)?.date?.let { dateStr ->
                                localDayDate = dateStr
                                if (activePeriod != "day") onSelectDay(dateStr)
                            }
                        },
                        enabled = activeBarIdx != null && activeBarIdx < daily.lastIndex,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = "Следующий день",
                            tint = if (activeBarIdx != null && activeBarIdx < daily.lastIndex) Color.White else Color(0xFF475569),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        if (activeBarDay != null && activeBarDay.observedHours > 0.0) {
                            Text(
                                "${activeBarDay.label} · ${formatBurnHours(activeBarDay.burnHours)}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFE2E8F0),
                                maxLines = 1
                            )
                            Text(
                                "пусков: ${activeBarDay.starts} · ~${activeBarDay.costRub.roundToInt()} ₽",
                                fontSize = 10.sp,
                                color = Color(0xFF94A3B8),
                                maxLines = 1
                            )
                        } else if (activeBarDay != null) {
                            Text(
                                "${activeBarDay.label} · Нет данных",
                                fontSize = 12.sp,
                                color = Color(0xFF94A3B8),
                                maxLines = 1
                            )
                        } else {
                            Text(
                                "Проведите пальцем по полосам",
                                fontSize = 11.sp,
                                color = Color(0xFF64748B),
                                maxLines = 1
                            )
                        }
                    }
                }
                val canOpenChart = activeBarDay != null && activeBarDay.observedHours > 0.0
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (canOpenChart) PrimaryBlue.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.05f))
                        .clickable(enabled = canOpenChart) {
                            activeBarDay?.date?.let(onOpenDayChart)
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "График",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (canOpenChart) PrimaryBlue else Color(0xFF64748B)
                    )
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = "Открыть график дня",
                        tint = if (canOpenChart) PrimaryBlue else Color(0xFF64748B),
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MonthlyBarChart(
    daily: List<PeriodStats>,
    metric: String,
    selectedDate: String?,
    onSelectDay: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    fun valOf(d: PeriodStats): Double = when (metric) {
        "starts" -> d.starts.toDouble()
        "cost_rub" -> d.costRub
        else -> d.burnHours
    }
    fun fmtVal(v: Double): String = when (metric) {
        "starts" -> "${v.roundToInt()}"
        "cost_rub" -> "${v.roundToInt()}₽"
        else -> String.format("%.1fч", v)
    }
    val barColor = when (metric) {
        "starts" -> PrimaryBlue.copy(alpha = 0.80f)
        "cost_rub" -> Amber.copy(alpha = 0.82f)
        else -> Emerald.copy(alpha = 0.80f)
    }
    val rawMax = daily.maxOfOrNull { valOf(it) } ?: 1.0
    val yMax = when (metric) {
        "starts" -> rawMax.coerceAtLeast(2.0) * 1.12
        "cost_rub" -> rawMax.coerceAtLeast(10.0) * 1.12
        else -> rawMax.coerceAtLeast(0.5) * 1.12
    }
    val latestDaily by rememberUpdatedState(daily)
    var lastHapticIdx by remember { mutableStateOf(-1) }

    Canvas(
        modifier = modifier
            .pointerInput(daily.size, metric) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val leftPad = 36.dp.toPx()
                    val rightPad = 4.dp.toPx()
                    val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)

                    fun pickAt(x: Float, allowHaptic: Boolean) {
                        val list = latestDaily
                        if (list.isEmpty()) return
                        val frac = ((x - leftPad) / chartW).coerceIn(0f, 1f)
                        val idx = (frac * list.size).toInt().coerceIn(0, list.lastIndex)
                        if (idx != lastHapticIdx) {
                            lastHapticIdx = idx
                            if (allowHaptic) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            list[idx].date?.let(onSelectDay)
                        }
                    }

                    // Select immediately on press, then scrub smoothly across all days with haptic ticks
                    var isScrubbing = false
                    var moved = false
                    do {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.pressed } ?: break
                        val dx = ch.position.x - down.position.x
                        val dy = ch.position.y - down.position.y
                        if (!isScrubbing && (abs(dx) > 6f || abs(dy) > 6f)) {
                            moved = true
                            if (abs(dx) > abs(dy) * 0.9f) {
                                isScrubbing = true
                            }
                        }
                        if (isScrubbing) {
                            pickAt(ch.position.x, allowHaptic = true)
                            ch.consume()
                        }
                    } while (ev.changes.any { it.pressed })

                    if (!moved) {
                        val list = latestDaily
                        if (list.isNotEmpty()) {
                            val frac = ((down.position.x - leftPad) / chartW).coerceIn(0f, 1f)
                            val idx = (frac * list.size).toInt().coerceIn(0, list.lastIndex)
                            lastHapticIdx = idx
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            list[idx].date?.let(onSelectDay)
                        }
                    }
                }
            }
    ) {
        val leftPad = 36.dp.toPx()
        val rightPad = 4.dp.toPx()
        val topPad = 6.dp.toPx()
        val bottomPad = 18.dp.toPx()
        val chartW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
        val chartH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

        val yPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#94A3B8")
            textSize = 9.sp.toPx()
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.LEFT
        }
        val xPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#94A3B8")
            textSize = 9.sp.toPx()
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }

        // Subtle horizontal guides (0, mid, max)
        for (i in 0..2) {
            val frac = i / 2f
            val y = topPad + chartH * (1f - frac)
            drawLine(
                color = Color.White.copy(alpha = if (i == 0) 0.14f else 0.06f),
                start = Offset(leftPad, y),
                end = Offset(size.width - rightPad, y),
                strokeWidth = 1.dp.toPx()
            )
            if (i > 0) {
                drawContext.canvas.nativeCanvas.drawText(
                    fmtVal(yMax * frac),
                    0f,
                    y + 3.dp.toPx(),
                    yPaint
                )
            }
        }

        val count = daily.size.coerceAtLeast(1)
        val slotW = chartW / count
        val barW = (slotW * 0.68f).coerceAtLeast(2.dp.toPx())
        val corner = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx(), 3.dp.toPx())

        daily.forEachIndexed { idx, d ->
            val v = valOf(d)
            val slotLeft = leftPad + slotW * idx
            val cx = slotLeft + slotW * 0.5f
            val x = cx - barW / 2f
            val isSel = selectedDate != null && d.date == selectedDate
            val hasData = d.observedHours > 0.0

            // Soft full-height selection band makes the active day impossible to miss while scrubbing
            if (isSel) {
                drawRoundRect(
                    color = PrimaryBlue.copy(alpha = 0.14f),
                    topLeft = Offset(slotLeft - 1.dp.toPx(), topPad),
                    size = Size(slotW + 2.dp.toPx(), chartH),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx(), 4.dp.toPx())
                )
            }

            val barH = if (v > 0.0) {
                ((v / yMax).toFloat() * chartH).coerceIn(3.dp.toPx(), chartH)
            } else {
                2.dp.toPx()
            }
            val topY = topPad + chartH - barH

            drawRoundRect(
                color = when {
                    isSel -> PrimaryBlue
                    hasData && v > 0.0 -> barColor
                    hasData -> Color.White.copy(alpha = 0.14f)
                    else -> Color.White.copy(alpha = 0.05f)
                },
                topLeft = Offset(x, topY),
                size = Size(barW, barH),
                cornerRadius = corner
            )

            // Sparse clean day labels: 1, 5, 10, 15, 20, 25, last day (skip 30 when 31 is adjacent)
            val dayNum = if (d.day > 0) d.day else idx + 1
            if (dayNum == 1 || (dayNum % 5 == 0 && idx < daily.lastIndex - 1) || idx == daily.lastIndex) {
                xPaint.color = if (isSel) android.graphics.Color.parseColor("#A8C7FA") else android.graphics.Color.parseColor("#94A3B8")
                drawContext.canvas.nativeCanvas.drawText(
                    dayNum.toString(),
                    cx,
                    topPad + chartH + 13.dp.toPx(),
                    xPaint
                )
            }
        }
    }
}

@Composable
private fun StatTile(
    label: String,
    value: String,
    sub: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(SurfaceHigh.copy(alpha = 0.68f))
            .border(1.dp, Color.White.copy(alpha = 0.05f), RoundedCornerShape(18.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, fontSize = 10.sp, color = Color(0xFF94A3B8), fontWeight = FontWeight.Medium)
        Text(value, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = valueColor)
        Text(sub, fontSize = 11.sp, color = Color(0xFF94A3B8))
    }
}

private fun mapReason(reason: String?): String = when (reason) {
    "hysteresis" -> "Гистерезис"
    "hourly_5m" -> "Почасовой (5 мин)"
    "manual_on" -> "Принудительно ВКЛ"
    "manual_off" -> "Принудительно ВЫКЛ"
    "overheat" -> "Перегрев!"
    else -> "Ожидание"
}
