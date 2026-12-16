package com.sleepwake.wear

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Fases del sueño clasificadas en tiempo real cada 30 segundos.
 */
enum class SleepPhase(val displayName: String) {
    CALIBRATING("Calibrando"),
    DEEP_SLEEP("Sueño Profundo"),
    LIGHT_OR_REM("Sueño Ligero / REM"),
    AWAKE("Despierto")
}

/**
 * Resultado inmutable de una época de evaluación de 30 segundos.
 */
data class SleepEpochResult(
    val timestampMs: Long,
    val phase: SleepPhase,
    val avgHrBpm: Float,
    val hrStdDev60s: Float,
    val rmssdMs: Float?,
    val deepSleepHrBaseline: Float,
    val meanLinearAccel: Float,
    val microMovementCount: Int,
    val maxContinuousMovementMs: Long,
    val reason: String
)

/**
 * Motor de análisis biométrico en tiempo real para Samsung Galaxy Watch 7 (Wear OS 5).
 *
 * Combina:
 * 1. Acelerómetro de 3 ejes con filtro paso alto de gravedad para separar inmovilidad absoluta,
 *    micro-movimientos de muñeca y movimiento sostenido (> 15 segundos -> Despierto).
 * 2. Frecuencia cardíaca (HR) y variabilidad (HRV vía RMSSD de intervalos R-R / IBI si el
 *    sensor PPG/HeartBeat está disponible, o desviación estándar de pulso en ventana de 60s).
 */
class SleepPhaseAnalyzer {

    private data class HrSample(val timestampMs: Long, val bpm: Float)
    private data class IbiSample(val timestampMs: Long, val ibiMs: Float)
    private data class AccelSample(val timestampMs: Long, val linearMagnitude: Float)

    companion object {
        const val EPOCH_DURATION_MS = 30_000L
        private const val HR_WINDOW_MS = 60_000L
        private const val GRAVITY_ALPHA = 0.80f

        // Umbrales calibrados de aceleración lineal (m/s^2)
        private const val DEEP_IMMOBILITY_MAX_MEAN = 0.08f
        private const val MICRO_MOVEMENT_PEAK_THRESHOLD = 0.14f
        private const val MICRO_MOVEMENT_DEBOUNCE_MS = 850L
        private const val AWAKE_MOVEMENT_THRESHOLD = 0.36f
        private const val AWAKE_CONTINUOUS_MS = 15_000L
        private const val MOVEMENT_GAP_TOLERANCE_MS = 1_500L

        // Umbrales fisiológicos de frecuencia cardíaca y variabilidad
        private const val DEEP_HR_DELTA_MAX_BPM = 2.0f
        private const val DEEP_HR_STD_MAX_BPM = 2.2f
        private const val LIGHT_HR_DELTA_MIN_BPM = 3.2f
        private const val LIGHT_HR_STD_MIN_BPM = 2.6f
        private const val LIGHT_RMSSD_DELTA_MIN_MS = 12.0f
        private const val MIN_VALID_IBI_MS = 300f
        private const val MAX_VALID_IBI_MS = 2_000f
    }

    // Estado del filtro paso alto para aislar la gravedad (x, y, z)
    private val gravity = floatArrayOf(0f, 0f, 9.81f)
    private var gravityInitialized = false

    // Buffers deslizantes
    private val hrSamples60s = ArrayDeque<HrSample>()
    private val ibiSamples60s = ArrayDeque<IbiSample>()
    private val accelSamples30s = ArrayDeque<AccelSample>()
    private val initialCalibrationHrs = mutableListOf<Float>()

    // Estado de seguimiento de movimiento continuo y micro-movimientos
    private var lastMicroMovementMs = 0L
    private var lastBeatTimestampMs = 0L

    // Línea base adaptativa de la sesión nocturna
    private var deepSleepHrBaseline = 0f
    private var baselineRmssdMs = 28f
    private var epochCount = 0
    private var lastPhase: SleepPhase = SleepPhase.CALIBRATING

