package com.sleepwake.wear

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AlarmOff
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Picker
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Switch
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import androidx.wear.compose.material.ToggleChipDefaults
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import androidx.wear.compose.material.rememberPickerState
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// Paleta optimizada para pantalla AMOLED del Samsung Galaxy Watch 7 (negro puro #000000)
private val AmoledBlack = Color(0xFF000000)
private val SurfaceCard = Color(0xFF141821)
private val AccentCyan = Color(0xFF22D3EE)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentIndigo = Color(0xFF818CF8)
private val DangerRose = Color(0xFFF43F5E)
private val MutedText = Color(0xFF94A3B8)

private val DormiWatchColors = Colors(
    primary = AccentCyan,
    primaryVariant = Color(0xFF0891B2),
    secondary = AccentAmber,
    secondaryVariant = Color(0xFFD97706),
    background = AmoledBlack,
    surface = SurfaceCard,
    error = DangerRose,
    onPrimary = AmoledBlack,
    onSecondary = AmoledBlack,
    onBackground = Color.White,
    onSurface = Color.White,
    onSurfaceVariant = MutedText,
    onError = Color.White
)

private val DAY_LABELS = listOf(
    1 to "L",
    2 to "M",
    3 to "X",
    4 to "J",
    5 to "V",
    6 to "S",
    7 to "D"
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlarmPreferences.load(this)

        setContent {
            MaterialTheme(colors = DormiWatchColors) {
                DormiWatchApp()
            }
        }
    }
}

@Composable
private fun DormiWatchApp() {
    val context = LocalContext.current
    val navController = rememberSwipeDismissableNavController()
    val alarmConfig by AlarmPreferences.configFlow.collectAsState()
    val monitoringState by SmartAlarmService.uiState.collectAsState()

    // Wear OS 6 / Android 16 (API 36+) sustituye BODY_SENSORS por permisos granulares de salud
    val heartRatePermission = remember {
        if (Build.VERSION.SDK_INT >= 36) {
            "android.permission.health.READ_HEART_RATE"
        } else {
            Manifest.permission.BODY_SENSORS
        }
    }
    val backgroundHealthPermission = remember {
        if (Build.VERSION.SDK_INT >= 36) {
            "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        } else {
            Manifest.permission.BODY_SENSORS_BACKGROUND
        }
    }

    val requiredPermissions = remember {
        buildList {
            add(heartRatePermission)
            add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    var hasRuntimePermissions by remember {
        mutableStateOf(checkPermissionsGranted(context, requiredPermissions))
    }
    var hasExactAlarmPermission by remember {
        mutableStateOf(AlarmScheduler.canScheduleExactAlarms(context))
    }

    val backgroundSensorLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permiso de lectura en segundo plano procesado */ }

    val permissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasRuntimePermissions = results.values.all { it }
        if (hasRuntimePermissions && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val bgGranted = ContextCompat.checkSelfPermission(
                context,
                backgroundHealthPermission
            ) == PackageManager.PERMISSION_GRANTED
            if (!bgGranted) {
                backgroundSensorLauncher.launch(backgroundHealthPermission)
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasRuntimePermissions) {
            permissionsLauncher.launch(requiredPermissions)
        }
    }

    SwipeDismissableNavHost(
        navController = navController,
        startDestination = "home",
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
    ) {
        composable("home") {
            HomeScreen(
                config = alarmConfig,
                monitoringState = monitoringState,
                hasRuntimePermissions = hasRuntimePermissions,
                hasExactAlarmPermission = hasExactAlarmPermission,
                onRequestPermissions = { permissionsLauncher.launch(requiredPermissions) },
                onRequestExactAlarm = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    }
                    hasExactAlarmPermission = AlarmScheduler.canScheduleExactAlarms(context)
                },
                onToggleAlarm = { enabled ->
                    val updated = alarmConfig.copy(enabled = enabled)
                    AlarmPreferences.save(context, updated)
                    if (enabled) {
                        AlarmScheduler.scheduleSmartAlarm(context, updated)
                    } else {
                        AlarmScheduler.cancelAllAlarms(context)
                        SmartAlarmService.stopMonitoring(context)
                    }
                },
                onOpenConfig = { navController.navigate("config") },
                onToggleMonitoringNow = {
                    if (monitoringState.isMonitoring) {
                        SmartAlarmService.stopMonitoring(context)
                    } else {
                        if (!alarmConfig.enabled) {
                            val enabledCfg = alarmConfig.copy(enabled = true)
                            AlarmPreferences.save(context, enabledCfg)
                            AlarmScheduler.scheduleSmartAlarm(context, enabledCfg)
                        }
                        SmartAlarmService.startManualMonitoring(context)
                    }
                }
            )
        }

        composable("config") {
            AlarmConfigScreen(
                initialConfig = alarmConfig,
                onSave = { updated ->
                    val enabledConfig = updated.copy(enabled = true)
                    AlarmPreferences.save(context, enabledConfig)
                    AlarmScheduler.scheduleSmartAlarm(context, enabledConfig)
                    navController.popBackStack()
                }
            )
        }
    }
}

