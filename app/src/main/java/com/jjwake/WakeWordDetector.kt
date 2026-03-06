package com.jjwake

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/**
 * Wake word detector using mel-frequency energy features and Dynamic Time Warping.
 *
 * Flow:
 * 1. Training: user records N samples of the wake word, features are extracted and saved.
 * 2. Detection: continuously captures audio in a sliding window, extracts features,
 *    and compares against stored templates using DTW. Fires callback when match found.
 */
class WakeWordDetector(private val context: Context) {

    companion object {
        private const val TAG = "WakeWordDetector"
        const val SAMPLE_RATE = 16000
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        // Feature extraction params
        private const val FRAME_SIZE = 512        // 32ms at 16kHz
        private const val HOP_SIZE = 256          // 16ms hop
        private const val NUM_MEL_BANDS = 20
        private const val MEL_LOW_FREQ = 300.0
        private const val MEL_HIGH_FREQ = 7000.0

        // Detection params
        private const val MAX_WAKE_WORD_SEC = 2.0
        private const val SLIDING_WINDOW_SEC = 2.5
        private const val COOLDOWN_MS = 5000L
        private const val SPEECH_ENERGY_THRESHOLD = 500.0  // RMS threshold to filter ambient noise
    }

    interface Listener {
        fun onWakeWordDetected()
        fun onListeningStarted()
        fun onListeningStopped()
    }

    var listener: Listener? = null
    var threshold: Float = SettingsManager.DEFAULT_THRESHOLD

    private var audioRecord: AudioRecord? = null
    @Volatile private var isListening = false
    private var templates: List<Array<FloatArray>> = emptyList()
    private var lastDetectionTime = 0L

    // Precomputed mel filterbank
    private val melFilterbank: Array<FloatArray> by lazy { buildMelFilterbank() }

    // --- Public API ---

    fun loadTemplates() {
        val dir = templateDir()
        if (!dir.exists()) return
        val loaded = mutableListOf<Array<FloatArray>>()
        dir.listFiles { f -> f.name.endsWith(".feat") }?.sorted()?.forEach { file ->
            try {
                loaded.add(loadFeatureFile(file))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load template ${file.name}", e)
            }
        }
        templates = loaded
        Log.d(TAG, "Loaded ${templates.size} wake word templates")
    }