    @Synchronized
    fun resetSession() {
        gravityInitialized = false
        hrSamples60s.clear()
        ibiSamples60s.clear()
        accelSamples30s.clear()
        initialCalibrationHrs.clear()
        lastMicroMovementMs = 0L
        lastBeatTimestampMs = 0L
        deepSleepHrBaseline = 0f
        baselineRmssdMs = 28f
        epochCount = 0
        lastPhase = SleepPhase.CALIBRATING
    }

    /**
     * Ingiere una muestra del acelerómetro de 3 ejes (Sensor.TYPE_ACCELEROMETER).
     */
    @Synchronized
    fun onAccelerometerSample(x: Float, y: Float, z: Float, timestampMs: Long) {
        if (!gravityInitialized) {
            gravity[0] = x
            gravity[1] = y
            gravity[2] = z
            gravityInitialized = true
            return
        }

        // Filtro paso bajo para estimar vector gravedad
        gravity[0] = GRAVITY_ALPHA * gravity[0] + (1f - GRAVITY_ALPHA) * x
        gravity[1] = GRAVITY_ALPHA * gravity[1] + (1f - GRAVITY_ALPHA) * y
        gravity[2] = GRAVITY_ALPHA * gravity[2] + (1f - GRAVITY_ALPHA) * z

        // Aceleración lineal neta sin gravedad
        val lx = x - gravity[0]
        val ly = y - gravity[1]
        val lz = z - gravity[2]
        val linearMagnitude = sqrt(lx * lx + ly * ly + lz * lz)

        accelSamples30s.addLast(AccelSample(timestampMs, linearMagnitude))
        pruneQueue(accelSamples30s, timestampMs - EPOCH_DURATION_MS) { it.timestampMs }
    }

    /**
     * Ingiere frecuencia cardíaca en BPM desde Sensor.TYPE_HEART_RATE o Health Services.
     */
    @Synchronized
    fun onHeartRateSample(bpm: Float, timestampMs: Long) {
        if (bpm < 35f || bpm > 210f) return
        hrSamples60s.addLast(HrSample(timestampMs, bpm))
        pruneQueue(hrSamples60s, timestampMs - HR_WINDOW_MS) { it.timestampMs }

        if (initialCalibrationHrs.size < 40) {
            initialCalibrationHrs.add(bpm)
            if (initialCalibrationHrs.size >= 6) {
                val sorted = initialCalibrationHrs.sorted()
                // Percentil 25 como estimación inicial del pulso en reposo profundo
                val p25Index = (sorted.size * 0.25f).toInt().coerceIn(0, sorted.lastIndex)
                deepSleepHrBaseline = sorted[p25Index]
            }
        } else if (deepSleepHrBaseline <= 0f) {
            deepSleepHrBaseline = bpm
        }
    }

    /**
     * Ingiere un latido individual (Sensor.TYPE_HEART_BEAT) para derivar intervalos R-R (IBI).
     */
    @Synchronized
    fun onHeartBeatEvent(timestampMs: Long) {
        if (lastBeatTimestampMs > 0L) {
            val ibiMs = (timestampMs - lastBeatTimestampMs).toFloat()
            onIbiIntervalSample(ibiMs, timestampMs)
        }
        lastBeatTimestampMs = timestampMs
    }

    /**
     * Ingiere directamente un intervalo inter-latido (IBI / R-R) en milisegundos
     * cuando lo entrega el sensor PPG de Samsung.
     */
    @Synchronized
    fun onIbiIntervalSample(ibiMs: Float, timestampMs: Long) {
        if (ibiMs < MIN_VALID_IBI_MS || ibiMs > MAX_VALID_IBI_MS) return
        ibiSamples60s.addLast(IbiSample(timestampMs, ibiMs))
        pruneQueue(ibiSamples60s, timestampMs - HR_WINDOW_MS) { it.timestampMs }

        // También alimenta el pulso instantáneo equivalente si no llegó muestra BPM reciente
        val instantBpm = 60_000f / ibiMs
        if (hrSamples60s.isEmpty() || timestampMs - hrSamples60s.last().timestampMs > 2_500L) {
            onHeartRateSample(instantBpm, timestampMs)
        }
    }