@Composable
private fun HomeScreen(
    config: SmartAlarmConfig,
    monitoringState: MonitoringUiState,
    hasRuntimePermissions: Boolean,
    hasExactAlarmPermission: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestExactAlarm: () -> Unit,
    onToggleAlarm: (Boolean) -> Unit,
    onOpenConfig: () -> Unit,
    onToggleMonitoringNow: () -> Unit
) {
    val listState = rememberScalingLazyListState()

    Scaffold(
        modifier = Modifier.background(AmoledBlack),
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .background(AmoledBlack)
        ) {
            // 1. Indicador visual de estado de monitoreo
            item {
                val statusLabel = when {
                    monitoringState.isMonitoring && monitoringState.isInSmartWindow ->
                        "Ventana activa · ${monitoringState.currentPhase.displayName}"
                    monitoringState.isMonitoring ->
                        "Monitoreando sueño"
                    else ->
                        "Monitoreo inactivo"
                }
                val statusColor = when {
                    monitoringState.isMonitoring && monitoringState.isInSmartWindow -> AccentAmber
                    monitoringState.isMonitoring -> AccentCyan
                    else -> MutedText
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = statusLabel,
                        color = statusColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (monitoringState.isMonitoring && monitoringState.currentHrBpm > 0f) {
                        Text(
                            text = "${monitoringState.currentHrBpm.roundToInt()} bpm · SD ${
                                String.format("%.1f", monitoringState.hrStdDev60s)
                            }",
                            color = MutedText,
                            fontSize = 10.sp
                        )
                    }
                }
            }

            // 2. Tarjeta principal con hora límite y ventana inteligente
            item {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                ) {
                    Text(
                        text = config.formattedDeadline(),
                        color = if (config.enabled) Color.White else MutedText,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Ventana ${config.formattedSmartWindow()}",
                        color = if (config.enabled) AccentCyan else MutedText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = formatRepeatDaysSummary(config.repeatDays),
                        color = MutedText,
                        fontSize = 11.sp
                    )
                }
            }

            // 3. Interruptor rápido ON/OFF
            item {
                ToggleChip(
                    checked = config.enabled,
                    onCheckedChange = onToggleAlarm,
                    label = {
                        Text(
                            text = if (config.enabled) "Alarma activa" else "Alarma apagada",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    toggleControl = {
                        Switch(checked = config.enabled)
                    },
                    colors = ToggleChipDefaults.toggleChipColors(
                        checkedStartBackgroundColor = SurfaceCard,
                        checkedEndBackgroundColor = Color(0xFF0E2936),
                        uncheckedStartBackgroundColor = SurfaceCard,
                        uncheckedEndBackgroundColor = SurfaceCard
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 4. Botón para configurar o editar alarma
            item {
                Chip(
                    onClick = onOpenConfig,
                    label = { Text("Configurar alarma") },
                    secondaryLabel = { Text("Hora, ventana ${config.windowMinutes}m y días") },
                    icon = {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "Configurar",
                            tint = AccentCyan
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(backgroundColor = SurfaceCard),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 5. Botón manual de inicio / parada de monitoreo nocturno
            item {
                Chip(
                    onClick = onToggleMonitoringNow,
                    label = {
                        Text(
                            if (monitoringState.isMonitoring) "Detener monitoreo" else "Dormir ahora"
                        )
                    },
                    secondaryLabel = {
                        Text(
                            if (monitoringState.isMonitoring) {
                                "Sensores PPG + acelerómetro activos"
                            } else {
                                "Iniciar lectura basal nocturna"
                            }
                        )
                    },
                    icon = {
                        Icon(
                            imageVector = Icons.Rounded.Bedtime,
                            contentDescription = "Monitoreo",
                            tint = if (monitoringState.isMonitoring) AccentAmber else AccentIndigo
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(backgroundColor = SurfaceCard),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 6. Avisos de permisos faltantes si aplica
            if (!hasRuntimePermissions) {
                item {
                    CompactChip(
                        onClick = onRequestPermissions,
                        label = { Text("Conceder sensores") },
                        colors = ChipDefaults.primaryChipColors(backgroundColor = AccentAmber)
                    )
                }
            }

            if (!hasExactAlarmPermission) {
                item {
                    CompactChip(
                        onClick = onRequestExactAlarm,
                        label = { Text("Permitir alarma exacta") },
                        colors = ChipDefaults.primaryChipColors(backgroundColor = DangerRose)
                    )
                }
            }
        }
    }
}

@Composable
private fun AlarmConfigScreen(
    initialConfig: SmartAlarmConfig,
    onSave: (SmartAlarmConfig) -> Unit
) {
    val listState = rememberScalingLazyListState()
    val hourPickerState = rememberPickerState(
        initialNumberOfOptions = 24,
        initiallySelectedOption = initialConfig.hour
    )
    val minutePickerState = rememberPickerState(
        initialNumberOfOptions = 60,
        initiallySelectedOption = initialConfig.minute
    )

    var selectedWindow by remember { mutableIntStateOf(initialConfig.windowMinutes) }
    var selectedDays by remember { mutableStateOf(initialConfig.repeatDays) }
    var soundEnabled by remember { mutableStateOf(initialConfig.soundEnabled) }

    val windowOptions = listOf(10, 15, 20, 30)

    Scaffold(
        modifier = Modifier.background(AmoledBlack),
        timeText = { TimeText() },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 42.dp, start = 10.dp, end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .background(AmoledBlack)
        ) {
            // 1. Selector de hora límite con Picker nativo de Wear OS
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "Hora límite máxima",
                        color = MutedText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.height(92.dp)
                    ) {
                        Picker(
                            state = hourPickerState,
                            contentDescription = "Hora límite",
                            modifier = Modifier
                                .width(56.dp)
                                .height(88.dp)
                        ) { hour ->
                            Text(
                                text = String.format("%02d", hour),
                                fontSize = 26.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (hour == hourPickerState.selectedOption) AccentCyan else MutedText
                            )
                        }
                        Text(
                            text = ":",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                        Picker(
                            state = minutePickerState,
                            contentDescription = "Minutos límite",
                            modifier = Modifier
                                .width(56.dp)
                                .height(88.dp)
                        ) { minute ->
                            Text(
                                text = String.format("%02d", minute),
                                fontSize = 26.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (minute == minutePickerState.selectedOption) AccentCyan else MutedText
                            )
                        }
                    }
                }
            }

            // 2. Selector de ventana inteligente previa (10, 15, 20, 30 min)
            item {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Ventana inteligente previa",
                        color = MutedText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        windowOptions.forEach { minutes ->
                            val isSelected = selectedWindow == minutes
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(if (isSelected) AccentCyan else SurfaceCard)
                                    .clickable { selectedWindow = minutes }
                            ) {
                                Text(
                                    text = "${minutes}m",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) AmoledBlack else Color.White
                                )
                            }
                        }
                    }
                }
            }

            // 3. Selector circular de días de la semana (L M X J V S D)
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "Días de repetición",
                        color = MutedText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    CircularWeekDaySelector(
                        selectedDays = selectedDays,
                        onToggleDay = { dayIso ->
                            selectedDays = if (dayIso in selectedDays) {
                                selectedDays - dayIso
                            } else {
                                selectedDays + dayIso
                            }
                        }
                    )
                }
            }

            // 4. Opción de sonido suave progresivo
            item {
                ToggleChip(
                    checked = soundEnabled,
                    onCheckedChange = { soundEnabled = it },
                    label = { Text("Sonido suave") },
                    appIcon = {
                        Icon(
                            imageVector = Icons.Rounded.VolumeUp,
                            contentDescription = "Sonido",
                            tint = AccentCyan
                        )
                    },
                    toggleControl = { Switch(checked = soundEnabled) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 5. Botón Guardar configuración
            item {
                Button(
                    onClick = {
                        onSave(
                            initialConfig.copy(
                                hour = hourPickerState.selectedOption,
                                minute = minutePickerState.selectedOption,
                                windowMinutes = selectedWindow,
                                repeatDays = selectedDays,
                                soundEnabled = soundEnabled
                            )
                        )
                    },
                    colors = ButtonDefaults.primaryButtonColors(backgroundColor = AccentCyan),
                    modifier = Modifier.size(56.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Guardar alarma",
                        tint = AmoledBlack
                    )
                }
            }
        }
    }
}

/**
 * Selector circular de los 7 días de la semana diseñado específicamente
 * para la ergonomía de la esfera redonda del Samsung Galaxy Watch 7.
 */
@Composable
private fun CircularWeekDaySelector(
    selectedDays: Set<Int>,
    onToggleDay: (Int) -> Unit
) {
    val radiusDp = 48.dp
    val boxSizeDp = 136.dp

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(boxSizeDp)
    ) {
        Text(
            text = "${selectedDays.size}/7",
            color = MutedText,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )

        DAY_LABELS.forEachIndexed { index, (isoDay, label) ->
            val angleRad = (-90.0 + index * (360.0 / 7.0)) * (PI / 180.0)
            val isSelected = isoDay in selectedDays

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .offset {
                        val rPx = radiusDp.toPx()
                        IntOffset(
                            x = (rPx * cos(angleRad)).roundToInt(),
                            y = (rPx * sin(angleRad)).roundToInt()
                        )
                    }
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) AccentCyan else SurfaceCard)
                    .border(
                        width = 1.dp,
                        color = if (isSelected) AccentCyan else Color(0xFF283244),
                        shape = CircleShape
                    )
                    .clickable { onToggleDay(isoDay) }
            ) {
                Text(
                    text = label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isSelected) AmoledBlack else Color.White
                )
            }
        }
    }
}

