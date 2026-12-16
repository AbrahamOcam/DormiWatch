package com.sleepwake.wear

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Configuración persistente de la Alarma Inteligente de Sueño.
 * repeatDays usa los valores ISO de DayOfWeek: 1 = Lunes ... 7 = Domingo.
 */
data class SmartAlarmConfig(
    val enabled: Boolean = true,
    val hour: Int = 7,
    val minute: Int = 30,
    val windowMinutes: Int = 30,
    val repeatDays: Set<Int> = setOf(1, 2, 3, 4, 5),
    val soundEnabled: Boolean = true
) {
    fun formattedDeadline(): String =
        LocalTime.of(hour, minute).format(DateTimeFormatter.ofPattern("HH:mm"))

    fun formattedSmartWindow(): String {
        val end = LocalTime.of(hour, minute)
        val start = end.minusMinutes(windowMinutes.toLong())
        val fmt = DateTimeFormatter.ofPattern("HH:mm")
        return "${start.format(fmt)} - ${end.format(fmt)}"
    }
}

/**
 * Almacenamiento reactivo en SharedPreferences para mantener sincronizada
 * la UI de Compose, el Foreground Service y los BroadcastReceivers.
 */
object AlarmPreferences {
    private const val PREFS_NAME = "dormiwatch_smart_alarm_prefs"
    private const val KEY_ENABLED = "alarm_enabled"
    private const val KEY_HOUR = "alarm_hour"
    private const val KEY_MINUTE = "alarm_minute"
    private const val KEY_WINDOW = "alarm_window_minutes"
    private const val KEY_DAYS = "alarm_repeat_days"
    private const val KEY_SOUND = "alarm_sound_enabled"
    private const val KEY_NEXT_DEADLINE_MS = "next_deadline_ms"
    private const val KEY_NEXT_WINDOW_START_MS = "next_window_start_ms"

    private val _configFlow = MutableStateFlow(SmartAlarmConfig())
    val configFlow: StateFlow<SmartAlarmConfig> = _configFlow.asStateFlow()

    fun load(context: Context): SmartAlarmConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawDays = prefs.getStringSet(KEY_DAYS, setOf("1", "2", "3", "4", "5")).orEmpty()
        val parsedDays = rawDays.mapNotNull { it.toIntOrNull() }.filter { it in 1..7 }.toSet()

        val config = SmartAlarmConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            hour = prefs.getInt(KEY_HOUR, 7).coerceIn(0, 23),
            minute = prefs.getInt(KEY_MINUTE, 30).coerceIn(0, 59),
            windowMinutes = prefs.getInt(KEY_WINDOW, 30).takeIf { it in listOf(10, 15, 20, 30) } ?: 30,
            repeatDays = parsedDays,
            soundEnabled = prefs.getBoolean(KEY_SOUND, true)
        )
        _configFlow.value = config
        return config
    }

    fun save(context: Context, config: SmartAlarmConfig) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putInt(KEY_HOUR, config.hour)
            .putInt(KEY_MINUTE, config.minute)
            .putInt(KEY_WINDOW, config.windowMinutes)
            .putStringSet(KEY_DAYS, config.repeatDays.map { it.toString() }.toSet())
            .putBoolean(KEY_SOUND, config.soundEnabled)
            .apply()
        _configFlow.value = config
    }

    fun saveScheduledTimestamps(context: Context, windowStartMs: Long, deadlineMs: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_NEXT_WINDOW_START_MS, windowStartMs)
            .putLong(KEY_NEXT_DEADLINE_MS, deadlineMs)
            .apply()
    }

    fun getScheduledWindowStartMs(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_NEXT_WINDOW_START_MS, 0L)

    fun getScheduledDeadlineMs(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_NEXT_DEADLINE_MS, 0L)
}

/**
 * Programador exacto con AlarmManager.setExactAndAllowWhileIdle para Wear OS 5.
 *
 * Programa tres hitos exactos:
 * 1. Inicio de monitoreo basal en bajo consumo (90 min antes de la hora límite).
 * 2. Entrada a la ventana inteligente (ej. 07:00 para límite 07:30 con ventana de 30m).
 * 3. Respaldo obligatorio a la hora límite máxima (ej. 07:30) garantizado incluso en Doze.
 */
object AlarmScheduler {

    const val ACTION_START_MONITORING = "com.sleepwake.wear.ACTION_START_MONITORING"
    const val ACTION_ENTER_SMART_WINDOW = "com.sleepwake.wear.ACTION_ENTER_SMART_WINDOW"
    const val ACTION_DEADLINE_FALLBACK = "com.sleepwake.wear.ACTION_DEADLINE_FALLBACK"
    const val ACTION_SNOOZE_RING = "com.sleepwake.wear.ACTION_SNOOZE_RING"

    const val EXTRA_WINDOW_START_MS = "extra_window_start_ms"
    const val EXTRA_DEADLINE_MS = "extra_deadline_ms"
    const val EXTRA_SOUND_ENABLED = "extra_sound_enabled"