    /**
     * Evalúa la fase del sueño actual usando los últimos 30s de acelerómetro y 60s de HR/HRV.
     * Debe invocarse cada 30 segundos desde SmartAlarmService.
     */
    @Synchronized
    fun evaluateEpoch(nowMs: Long): SleepEpochResult {
        pruneQueue(accelSamples30s, nowMs - EPOCH_DURATION_MS) { it.timestampMs }
        pruneQueue(hrSamples60s, nowMs - HR_WINDOW_MS) { it.timestampMs }
        pruneQueue(ibiSamples60s, nowMs - HR_WINDOW_MS) { it.timestampMs }

        epochCount++

        val (meanAccel, microCount, maxContinuousMs) = analyzeMovementEpoch()
        val avgHr = if (hrSamples60s.isNotEmpty()) {
            hrSamples60s.map { it.bpm }.average().toFloat()
        } else {
            deepSleepHrBaseline
        }
        val hrStdDev = computeStdDev(hrSamples60s.map { it.bpm })
        val rmssd = computeRmssd(ibiSamples60s.map { it.ibiMs })

        // Si aún no hay baseline cardíaca válida, usar pulso actual o valor neutro
        if (deepSleepHrBaseline <= 0f && avgHr > 0f) {
            deepSleepHrBaseline = avgHr
        }

        val effectiveBaseline = if (deepSleepHrBaseline > 0f) deepSleepHrBaseline else 58f
        val hrDelta = if (avgHr > 0f) avgHr - effectiveBaseline else 0f
        val rmssdDelta = if (rmssd != null) rmssd - baselineRmssdMs else 0f

        // 1. REGLA DESPIERTO: movimiento continuo > 15 segundos
        val (detectedPhase, reason) = when {
            maxContinuousMs >= AWAKE_CONTINUOUS_MS -> {
                SleepPhase.AWAKE to "Movimiento continuo sostenido (${maxContinuousMs / 1000}s > 15s)"
            }

            // 2. REGLA SUEÑO PROFUNDO: inmovilidad casi total + HR baja y muy estable
            meanAccel < DEEP_IMMOBILITY_MAX_MEAN &&
                microCount <= 1 &&
                maxContinuousMs < 3_000L &&
                hrDelta <= DEEP_HR_DELTA_MAX_BPM &&
                hrStdDev < DEEP_HR_STD_MAX_BPM &&
                (rmssd == null || rmssdDelta <= 10f) -> {
                // Actualizar promedio basal de sueño profundo con media móvil exponencial lenta
                if (avgHr > 35f) {
                    deepSleepHrBaseline = deepSleepHrBaseline * 0.90f + avgHr * 0.10f
                }
                if (rmssd != null && rmssd > 5f) {
                    baselineRmssdMs = baselineRmssdMs * 0.90f + rmssd * 0.10f
                }
                SleepPhase.DEEP_SLEEP to "Inmovilidad (${format2(meanAccel)} m/s²) y pulso estable (${format1(avgHr)} bpm, SD ${format1(hrStdDev)})"
            }

            // 3. REGLA SUEÑO LIGERO / REM: micro-movimientos O elevación/variabilidad cardíaca
            microCount >= 2 ||
                meanAccel >= DEEP_IMMOBILITY_MAX_MEAN ||
                hrDelta >= LIGHT_HR_DELTA_MIN_BPM ||
                hrStdDev >= LIGHT_HR_STD_MIN_BPM ||
                rmssdDelta >= LIGHT_RMSSD_DELTA_MIN_MS -> {
                val triggerDesc = buildList {
                    if (microCount >= 2 || meanAccel >= DEEP_IMMOBILITY_MAX_MEAN) {
                        add("$microCount micro-movimientos")
                    }
                    if (hrDelta >= LIGHT_HR_DELTA_MIN_BPM) {
                        add("HR +${format1(hrDelta)} bpm sobre base")
                    }
                    if (hrStdDev >= LIGHT_HR_STD_MIN_BPM) {
                        add("SD pulso ${format1(hrStdDev)} bpm")
                    }
                    if (rmssd != null && rmssdDelta >= LIGHT_RMSSD_DELTA_MIN_MS) {
                        add("HRV RMSSD ${format1(rmssd)} ms")
                    }
                }.joinToString(" + ").ifEmpty { "Transición fisiológica ligera" }

                SleepPhase.LIGHT_OR_REM to triggerDesc
            }

            // Zona limítrofe: conservar estado previo o clasificar como sueño profundo conservador
            else -> {
                if (lastPhase == SleepPhase.DEEP_SLEEP || epochCount <= 2) {
                    SleepPhase.DEEP_SLEEP to "Reposo estable sin micro-movimientos"
                } else {
                    SleepPhase.LIGHT_OR_REM to "Estabilidad intermedia en transición"
                }
            }
        }

        lastPhase = detectedPhase

        return SleepEpochResult(
            timestampMs = nowMs,
            phase = detectedPhase,
            avgHrBpm = avgHr,
            hrStdDev60s = hrStdDev,
            rmssdMs = rmssd,
            deepSleepHrBaseline = effectiveBaseline,
            meanLinearAccel = meanAccel,
            microMovementCount = microCount,
            maxContinuousMovementMs = maxContinuousMs,
            reason = reason
        )
    }

