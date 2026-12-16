package com.sleepwake.wear

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Estado observable en tiempo real del monitoreo nocturno para la UI de Wear OS.
 */
data class MonitoringUiState(
    val isMonitoring: Boolean = false,
    val isInSmartWindow: Boolean = false,
    val currentPhase: SleepPhase = SleepPhase.CALIBRATING,
    val currentHrBpm: Float = 0f,
    val hrStdDev60s: Float = 0f,
    val rmssdMs: Float? = null,
    val lastEvaluationSummary: String = "Inactivo",
    val epochCount: Int = 0
)

/**
 * Foreground Service de tipo HEALTH para One UI 8.0 Watch / Wear OS 6 (Android 16 / API 36).
 *
 * - Verifica android.permission.health.READ_HEART_RATE en API 36+ (o BODY_SENSORS en API <= 35)
 *   antes de promoverse a FOREGROUND_SERVICE_TYPE_HEALTH.
 * - Mantiene un WakeLock parcial para garantizar la evaluación cada 30 segundos en reposo.
 * - Combina SensorManager (acelerómetro con batching FIFO, pulso PPG y sensor de latido IBI)
 *   con HealthServicesClient (PassiveMonitoringClient) para máxima eficiencia energética.
 * - Antes de la ventana inteligente: solo registra datos basales sin disparar alarma.
 * - Dentro de la ventana inteligente: si detecta Sueño Ligero / REM o Despierto, lanza
 *   AlarmWakeUpActivity inmediatamente; si detecta Sueño Profundo, espera otros 30s.
 */
class SmartAlarmService : Service(), SensorEventListener {