    private const val REQ_START_MONITORING = 1001
    private const val REQ_ENTER_WINDOW = 1002
    private const val REQ_DEADLINE_FALLBACK = 1003
    private const val REQ_SNOOZE = 1004

    // Tiempo previo al límite para capturar línea base cardíaca en bajo consumo
    private const val BASELINE_PRELOAD_MINUTES = 90L

    fun canScheduleExactAlarms(context: Context): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
    }

    fun scheduleSmartAlarm(
        context: Context,
        config: SmartAlarmConfig,
        skipToday: Boolean = false
    ) {
        cancelAllAlarms(context)
        if (!config.enabled) return

        val now = ZonedDateTime.now()
        val nextDeadline = computeNextDeadline(now, config, skipToday)
        val deadlineMs = nextDeadline.toInstant().toEpochMilli()
        val windowStartMs = nextDeadline.minusMinutes(config.windowMinutes.toLong())
            .toInstant()
            .toEpochMilli()
        val monitorStartMs = nextDeadline.minusMinutes(BASELINE_PRELOAD_MINUTES)
            .toInstant()
            .toEpochMilli()

        AlarmPreferences.saveScheduledTimestamps(context, windowStartMs, deadlineMs)

        val nowMs = System.currentTimeMillis()
        val alarmManager = context.getSystemService(AlarmManager::class.java)

        // 1. Inicio de monitoreo nocturno basal (o arranque inmediato si ya estamos dentro de los 90m)
        val effectiveMonitorMs = maxOf(nowMs + 2_000L, monitorStartMs)
        scheduleExact(
            alarmManager = alarmManager,
            triggerAtMs = effectiveMonitorMs,
            pendingIntent = buildReceiverIntent(
                context = context,
                action = ACTION_START_MONITORING,
                requestCode = REQ_START_MONITORING,
                windowStartMs = windowStartMs,
                deadlineMs = deadlineMs,
                soundEnabled = config.soundEnabled
            )
        )

        // 2. Entrada exacta a la ventana inteligente (ej. 07:00)
        if (windowStartMs > nowMs) {
            scheduleExact(
                alarmManager = alarmManager,
                triggerAtMs = windowStartMs,
                pendingIntent = buildReceiverIntent(
                    context = context,
                    action = ACTION_ENTER_SMART_WINDOW,
                    requestCode = REQ_ENTER_WINDOW,
                    windowStartMs = windowStartMs,
                    deadlineMs = deadlineMs,
                    soundEnabled = config.soundEnabled
                )
            )
        }

        // 3. Respaldo obligatorio a la hora límite máxima (ej. 07:30)
        scheduleExact(
            alarmManager = alarmManager,
            triggerAtMs = deadlineMs,
            pendingIntent = buildReceiverIntent(
                context = context,
                action = ACTION_DEADLINE_FALLBACK,
                requestCode = REQ_DEADLINE_FALLBACK,
                windowStartMs = windowStartMs,
                deadlineMs = deadlineMs,
                soundEnabled = config.soundEnabled
            )
        )
    }

    /**
     * Cancela únicamente el respaldo límite de hoy cuando la alarma inteligente
     * ya despertó al usuario en Sueño Ligero / REM antes de la hora límite.
     */
    fun cancelTodayDeadlineFallback(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, SmartAlarmReceiver::class.java).apply {
            action = ACTION_DEADLINE_FALLBACK
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_DEADLINE_FALLBACK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pi)
    }

    /**
     * Programa una repetición (posponer) exacta de 5 minutos.
     */
    fun scheduleSnooze(context: Context, snoozeMinutes: Int = 5) {
        val config = AlarmPreferences.load(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val triggerAtMs = System.currentTimeMillis() + snoozeMinutes * 60_000L
        val pi = buildReceiverIntent(
            context = context,
            action = ACTION_SNOOZE_RING,
            requestCode = REQ_SNOOZE,
            windowStartMs = triggerAtMs,
            deadlineMs = triggerAtMs,
            soundEnabled = config.soundEnabled
        )
        scheduleExact(alarmManager, triggerAtMs, pi)
    }

    fun cancelAllAlarms(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val actions = listOf(
            ACTION_START_MONITORING to REQ_START_MONITORING,
            ACTION_ENTER_SMART_WINDOW to REQ_ENTER_WINDOW,
            ACTION_DEADLINE_FALLBACK to REQ_DEADLINE_FALLBACK,
            ACTION_SNOOZE_RING to REQ_SNOOZE
        )
        for ((action, reqCode) in actions) {
            val intent = Intent(context, SmartAlarmReceiver::class.java).apply {
                this.action = action
            }
            val pi = PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pi)
        }
    }

    private fun scheduleExact(
        alarmManager: AlarmManager,
        triggerAtMs: Long,
        pendingIntent: PendingIntent
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            // Alternativa segura si el usuario aún no concedió el permiso especial
            val clockInfo = AlarmManager.AlarmClockInfo(triggerAtMs, pendingIntent)
            alarmManager.setAlarmClock(clockInfo, pendingIntent)
        } else {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMs,
                pendingIntent
            )
        }
    }

    private fun buildReceiverIntent(
        context: Context,
        action: String,
        requestCode: Int,
        windowStartMs: Long,
        deadlineMs: Long,
        soundEnabled: Boolean
    ): PendingIntent {
        val intent = Intent(context, SmartAlarmReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_WINDOW_START_MS, windowStartMs)
            putExtra(EXTRA_DEADLINE_MS, deadlineMs)
            putExtra(EXTRA_SOUND_ENABLED, soundEnabled)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun computeNextDeadline(
        now: ZonedDateTime,
        config: SmartAlarmConfig,
        skipToday: Boolean
    ): ZonedDateTime {
        var candidate = now
            .withHour(config.hour)
            .withMinute(config.minute)
            .withSecond(0)
            .withNano(0)

        if (skipToday || !candidate.isAfter(now)) {
            candidate = candidate.plusDays(1)
        }

        if (config.repeatDays.isEmpty()) {
            return candidate
        }

        for (offset in 0..7) {
            val testDay = candidate.plusDays(offset.toLong())
            val isoDay: Int = DayOfWeek.from(testDay).value
            if (isoDay in config.repeatDays) {
                return testDay
            }
        }
        return candidate
    }
}