/**
 * Pantalla de Alarma Sonando (Wake-up Screen) con:
 * - Encendido y visualización sobre la pantalla de bloqueo.
 * - Vibración progresiva suave con VibrationEffect.createWaveform que aumenta
 *   de intensidad cada 5 segundos.
 * - Audio opcional con rampa gradual de volumen.
 * - Botones grandes de Detener y Posponer (5 min).
 */
class AlarmWakeUpActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_PHASE_NAME = "extra_phase_name"
        private const val EXTRA_IS_FALLBACK = "extra_is_fallback"
        private const val EXTRA_IS_SNOOZE = "extra_is_snooze"
        private const val EXTRA_SOUND_ENABLED = "extra_sound_enabled"
        private const val EXTRA_WAKE_TIME = "extra_wake_time"

        fun createIntent(
            context: Context,
            phase: SleepPhase,
            isFallback: Boolean,
            isSnooze: Boolean = false,
            soundEnabled: Boolean = true
        ): Intent {
            val formattedNow = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
            return Intent(context, AlarmWakeUpActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(EXTRA_PHASE_NAME, phase.displayName)
                putExtra(EXTRA_IS_FALLBACK, isFallback)
                putExtra(EXTRA_IS_SNOOZE, isSnooze)
                putExtra(EXTRA_SOUND_ENABLED, soundEnabled)
                putExtra(EXTRA_WAKE_TIME, formattedNow)
            }
        }
    }

    private var vibrator: Vibrator? = null
    private var mediaPlayer: MediaPlayer? = null
    private var vibrationJob: Job? = null
    private var soundRampJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Activar pantalla sobre bloqueo en Wear OS 5 / Android 14+
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        keyguardManager.requestDismissKeyguard(this, null)

        val phaseName = intent.getStringExtra(EXTRA_PHASE_NAME) ?: SleepPhase.LIGHT_OR_REM.displayName
        val isFallback = intent.getBooleanExtra(EXTRA_IS_FALLBACK, false)
        val isSnooze = intent.getBooleanExtra(EXTRA_IS_SNOOZE, false)
        val soundEnabled = intent.getBooleanExtra(EXTRA_SOUND_ENABLED, true)
        val wakeTime = intent.getStringExtra(EXTRA_WAKE_TIME)
            ?: LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))

        startProgressiveVibration()
        if (soundEnabled) {
            startGentleAscendingSound()
        }

        val wakeMessage = when {
            isSnooze -> "Posponer finalizado a las $wakeTime"
            isFallback -> "Hora límite alcanzada ($phaseName) a las $wakeTime"
            else -> "Despertado en $phaseName a las $wakeTime"
        }

        setContent {
            MaterialTheme(colors = DormiWatchColors) {
                WakeUpScreenContent(
                    wakeTime = wakeTime,
                    wakeMessage = wakeMessage,
                    isFallback = isFallback,
                    onStop = {
                        stopAlerts()
                        finish()
                    },
                    onSnooze = {
                        stopAlerts()
                        AlarmScheduler.scheduleSnooze(this, snoozeMinutes = 5)
                        finish()
                    }
                )
            }
        }
    }

    /**
     * Vibración progresiva con VibrationEffect.createWaveform:
     * Inicia muy suave (amplitud 40) y sube de intensidad cada 5 segundos hasta 255.
     */
    private fun startProgressiveVibration() {
        val vibratorManager = getSystemService(VibratorManager::class.java)
        vibrator = vibratorManager.defaultVibrator

        val amplitudeLevels = intArrayOf(40, 80, 130, 185, 230, 255)

        vibrationJob = lifecycleScope.launch {
            var step = 0
            while (isActive) {
                val amp = amplitudeLevels[step.coerceAtMost(amplitudeLevels.lastIndex)]
                // Ciclo de 5 segundos por escalón de intensidad
                val timings = longArrayOf(0, 280, 720, 320, 680, 360, 640, 400, 600, 420, 580)
                val amplitudes = intArrayOf(0, amp, 0, amp, 0, amp, 0, amp, 0, amp, 0)

                val effect = if (vibrator?.hasAmplitudeControl() == true) {
                    VibrationEffect.createWaveform(timings, amplitudes, -1)
                } else {
                    VibrationEffect.createWaveform(timings, -1)
                }
                vibrator?.vibrate(effect)
                delay(5_000L)
                step++
            }
        }
    }

    /**
     * Reproduce el tono de alarma del sistema comenzando en volumen muy bajo
     * y ascendiendo suavemente durante 25 segundos.
     */
    private fun startGentleAscendingSound() {
        runCatching {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: return

            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@AlarmWakeUpActivity, alarmUri)
                isLooping = true
                setVolume(0.08f, 0.08f)
                prepare()
                start()
            }

            soundRampJob = lifecycleScope.launch {
                val steps = 10
                for (i in 1..steps) {
                    delay(2_500L)
                    val vol = (0.08f + (i.toFloat() / steps) * 0.77f).coerceAtMost(0.85f)
                    mediaPlayer?.setVolume(vol, vol)
                }
            }
        }
    }

    private fun stopAlerts() {
        vibrationJob?.cancel()
        soundRampJob?.cancel()
        vibrator?.cancel()
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    override fun onDestroy() {
        stopAlerts()
        super.onDestroy()
    }
}