    fun startListening() {
        if (isListening) return
        if (templates.isEmpty()) {
            Log.e(TAG, "No templates loaded, cannot start detection")
            return
        }

        val bufSize = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING),
            SAMPLE_RATE * 2 * 3 // 3 seconds buffer
        )

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE, CHANNEL, ENCODING, bufSize
        )

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            return
        }

        isListening = true
        audioRecord?.startRecording()
        listener?.onListeningStarted()

        Thread(::detectionLoop, "WakeWordDetection").start()
    }

    fun stopListening() {
        isListening = false
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord", e)
        }
        audioRecord = null
        listener?.onListeningStopped()
    }

    /**
     * Records a training sample, extracts features, and saves to disk.
     * Returns the sample index (0-based).
     */
    fun recordTrainingSample(durationMs: Long = 1500L): Int {
        val numSamples = (SAMPLE_RATE * durationMs / 1000).toInt()
        val buffer = ShortArray(numSamples)

        val bufSize = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING),
            numSamples * 2
        )

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE, CHANNEL, ENCODING, bufSize
        )

        recorder.startRecording()
        var offset = 0
        while (offset < numSamples) {
            val read = recorder.read(buffer, offset, minOf(1024, numSamples - offset))
            if (read > 0) offset += read
        }
        recorder.stop()
        recorder.release()

        // Trim silence from start and end
        val trimmed = trimSilence(buffer, offset)
        val features = extractFeatures(trimmed)

        val dir = templateDir()
        dir.mkdirs()
        val existingCount = dir.listFiles { f -> f.name.endsWith(".feat") }?.size ?: 0
        val file = File(dir, "template_$existingCount.feat")
        saveFeatureFile(file, features)

        Log.d(TAG, "Saved training sample $existingCount (${trimmed.size} samples, ${features.size} frames)")
        return existingCount
    }

    fun clearTrainingData() {
        val dir = templateDir()
        dir.listFiles()?.forEach { it.delete() }
        templates = emptyList()
    }

    fun getTrainingSampleCount(): Int {
        val dir = templateDir()
        return dir.listFiles { f -> f.name.endsWith(".feat") }?.size ?: 0
    }

    // --- Detection loop ---

    private fun detectionLoop() {
        val windowSamples = (SLIDING_WINDOW_SEC * SAMPLE_RATE).toInt()
        val ringBuffer = ShortArray(windowSamples)
        var ringPos = 0
        val readBuf = ShortArray(HOP_SIZE)

        // Compute average template length for constraining query
        val avgTemplateFrames = if (templates.isNotEmpty())
            templates.map { it.size }.average().toInt() else 30

        while (isListening) {
            val read = audioRecord?.read(readBuf, 0, readBuf.size) ?: -1
            if (read <= 0) continue

            // Write into ring buffer
            for (i in 0 until read) {
                ringBuffer[ringPos % windowSamples] = readBuf[i]
                ringPos++
            }

            // Only check every ~250ms to save CPU
            if (ringPos % (SAMPLE_RATE / 4) < HOP_SIZE) {
                val now = System.currentTimeMillis()
                if (now - lastDetectionTime < COOLDOWN_MS) continue

                // Linearize ring buffer
                val linearBuf = linearize(ringBuffer, ringPos, windowSamples)
                val trimmed = trimSilence(linearBuf, linearBuf.size)

                if (trimmed.size < FRAME_SIZE * 2) continue

                // Check if there's actual speech energy (not just ambient noise)
                val rmsEnergy = computeRms(trimmed)
                if (rmsEnergy < SPEECH_ENERGY_THRESHOLD) continue

                val features = extractFeatures(trimmed)
                if (features.size < 3) continue

                // Constrain query to be similar length to templates
                // Try multiple windows within the trimmed audio
                var bestScore = Float.MAX_VALUE
                val maxQueryFrames = (avgTemplateFrames * 1.5).toInt()
                val minQueryFrames = (avgTemplateFrames * 0.5).toInt()

                for (template in templates) {
                    // Slide a window roughly the template's length across the features
                    val queryLen = template.size.coerceIn(minQueryFrames, maxQueryFrames)
                    if (features.size <= queryLen) {
                        // Features shorter than template — compare directly
                        val dist = dtwDistance(template, features)
                        val normalized = dist / (template.size + features.size)
                        bestScore = minOf(bestScore, normalized)
                    } else {
                        // Try the last N windows (most recent audio is most relevant)
                        val step = maxOf(1, queryLen / 4)
                        var offset = maxOf(0, features.size - queryLen)
                        while (offset + queryLen <= features.size) {
                            val subQuery = features.sliceArray(offset until offset + queryLen)
                            val dist = dtwDistance(template, subQuery)
                            val normalized = dist / (template.size + subQuery.size)
                            bestScore = minOf(bestScore, normalized)
                            offset += step
                            if (offset == 0) break
                        }
                        // Also try from the start
                        if (features.size >= queryLen) {
                            val subQuery = features.sliceArray(0 until queryLen)
                            val dist = dtwDistance(template, subQuery)
                            val normalized = dist / (template.size + subQuery.size)
                            bestScore = minOf(bestScore, normalized)
                        }
                    }
                }

                // Lower score = better match. Convert to similarity.
                val similarity = 1.0f / (1.0f + bestScore)

                Log.d(TAG, "Detection check: similarity=$similarity threshold=$threshold bestScore=$bestScore rms=$rmsEnergy")

                if (similarity >= threshold) {
                    Log.d(TAG, "Wake word detected! similarity=$similarity threshold=$threshold")
                    lastDetectionTime = now
                    listener?.onWakeWordDetected()
                }
            }
        }
    }

    private fun computeRms(audio: ShortArray): Double {
        var sum = 0.0
        for (s in audio) sum += s.toDouble() * s
        return sqrt(sum / audio.size)
    }

    private fun linearize(ring: ShortArray, writePos: Int, size: Int): ShortArray {
        val result = ShortArray(size)
        val start = if (writePos >= size) writePos % size else 0
        for (i in 0 until size) {
            result[i] = ring[(start + i) % size]
        }
        return result
    }

    // --- Feature extraction ---

    fun extractFeatures(audio: ShortArray): Array<FloatArray> {
        val numFrames = (audio.size - FRAME_SIZE) / HOP_SIZE + 1
        if (numFrames <= 0) return emptyArray()

        val frames = Array(numFrames) { FloatArray(NUM_MEL_BANDS) }

        for (i in 0 until numFrames) {
            val offset = i * HOP_SIZE
            val frame = FloatArray(FRAME_SIZE)

            // Apply Hamming window
            for (j in 0 until FRAME_SIZE) {
                if (offset + j < audio.size) {
                    val window = 0.54f - 0.46f * cos(2.0f * PI.toFloat() * j / (FRAME_SIZE - 1))
                    frame[j] = audio[offset + j].toFloat() * window
                }
            }

            // Compute power spectrum via FFT
            val spectrum = computePowerSpectrum(frame)

            // Apply mel filterbank
            for (b in 0 until NUM_MEL_BANDS) {
                var energy = 0f
                for (k in spectrum.indices) {
                    energy += spectrum[k] * melFilterbank[b][k]
                }
                frames[i][b] = ln(maxOf(energy, 1e-10f))
            }
        }

        return frames
    }

    private fun computePowerSpectrum(frame: FloatArray): FloatArray {
        // Zero-pad to next power of 2
        val n = Integer.highestOneBit(frame.size - 1) shl 1
        val real = FloatArray(n)
        val imag = FloatArray(n)
        frame.copyInto(real)

        // In-place FFT (Cooley-Tukey)
        fft(real, imag)

        // Power spectrum (only first half + 1)
        val specSize = n / 2 + 1
        val power = FloatArray(specSize)
        for (i in 0 until specSize) {
            power[i] = real[i] * real[i] + imag[i] * imag[i]
        }
        return power
    }

    private fun fft(real: FloatArray, imag: FloatArray) {
        val n = real.size
        // Bit reversal
        var j = 0
        for (i in 0 until n) {
            if (i < j) {
                var tmp = real[i]; real[i] = real[j]; real[j] = tmp
                tmp = imag[i]; imag[i] = imag[j]; imag[j] = tmp
            }
            var m = n shr 1
            while (m >= 1 && j >= m) { j -= m; m = m shr 1 }
            j += m
        }

        // FFT butterfly
        var step = 1
        while (step < n) {
            val halfStep = step
            step = step shl 1
            val angle = -PI.toFloat() / halfStep
            val wReal = cos(angle)
            val wImag = sin(angle)
            for (k in 0 until n step step) {
                var curReal = 1f
                var curImag = 0f
                for (m2 in 0 until halfStep) {
                    val idx1 = k + m2
                    val idx2 = idx1 + halfStep
                    val tReal = curReal * real[idx2] - curImag * imag[idx2]
                    val tImag = curReal * imag[idx2] + curImag * real[idx2]
                    real[idx2] = real[idx1] - tReal
                    imag[idx2] = imag[idx1] - tImag
                    real[idx1] = real[idx1] + tReal
                    imag[idx1] = imag[idx1] + tImag
                    val newReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = newReal
                }
            }
        }
    }

    private fun buildMelFilterbank(): Array<FloatArray> {
        val specSize = FRAME_SIZE / 2 + 1
        val melLow = hzToMel(MEL_LOW_FREQ)
        val melHigh = hzToMel(MEL_HIGH_FREQ)

        val melPoints = FloatArray(NUM_MEL_BANDS + 2) { i ->
            melToHz(melLow + (melHigh - melLow) * i / (NUM_MEL_BANDS + 1))
        }

        val binPoints = IntArray(melPoints.size) { i ->
            ((melPoints[i] * FRAME_SIZE) / SAMPLE_RATE).toInt().coerceIn(0, specSize - 1)
        }

        return Array(NUM_MEL_BANDS) { band ->
            val filter = FloatArray(specSize)
            val left = binPoints[band]
            val center = binPoints[band + 1]
            val right = binPoints[band + 2]

            for (k in left until center) {
                if (center > left) filter[k] = (k - left).toFloat() / (center - left)
            }
            for (k in center until right) {
                if (right > center) filter[k] = (right - k).toFloat() / (right - center)
            }
            filter
        }
    }

    private fun hzToMel(hz: Double): Float = (2595.0 * log10(1.0 + hz / 700.0)).toFloat()
    private fun melToHz(mel: Float): Float = (700.0 * (10.0.pow(mel / 2595.0) - 1.0)).toFloat()

    // --- Dynamic Time Warping ---

    private fun dtwDistance(template: Array<FloatArray>, query: Array<FloatArray>): Float {
        val n = template.size
        val m = query.size

        // Use two-row optimization to save memory
        var prev = FloatArray(m + 1) { Float.MAX_VALUE }
        var curr = FloatArray(m + 1) { Float.MAX_VALUE }
        prev[0] = 0f

        for (i in 1..n) {
            curr[0] = Float.MAX_VALUE
            for (j in 1..m) {
                val cost = euclideanDist(template[i - 1], query[j - 1])
                curr[j] = cost + minOf(prev[j], curr[j - 1], prev[j - 1])
            }
            val tmp = prev; prev = curr; curr = tmp
        }

        return prev[m]
    }

    private fun euclideanDist(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) {
            val d = a[i] - b[i]
            sum += d * d
        }
        return sqrt(sum)
    }

    // --- Silence trimming ---

    private fun trimSilence(audio: ShortArray, length: Int): ShortArray {
        // Compute RMS energy
        var totalEnergy = 0.0
        for (i in 0 until length) totalEnergy += audio[i].toDouble() * audio[i]
        val rms = sqrt(totalEnergy / length)
        val silenceThreshold = (rms * 0.3).toInt().coerceAtLeast(200)

        // Find start
        var start = 0
        val chunkSize = SAMPLE_RATE / 50 // 20ms chunks
        while (start + chunkSize < length) {
            var energy = 0L
            for (i in start until start + chunkSize) energy += abs(audio[i].toInt())
            if (energy / chunkSize > silenceThreshold) break
            start += chunkSize
        }

        // Find end
        var end = length
        while (end - chunkSize > start) {
            var energy = 0L
            for (i in end - chunkSize until end) energy += abs(audio[i].toInt())
            if (energy / chunkSize > silenceThreshold) break
            end -= chunkSize
        }

        if (end - start < FRAME_SIZE) return audio.copyOfRange(0, length)
        return audio.copyOfRange(start, end)
    }

    // --- File I/O ---

    private fun templateDir(): File = File(context.filesDir, "wake_templates")

    private fun saveFeatureFile(file: File, features: Array<FloatArray>) {
        FileOutputStream(file).use { fos ->
            val buf = ByteBuffer.allocate(8 + features.size * features[0].size * 4)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(features.size)
            buf.putInt(features[0].size)
            for (frame in features) {
                for (v in frame) buf.putFloat(v)
            }
            fos.write(buf.array())
        }
    }

    private fun loadFeatureFile(file: File): Array<FloatArray> {
        FileInputStream(file).use { fis ->
            val bytes = fis.readBytes()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val numFrames = buf.getInt()
            val numBands = buf.getInt()
            return Array(numFrames) { FloatArray(numBands) { buf.getFloat() } }
        }
    }
}