    companion object {
        private const val TAG = "SmartAlarmService"
        private const val CHANNEL_ID = "dormiwatch_sleep_monitor"
        private const val NOTIFICATION_ID = 4041
        private const val WAKELOCK_TAG = "DormiWatch::SleepMonitorWakeLock"
        private const val MAX_WAKELOCK_MS = 12 * 60 * 60 * 1000L
        private const val PERM_READ_HEART_RATE = "android.permission.health.READ_HEART_RATE"

        const val ACTION_START_SLEEP_MONITORING = "com.sleepwake.wear.SERVICE_START_MONITORING"
        const val ACTION_ACTIVATE_SMART_WINDOW = "com.sleepwake.wear.SERVICE_ACTIVATE_WINDOW"
        const val ACTION_STOP_MONITORING = "com.sleepwake.wear.SERVICE_STOP_MONITORING"

        private val _uiState = MutableStateFlow(MonitoringUiState())
        val uiState: StateFlow<MonitoringUiState> = _uiState.asStateFlow()

        fun startManualMonitoring(context: Context) {
            val config = AlarmPreferences.load(context)
            val windowStart = AlarmPreferences.getScheduledWindowStartMs(context)
            val deadline = AlarmPreferences.getScheduledDeadlineMs(context)
            val intent = Intent(context, SmartAlarmService::class.java).apply {
                action = ACTION_START_SLEEP_MONITORING
                putExtra(AlarmScheduler.EXTRA_WINDOW_START_MS, windowStart)
                putExtra(AlarmScheduler.EXTRA_DEADLINE_MS, deadline)
                putExtra(AlarmScheduler.EXTRA_SOUND_ENABLED, config.soundEnabled)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopMonitoring(context: Context) {
            val intent = Intent(context, SmartAlarmService::class.java).apply {
                action = ACTION_STOP_MONITORING
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val analyzer = SleepPhaseAnalyzer()

    private lateinit var sensorManager: SensorManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var evaluationJob: Job? = null

    private var windowStartMs: Long = 0L
    private var deadlineMs: Long = 0L
    private var soundEnabled: Boolean = true
    private var inSmartWindow: Boolean = false
    private var alarmTriggeredForSession: Boolean = false
    private var sensorsRegistered: Boolean = false
    private var passiveHealthRegistered: Boolean = false

    private val passiveCallback = object : PassiveListenerCallback {
        override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
            val hrPoints = dataPoints.getData(DataType.HEART_RATE_BPM)
            val nowMs = System.currentTimeMillis()
            for (point in hrPoints) {
                analyzer.onHeartRateSample(point.value.toFloat(), nowMs)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SensorManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_MONITORING -> {
                shutdownService()
                return START_NOT_STICKY
            }

            ACTION_ACTIVATE_SMART_WINDOW -> {
                if (!hasRequiredHealthPermission()) {
                    handleMissingHealthPermission()
                    return START_NOT_STICKY
                }
                readScheduleExtras(intent)
                inSmartWindow = true
                ensureForegroundRunning("Ventana inteligente activa · Buscando sueño ligero")
                // Aumentar frecuencia de muestreo al entrar a la ventana inteligente
                reregisterSensors(highPrecision = true)
                ensureEvaluationLoop()
            }

            ACTION_START_SLEEP_MONITORING, null -> {
                if (!hasRequiredHealthPermission()) {
                    handleMissingHealthPermission()
                    return START_NOT_STICKY
                }
                readScheduleExtras(intent)
                alarmTriggeredForSession = false
                val now = System.currentTimeMillis()
                inSmartWindow = windowStartMs > 0L && now >= windowStartMs

                if (!sensorsRegistered) {
                    analyzer.resetSession()
                }

                ensureForegroundRunning(
                    if (inSmartWindow) "Ventana inteligente activa" else "Monitoreando sueño en bajo consumo"
                )
                acquirePartialWakeLock()
                reregisterSensors(highPrecision = inSmartWindow)
                registerHealthServicesPassive()
                ensureEvaluationLoop()
            }
        }
        return START_STICKY
    }

    private fun hasRequiredHealthPermission(): Boolean {
        val heartPerm = if (Build.VERSION.SDK_INT >= 36) {
            PERM_READ_HEART_RATE
        } else {
            Manifest.permission.BODY_SENSORS
        }
        val hrGranted = ContextCompat.checkSelfPermission(this, heartPerm) == PackageManager.PERMISSION_GRANTED
        val actGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACTIVITY_RECOGNITION
        ) == PackageManager.PERMISSION_GRANTED
        return hrGranted && actGranted
    }

    private fun handleMissingHealthPermission() {
        Log.e(TAG, "Permiso READ_HEART_RATE / ACTIVITY_RECOGNITION faltante para FOREGROUND_SERVICE_HEALTH en API 36")
        _uiState.value = MonitoringUiState(
            isMonitoring = false,
            isInSmartWindow = false,
            lastEvaluationSummary = "Falta permiso de frecuencia cardíaca (Wear OS 6)"
        )
        stopSelf()
    }

    private fun readScheduleExtras(intent: Intent?) {
        val extraWindow = intent?.getLongExtra(AlarmScheduler.EXTRA_WINDOW_START_MS, 0L) ?: 0L
        val extraDeadline = intent?.getLongExtra(AlarmScheduler.EXTRA_DEADLINE_MS, 0L) ?: 0L
        if (extraWindow > 0L) windowStartMs = extraWindow
        if (extraDeadline > 0L) deadlineMs = extraDeadline
        soundEnabled = intent?.getBooleanExtra(AlarmScheduler.EXTRA_SOUND_ENABLED, soundEnabled) ?: soundEnabled
    }

    private fun ensureForegroundRunning(statusText: String) {
        val notification = buildNotification(statusText)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
        )
    }

    private fun acquirePartialWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(MAX_WAKELOCK_MS)
        }
    }

    private fun reregisterSensors(highPrecision: Boolean) {
        if (sensorsRegistered) {
            sensorManager.unregisterListener(this)
        }

        // 1. Acelerómetro 3 ejes con batching hardware FIFO para bajo consumo
        val accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accelSensor != null) {
            val periodUs = if (highPrecision) 100_000 else 200_000 // 10 Hz vs 5 Hz
            val maxLatencyUs = if (highPrecision) 1_000_000 else 5_000_000
            sensorManager.registerListener(this, accelSensor, periodUs, maxLatencyUs)
        }

        // 2. Frecuencia cardíaca directa (sensor óptico PPG de Galaxy Watch 7)
        val hrSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        if (hrSensor != null) {
            val periodUs = if (highPrecision) SensorManager.SENSOR_DELAY_NORMAL else 1_000_000
            val maxLatencyUs = if (highPrecision) 2_000_000 else 10_000_000
            sensorManager.registerListener(this, hrSensor, periodUs, maxLatencyUs)
        }

        // 3. Sensor de latidos individuales (IBI / R-R) o PPG extendido de Samsung si está expuesto
        val heartBeatSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_BEAT)
            ?: sensorManager.getSensorList(Sensor.TYPE_ALL).firstOrNull { sensor ->
                val typeName = sensor.stringType.orEmpty().lowercase()
                typeName.contains("ibi") || typeName.contains("heart_beat")
            }
        if (heartBeatSensor != null) {
            sensorManager.registerListener(
                this,
                heartBeatSensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                2_000_000
            )
        }