@Composable
private fun WakeUpScreenContent(
    wakeTime: String,
    wakeMessage: String,
    isFallback: Boolean,
    onStop: () -> Unit,
    onSnooze: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Alarm,
            contentDescription = "Alarma sonando",
            tint = if (isFallback) AccentAmber else AccentCyan,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = wakeTime,
            color = Color.White,
            fontSize = 34.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = wakeMessage,
            color = if (isFallback) AccentAmber else AccentCyan,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 2
        )
        Spacer(modifier = Modifier.height(14.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Botón Posponer (5 min)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = onSnooze,
                    colors = ButtonDefaults.secondaryButtonColors(backgroundColor = SurfaceCard),
                    modifier = Modifier.size(54.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Snooze,
                        contentDescription = "Posponer 5 minutos",
                        tint = AccentAmber
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = "5 min", fontSize = 11.sp, color = MutedText)
            }

            // Botón grande de Detener
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.primaryButtonColors(backgroundColor = DangerRose),
                    modifier = Modifier.size(62.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AlarmOff,
                        contentDescription = "Detener alarma",
                        tint = Color.White
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = "Detener", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun checkPermissionsGranted(context: Context, permissions: Array<String>): Boolean =
    permissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

private fun formatRepeatDaysSummary(days: Set<Int>): String {
    if (days.isEmpty()) return "Una sola vez"
    if (days.size == 7) return "Todos los días"
    if (days == setOf(1, 2, 3, 4, 5)) return "Lunes a Viernes"
    if (days == setOf(6, 7)) return "Fin de semana"
    return DAY_LABELS.filter { it.first in days }.joinToString(" · ") { it.second }
}