    private data class MovementMetrics(
        val meanAccel: Float,
        val microMovementCount: Int,
        val maxContinuousMs: Long
    )

    private fun analyzeMovementEpoch(): MovementMetrics {
        if (accelSamples30s.isEmpty()) {
            return MovementMetrics(meanAccel = 0f, microMovementCount = 0, maxContinuousMs = 0L)
        }

        var sumAccel = 0f
        var microCount = 0
        var localLastMicroMs = 0L

        var currentRunStartMs: Long? = null
        var lastActiveSampleMs: Long? = null
        var maxRunMs = 0L

        for (sample in accelSamples30s) {
            sumAccel += sample.linearMagnitude

            // Conteo de micro-movimientos discretos de muñeca
            if (sample.linearMagnitude >= MICRO_MOVEMENT_PEAK_THRESHOLD &&
                sample.timestampMs - localLastMicroMs >= MICRO_MOVEMENT_DEBOUNCE_MS
            ) {
                microCount++
                localLastMicroMs = sample.timestampMs
            }

            // Detección de rachas de movimiento continuo (>15s = Despierto)
            if (sample.linearMagnitude >= AWAKE_MOVEMENT_THRESHOLD) {
                if (currentRunStartMs == null) {
                    currentRunStartMs = sample.timestampMs
                }
                lastActiveSampleMs = sample.timestampMs
                val runDuration = sample.timestampMs - currentRunStartMs
                if (runDuration > maxRunMs) {
                    maxRunMs = runDuration
                }
            } else if (lastActiveSampleMs != null &&
                sample.timestampMs - lastActiveSampleMs > MOVEMENT_GAP_TOLERANCE_MS
            ) {
                currentRunStartMs = null
                lastActiveSampleMs = null
            }
        }

        lastMicroMovementMs = localLastMicroMs
        val mean = sumAccel / accelSamples30s.size
        return MovementMetrics(mean, microCount, maxRunMs)
    }

    private fun computeStdDev(values: List<Float>): Float {
        if (values.size < 2) return 0f
        val mean = values.average()
        val variance = values.sumOf { (it - mean).pow(2) } / values.size
        return sqrt(variance).toFloat()
    }

    private fun computeRmssd(ibis: List<Float>): Float? {
        if (ibis.size < 5) return null
        var sumSqDiff = 0.0
        var pairs = 0
        for (i in 1 until ibis.size) {
            val diff = (ibis[i] - ibis[i - 1]).toDouble()
            // Filtrar artefactos de lectura PPG (> 300ms de salto entre latidos adyacentes)
            if (abs(diff) <= 300.0) {
                sumSqDiff += diff * diff
                pairs++
            }
        }
        if (pairs < 3) return null
        return sqrt(sumSqDiff / pairs).toFloat()
    }

    private inline fun <T> pruneQueue(
        queue: ArrayDeque<T>,
        minTimestampMs: Long,
        timestampSelector: (T) -> Long
    ) {
        while (queue.isNotEmpty() && timestampSelector(queue.first()) < minTimestampMs) {
            queue.removeFirst()
        }
    }

    private fun format1(v: Float): String = String.format("%.1f", v)
    private fun format2(v: Float): String = String.format("%.2f", v)
}