/**
 * BroadcastReceiver que recibe los eventos exactos de AlarmManager y coordina
 * el Foreground Service y la pantalla de despertador sobre bloqueo.
 */
class SmartAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val windowStartMs = intent.getLongExtra(
            AlarmScheduler.EXTRA_WINDOW_START_MS,
            AlarmPreferences.getScheduledWindowStartMs(context)
        )
        val deadlineMs = intent.getLongExtra(
            AlarmScheduler.EXTRA_DEADLINE_MS,
            AlarmPreferences.getScheduledDeadlineMs(context)
        )
        val soundEnabled = intent.getBooleanExtra(
            AlarmScheduler.EXTRA_SOUND_ENABLED,
            AlarmPreferences.load(context).soundEnabled
        )

        when (intent.action) {
            AlarmScheduler.ACTION_START_MONITORING -> {
                val serviceIntent = Intent(context, SmartAlarmService::class.java).apply {
                    action = SmartAlarmService.ACTION_START_SLEEP_MONITORING
                    putExtra(AlarmScheduler.EXTRA_WINDOW_START_MS, windowStartMs)
                    putExtra(AlarmScheduler.EXTRA_DEADLINE_MS, deadlineMs)
                    putExtra(AlarmScheduler.EXTRA_SOUND_ENABLED, soundEnabled)
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            }

            AlarmScheduler.ACTION_ENTER_SMART_WINDOW -> {
                val serviceIntent = Intent(context, SmartAlarmService::class.java).apply {
                    action = SmartAlarmService.ACTION_ACTIVATE_SMART_WINDOW
                    putExtra(AlarmScheduler.EXTRA_WINDOW_START_MS, windowStartMs)
                    putExtra(AlarmScheduler.EXTRA_DEADLINE_MS, deadlineMs)
                    putExtra(AlarmScheduler.EXTRA_SOUND_ENABLED, soundEnabled)
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            }

            AlarmScheduler.ACTION_DEADLINE_FALLBACK -> {
                // Respaldo obligatorio a la hora límite máxima (ej. 07:30)
                val lastPhase = SmartAlarmService.uiState.value.currentPhase
                SmartAlarmService.stopMonitoring(context)

                val wakeIntent = AlarmWakeUpActivity.createIntent(
                    context = context,
                    phase = if (lastPhase == SleepPhase.CALIBRATING) SleepPhase.DEEP_SLEEP else lastPhase,
                    isFallback = true,
                    soundEnabled = soundEnabled
                )
                context.startActivity(wakeIntent)

                val config = AlarmPreferences.load(context)
                if (config.repeatDays.isNotEmpty()) {
                    AlarmScheduler.scheduleSmartAlarm(context, config, skipToday = true)
                } else {
                    AlarmPreferences.save(context, config.copy(enabled = false))
                }
            }

            AlarmScheduler.ACTION_SNOOZE_RING -> {
                val wakeIntent = AlarmWakeUpActivity.createIntent(
                    context = context,
                    phase = SleepPhase.LIGHT_OR_REM,
                    isFallback = false,
                    isSnooze = true,
                    soundEnabled = soundEnabled
                )
                context.startActivity(wakeIntent)
            }
        }
    }
}

/**
 * Restaura la programación exacta tras reiniciar el Samsung Galaxy Watch 7.
 */
class BootRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val config = AlarmPreferences.load(context)
            if (config.enabled) {
                AlarmScheduler.scheduleSmartAlarm(context, config)
            }
        }
    }
}