        sensorsRegistered = true
    }

    /**
     * Registra PassiveMonitoringClient de Wear OS Health Services para asegurar
     * continuidad de lecturas de frecuencia cardíaca en modo de ultra bajo consumo.
     */
    private fun registerHealthServicesPassive() {
        if (passiveHealthRegistered) return
        serviceScope.launch {
            runCatching {
                val passiveClient = HealthServices.getClient(this@SmartAlarmService)
                    .passiveMonitoringClient
                val capabilities = passiveClient.getCapabilitiesAsync().await()
                if (DataType.HEART_RATE_BPM in capabilities.supportedDataTypesPassiveMonitoring) {
                    val passiveConfig = PassiveListenerConfig.builder()
                        .setDataTypes(setOf(DataType.HEART_RATE_BPM))
                        .build()
                    passiveClient.setPassiveListenerCallback(passiveConfig, passiveCallback)
                    passiveHealthRegistered = true
                }
            }.onFailure { err ->
                Log.w(TAG, "Health Services PassiveMonitoring no disponible; usando SensorManager directo", err)
            }
        }
    }

    private fun ensureEvaluationLoop() {
        if (evaluationJob?.isActive == true) return
        _uiState.value = _uiState.value.copy(
            isMonitoring = true,
            isInSmartWindow = inSmartWindow,
            lastEvaluationSummary = "Sensores activos · Evaluando cada 30s"
        )

        evaluationJob = serviceScope.launch {
            while (isActive && !alarmTriggeredForSession) {
                delay(SleepPhaseAnalyzer.EPOCH_DURATION_MS)
                val nowMs = System.currentTimeMillis()

                // Comprobar si hemos entrado a la ventana inteligente por reloj local
                if (!inSmartWindow && windowStartMs > 0L && nowMs >= windowStartMs) {
                    inSmartWindow = true
                    reregisterSensors(highPrecision = true)
                }

                val epochResult = analyzer.evaluateEpoch(nowMs)
                _uiState.value = MonitoringUiState(
                    isMonitoring = true,
                    isInSmartWindow = inSmartWindow,
                    currentPhase = epochResult.phase,
                    currentHrBpm = epochResult.avgHrBpm,
                    hrStdDev60s = epochResult.hrStdDev60s,
                    rmssdMs = epochResult.rmssdMs,
                    lastEvaluationSummary = epochResult.reason,
                    epochCount = _uiState.value.epochCount + 1
                )

                val notifText = if (inSmartWindow) {
                    "Ventana activa · ${epochResult.phase.displayName} (${epochResult.avgHrBpm.toInt()} bpm)"
                } else {
                    "Monitoreando sueño · ${epochResult.phase.displayName}"
                }
                updateNotification(notifText)

                // Lógica de disparo dentro de la ventana inteligente
                if (deadlineMs > 0L && nowMs >= deadlineMs) {
                    // Respaldo obligatorio si alcanzó exactamente la hora límite
                    fireWakeUp(epochResult.phase, isFallback = true)
                    break
                } else if (inSmartWindow) {
                    when (epochResult.phase) {
                        SleepPhase.LIGHT_OR_REM,
                        SleepPhase.AWAKE -> {
                            // Disparo inmediato al salir de sueño profundo
                            fireWakeUp(epochResult.phase, isFallback = false)
                            break
                        }
                        SleepPhase.DEEP_SLEEP,
                        SleepPhase.CALIBRATING -> {
                            // Mantener en silencio y reevaluar en los próximos 30 segundos
                            Log.d(TAG, "Ventana activa en Sueño Profundo: posponiendo disparo 30s")
                        }
                    }
                }
            }
        }
    }

    private fun fireWakeUp(phase: SleepPhase, isFallback: Boolean) {
        if (alarmTriggeredForSession) return
        alarmTriggeredForSession = true

        // Cancelar el respaldo límite de hoy para evitar doble disparo
        AlarmScheduler.cancelTodayDeadlineFallback(this)

        // Programar el siguiente día si hay repetición semanal
        val config = AlarmPreferences.load(this)
        if (config.repeatDays.isNotEmpty()) {
            AlarmScheduler.scheduleSmartAlarm(this, config, skipToday = true)
        } else {
            AlarmPreferences.save(this, config.copy(enabled = false))
        }

        val wakeIntent = AlarmWakeUpActivity.createIntent(
            context = this,
            phase = phase,
            isFallback = isFallback,
            soundEnabled = soundEnabled
        )
        startActivity(wakeIntent)
        shutdownService()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                if (event.values.size >= 3) {
                    analyzer.onAccelerometerSample(
                        x = event.values[0],
                        y = event.values[1],
                        z = event.values[2],
                        timestampMs = nowMs
                    )
                }
            }

            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values.firstOrNull() ?: return
                if (event.accuracy != SensorManager.SENSOR_STATUS_NO_CONTACT && bpm > 0f) {
                    analyzer.onHeartRateSample(bpm, nowMs)
                }
            }

            Sensor.TYPE_HEART_BEAT -> {
                val confidence = event.values.firstOrNull() ?: 0f
                if (confidence >= 0.5f) {
                    analyzer.onHeartBeatEvent(nowMs)
                }
            }

            else -> {
                // Soporte para sensores IBI propietarios (valor en ms entre 300 y 2000)
                val candidateIbi = event.values.firstOrNull() ?: return
                if (candidateIbi in 300f..2000f) {
                    analyzer.onIbiIntervalSample(candidateIbi, nowMs)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Sin acción requerida; muestras sin contacto se filtran en onSensorChanged
    }

    private fun shutdownService() {
        evaluationJob?.cancel()
        evaluationJob = null

        if (sensorsRegistered) {
            sensorManager.unregisterListener(this)
            sensorsRegistered = false
        }

        if (passiveHealthRegistered) {
            passiveHealthRegistered = false
            serviceScope.launch {
                runCatching {
                    HealthServices.getClient(this@SmartAlarmService)
                        .passiveMonitoringClient
                        .clearPassiveListenerCallbackAsync()
                        .await()
                }
            }
        }

        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wakeLock = null

        _uiState.value = MonitoringUiState(
            isMonitoring = false,
            isInSmartWindow = false,
            lastEvaluationSummary = "Inactivo"
        )

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Monitoreo de Alarma Inteligente",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Notificación persistente durante la detección de fases del sueño"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("DormiWatch · Alarma Inteligente")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    override fun onDestroy() {
        shutdownService()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
