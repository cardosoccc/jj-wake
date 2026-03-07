package com.jjwake

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.*

/**
 * Wake word detector using YAMNet (TFLite) embeddings + on-device trained classifier.
 *
 * Flow:
 * 1. Training: user records N samples, YAMNet extracts 1024-dim embeddings,
 *    a logistic regression classifier is trained on positive vs negative embeddings.
 * 2. Detection: continuously captures audio, extracts embeddings via YAMNet,
 *    runs classifier, fires callback when score exceeds threshold.
 */
class WakeWordDetector(private val context: Context) {

    companion object {
        private const val TAG = "WakeWordDetector"
        var DEBUG = false
        const val SAMPLE_RATE = 16000
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        // YAMNet processes 0.975 seconds of audio at 16kHz
        private const val YAMNET_INPUT_SAMPLES = 15600
        private const val EMBEDDING_DIM = 1024

        // Detection params
        private const val SLIDING_WINDOW_SEC = 2.0
        private const val COOLDOWN_MS = 5000L
        private const val SPEECH_ENERGY_THRESHOLD = 500.0
        private const val CHECK_INTERVAL_SAMPLES = SAMPLE_RATE / 4 // ~250ms

        // Classifier training params
        private const val LEARNING_RATE = 0.05f
        private const val TRAIN_EPOCHS = 300
        private const val REGULARIZATION = 0.001f

    }

    interface Listener {
        fun onWakeWordDetected()
        fun onListeningStarted()
        fun onListeningStopped()
    }

    var listener: Listener? = null
    var threshold: Float = SettingsManager.DEFAULT_THRESHOLD

    private var interpreter: Interpreter? = null
    private var audioRecord: AudioRecord? = null
    @Volatile private var isListening = false
    private var lastDetectionTime = 0L

    // Classifier: weights (1024) + bias (1)
    private var weights = FloatArray(EMBEDDING_DIM)
    private var bias = 0f
    private var isTrained = false

    // Training embeddings (kept in memory for retraining)
    private var positiveEmbeddings = mutableListOf<FloatArray>()
    private var negativeEmbeddings = mutableListOf<FloatArray>()

    // YAMNet output tensor indices (discovered at runtime)
    private var embeddingOutputIndex = -1

    // --- TFLite setup ---

    private fun ensureInterpreter() {
        if (interpreter != null) return
        val modelBuffer = loadModelFromAssets("yamnet.tflite")
        val options = Interpreter.Options().setNumThreads(2)
        interpreter = Interpreter(modelBuffer, options)
        // Resize dynamic input to 15600 samples (0.975s at 16kHz)
        interpreter!!.resizeInput(0, intArrayOf(YAMNET_INPUT_SAMPLES))
        interpreter!!.allocateTensors()
        discoverOutputTensors()
        if (DEBUG) Log.d(TAG, "YAMNet interpreter initialized, embedding output index=$embeddingOutputIndex")
    }

    private fun loadModelFromAssets(filename: String): MappedByteBuffer {
        val fd = context.assets.openFd(filename)
        val input = FileInputStream(fd.fileDescriptor)
        val channel = input.channel
        return channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
    }

    private fun discoverOutputTensors() {
        val interp = interpreter ?: return
        for (i in 0 until interp.outputTensorCount) {
            if (interp.getOutputTensor(i).shape().last() == EMBEDDING_DIM) {
                embeddingOutputIndex = i
            }
        }
        if (embeddingOutputIndex == -1) {
            embeddingOutputIndex = 1
        }
    }

    // --- Embedding extraction ---

    private fun extractEmbedding(audio: ShortArray, offset: Int = 0, length: Int = -1): FloatArray {
        ensureInterpreter()
        val interp = interpreter!!
        val len = if (length < 0) audio.size - offset else length

        // Prepare input as ByteBuffer
        val inputSize = interp.getInputTensor(0).numElements()
        val inputBuffer = ByteBuffer.allocateDirect(inputSize * 4).order(ByteOrder.nativeOrder())
        val copyLen = minOf(len, inputSize)
        for (i in 0 until copyLen) {
            inputBuffer.putFloat(audio[offset + i].toFloat() / 32768f)
        }
        for (i in copyLen until inputSize) {
            inputBuffer.putFloat(0f)
        }
        inputBuffer.rewind()

        // Only request the embedding output — skip others
        val embTensorSize = interp.getOutputTensor(embeddingOutputIndex).numBytes()
        val embBuffer = ByteBuffer.allocateDirect(embTensorSize).order(ByteOrder.nativeOrder())
        val outputs = mapOf(embeddingOutputIndex to embBuffer as Any)

        interp.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)

        // Read embedding from the output buffer (tensor shape is resolved after inference)
        embBuffer.rewind()
        val totalElements = interp.getOutputTensor(embeddingOutputIndex).numElements()
        val allValues = FloatArray(totalElements)
        embBuffer.asFloatBuffer().get(allValues)

        // If multiple frames, average across them
        val numFrames = totalElements / EMBEDDING_DIM
        if (numFrames <= 1) return allValues.copyOf(EMBEDDING_DIM)

        val avg = FloatArray(EMBEDDING_DIM)
        for (f in 0 until numFrames) {
            for (i in 0 until EMBEDDING_DIM) {
                avg[i] += allValues[f * EMBEDDING_DIM + i]
            }
        }
        for (i in avg.indices) avg[i] /= numFrames.toFloat()
        return avg
    }

    /**
     * Extract embedding from a potentially longer audio segment.
     * For audio longer than YAMNet's window, extract multiple overlapping embeddings and average.
     */
    private fun extractEmbeddingFromSegment(audio: ShortArray): FloatArray {
        if (audio.size <= YAMNET_INPUT_SAMPLES) {
            return extractEmbedding(audio)
        }

        val embeddings = mutableListOf<FloatArray>()
        val hop = YAMNET_INPUT_SAMPLES / 2
        var off = 0
        while (off + YAMNET_INPUT_SAMPLES <= audio.size) {
            embeddings.add(extractEmbedding(audio, off, YAMNET_INPUT_SAMPLES))
            off += hop
        }
        // Also process the tail if there's remaining audio
        if (off < audio.size && audio.size - off > YAMNET_INPUT_SAMPLES / 4) {
            embeddings.add(extractEmbedding(audio, audio.size - YAMNET_INPUT_SAMPLES))
        }

        if (embeddings.isEmpty()) return extractEmbedding(audio)

        // Average all embeddings
        val avg = FloatArray(EMBEDDING_DIM)
        for (emb in embeddings) {
            for (i in avg.indices) avg[i] += emb[i]
        }
        for (i in avg.indices) avg[i] /= embeddings.size.toFloat()
        return avg
    }

    // --- Public API ---

    fun loadTemplates() {
        ensureInterpreter()
        val dir = templateDir()
        if (!dir.exists()) return

        // Load positive embeddings
        positiveEmbeddings.clear()
        dir.listFiles { f -> f.name.startsWith("pos_") && f.name.endsWith(".emb") }
            ?.sorted()?.forEach { file ->
                try {
                    positiveEmbeddings.add(loadEmbeddingFile(file))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load embedding ${file.name}", e)
                }
            }

        // Load negative embeddings
        negativeEmbeddings.clear()
        dir.listFiles { f -> f.name.startsWith("neg_") && f.name.endsWith(".emb") }
            ?.sorted()?.forEach { file ->
                try {
                    negativeEmbeddings.add(loadEmbeddingFile(file))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load negative ${file.name}", e)
                }
            }

        // Load or train classifier
        val classifierFile = File(dir, "classifier.bin")
        if (classifierFile.exists()) {
            loadClassifier(classifierFile)
        } else if (positiveEmbeddings.isNotEmpty()) {
            trainClassifier()
        }

        if (DEBUG) Log.d(TAG, "Loaded ${positiveEmbeddings.size} positive, ${negativeEmbeddings.size} negative embeddings, trained=$isTrained")
    }

    fun startListening() {
        if (isListening) return
        if (!isTrained && positiveEmbeddings.isEmpty()) {
            Log.e(TAG, "No training data loaded, cannot start detection")
            return
        }
        // Reset cooldown to avoid re-triggering on stale audio after restart
        lastDetectionTime = System.currentTimeMillis()

        val bufSize = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING),
            SAMPLE_RATE * 2 * 3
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

    fun recordTrainingSample(durationMs: Long = 1500L): Int {
        ensureInterpreter()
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

        // Extract positive embedding from the wake word portion
        val trimmed = trimSilence(buffer, offset)
        val embedding = extractEmbeddingFromSegment(trimmed)
        positiveEmbeddings.add(embedding)

        // Extract negative embedding from the beginning (pre-speech noise)
        val silenceLen = findSpeechStart(buffer, offset)
        if (silenceLen >= YAMNET_INPUT_SAMPLES / 2) {
            val negEmb = extractEmbedding(buffer, 0, minOf(silenceLen, YAMNET_INPUT_SAMPLES))
            negativeEmbeddings.add(negEmb)
            val dir = templateDir()
            dir.mkdirs()
            val negCount = dir.listFiles { f -> f.name.startsWith("neg_") }?.size ?: 0
            saveEmbeddingFile(File(dir, "neg_$negCount.emb"), negEmb)
        }

        // Save positive embedding
        val dir = templateDir()
        dir.mkdirs()
        val posCount = dir.listFiles { f -> f.name.startsWith("pos_") }?.size ?: 0
        saveEmbeddingFile(File(dir, "pos_$posCount.emb"), embedding)

        // Train classifier with available data
        trainClassifier()

        if (DEBUG) Log.d(TAG, "Saved training sample $posCount (${trimmed.size} samples)")
        return posCount
    }

    fun recordBackgroundSample(durationMs: Long = 1500L): Int {
        ensureInterpreter()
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

        val embedding = extractEmbeddingFromSegment(buffer)
        negativeEmbeddings.add(embedding)

        val dir = templateDir()
        dir.mkdirs()
        val negCount = dir.listFiles { f -> f.name.startsWith("neg_") }?.size ?: 0
        saveEmbeddingFile(File(dir, "neg_$negCount.emb"), embedding)

        // Retrain if we have positives too
        if (positiveEmbeddings.isNotEmpty()) {
            trainClassifier()
        }

        if (DEBUG) Log.d(TAG, "Saved background sample $negCount")
        return negCount
    }

    fun getBackgroundSampleCount(): Int {
        val dir = templateDir()
        return dir.listFiles { f -> f.name.startsWith("neg_") && f.name.endsWith(".emb") }?.size ?: 0
    }

    fun clearTrainingData() {
        val dir = templateDir()
        dir.listFiles()?.forEach { it.delete() }
        positiveEmbeddings.clear()
        negativeEmbeddings.clear()
        weights = FloatArray(EMBEDDING_DIM)
        bias = 0f
        isTrained = false
    }

    fun getTrainingSampleCount(): Int {
        val dir = templateDir()
        return dir.listFiles { f -> f.name.startsWith("pos_") && f.name.endsWith(".emb") }?.size ?: 0
    }

    // --- Classifier training (logistic regression with SGD) ---

    private fun trainClassifier() {
        if (positiveEmbeddings.isEmpty()) return

        // Ensure we have negative examples
        ensureNegatives()

        val w = FloatArray(EMBEDDING_DIM)
        var b = -1f // start with slight negative bias

        for (epoch in 0 until TRAIN_EPOCHS) {
            // Shuffle order each epoch by alternating pos/neg
            for (emb in positiveEmbeddings) {
                val z = dot(w, emb) + b
                val pred = sigmoid(z)
                val error = 1f - pred
                for (i in w.indices) {
                    w[i] += LEARNING_RATE * (error * emb[i] - REGULARIZATION * w[i])
                }
                b += LEARNING_RATE * error
            }
            for (emb in negativeEmbeddings) {
                val z = dot(w, emb) + b
                val pred = sigmoid(z)
                val error = 0f - pred
                for (i in w.indices) {
                    w[i] += LEARNING_RATE * (error * emb[i] - REGULARIZATION * w[i])
                }
                b += LEARNING_RATE * error
            }
        }

        weights = w
        bias = b
        isTrained = true

        // Verify training quality
        val posScores = positiveEmbeddings.map { sigmoid(dot(w, it) + b) }
        val negScores = negativeEmbeddings.map { sigmoid(dot(w, it) + b) }
        if (DEBUG) Log.d(TAG, "Classifier trained: pos scores=${posScores.map { "%.3f".format(it) }}, " +
                "neg scores=${negScores.map { "%.3f".format(it) }}")

        saveClassifier(File(templateDir(), "classifier.bin"))
    }

    /**
     * Ensure we have enough negative examples for training.
     * Uses silence/noise audio to generate synthetic negatives if needed.
     */
    private fun ensureNegatives() {
        val needed = positiveEmbeddings.size - negativeEmbeddings.size
        if (needed <= 0) return

        // Generate negatives from low-energy noise (in memory only)
        for (i in 0 until needed) {
            val noise = ShortArray(YAMNET_INPUT_SAMPLES) {
                (Math.random() * 600 - 300).toInt().toShort()
            }
            negativeEmbeddings.add(extractEmbedding(noise))
        }
    }

    // --- Detection loop ---

    private fun detectionLoop() {
        val windowSamples = (SLIDING_WINDOW_SEC * SAMPLE_RATE).toInt()
        val ringBuffer = ShortArray(windowSamples)
        var ringPos = 0
        val readBuf = ShortArray(1024)

        var consecutiveHits = 0

        while (isListening) {
            val read = audioRecord?.read(readBuf, 0, readBuf.size) ?: -1
            if (read <= 0) continue

            for (i in 0 until read) {
                ringBuffer[ringPos % windowSamples] = readBuf[i]
                ringPos++
            }

            // Check every ~250ms
            if (ringPos % CHECK_INTERVAL_SAMPLES < readBuf.size) {
                val now = System.currentTimeMillis()
                if (now - lastDetectionTime < COOLDOWN_MS) continue

                val linearBuf = linearize(ringBuffer, ringPos, windowSamples)
                val rms = computeRms(linearBuf)

                if (rms < SPEECH_ENERGY_THRESHOLD) continue

                try {
                    // Trim silence like training does, then extract embedding
                    val trimmed = trimSilence(linearBuf, linearBuf.size)
                    if (trimmed.size < YAMNET_INPUT_SAMPLES / 4) continue

                    val embedding = extractEmbeddingFromSegment(trimmed)

                    val score = if (isTrained) {
                        sigmoid(dot(weights, embedding) + bias)
                    } else {
                        // Fallback before classifier is trained: relative cosine similarity
                        val posSim = cosineSimilarityToPositives(embedding)
                        val negSim = cosineSimilarityToNegatives(embedding)
                        sigmoid((posSim - negSim) * 10f)
                    }

                    if (DEBUG) Log.d(TAG, "Detection: score=%.4f thresh=%.2f rms=%.0f hits=%d".format(
                        score, threshold, rms, consecutiveHits))

                    if (score > threshold) {
                        consecutiveHits++
                        if (consecutiveHits >= 2) {
                            Log.i(TAG, "Wake word detected! score=%.4f".format(score))
                            lastDetectionTime = now
                            consecutiveHits = 0
                            listener?.onWakeWordDetected()
                        }
                    } else {
                        consecutiveHits = 0
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in detection", e)
                }
            }
        }
    }

    private fun cosineSimilarityToPositives(embedding: FloatArray): Float {
        if (positiveEmbeddings.isEmpty()) return 0f
        var maxSim = -1f
        for (pos in positiveEmbeddings) {
            val sim = cosineSimilarity(embedding, pos)
            maxSim = maxOf(maxSim, sim)
        }
        // Map cosine similarity [-1, 1] to [0, 1]
        return (maxSim + 1f) / 2f
    }

    private fun cosineSimilarityToNegatives(embedding: FloatArray): Float {
        if (negativeEmbeddings.isEmpty()) return 0f
        var maxSim = -1f
        for (neg in negativeEmbeddings) {
            maxSim = maxOf(maxSim, cosineSimilarity(embedding, neg))
        }
        return maxSim
    }

    // --- Math helpers ---

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    private fun sigmoid(x: Float): Float = 1f / (1f + exp(-x.coerceIn(-20f, 20f)))

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 0f) dot / denom else 0f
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

    // --- Silence trimming ---

    private fun trimSilence(audio: ShortArray, length: Int): ShortArray {
        var totalEnergy = 0.0
        for (i in 0 until length) totalEnergy += audio[i].toDouble() * audio[i]
        val rms = sqrt(totalEnergy / length)
        val silenceThreshold = (rms * 0.3).toInt().coerceAtLeast(200)

        val chunkSize = SAMPLE_RATE / 50 // 20ms chunks

        var start = 0
        while (start + chunkSize < length) {
            var energy = 0L
            for (i in start until start + chunkSize) energy += abs(audio[i].toInt())
            if (energy / chunkSize > silenceThreshold) break
            start += chunkSize
        }

        var end = length
        while (end - chunkSize > start) {
            var energy = 0L
            for (i in end - chunkSize until end) energy += abs(audio[i].toInt())
            if (energy / chunkSize > silenceThreshold) break
            end -= chunkSize
        }

        if (end - start < YAMNET_INPUT_SAMPLES / 4) return audio.copyOfRange(0, length)
        return audio.copyOfRange(start, end)
    }

    private fun findSpeechStart(audio: ShortArray, length: Int): Int {
        val chunkSize = SAMPLE_RATE / 50
        var totalEnergy = 0.0
        for (i in 0 until length) totalEnergy += audio[i].toDouble() * audio[i]
        val rms = sqrt(totalEnergy / length)
        val silenceThreshold = (rms * 0.3).toInt().coerceAtLeast(200)

        var pos = 0
        while (pos + chunkSize < length) {
            var energy = 0L
            for (i in pos until pos + chunkSize) energy += abs(audio[i].toInt())
            if (energy / chunkSize > silenceThreshold) return pos
            pos += chunkSize
        }
        return length
    }

    // --- File I/O ---

    private fun templateDir(): File = File(context.filesDir, "wake_templates")

    private fun saveEmbeddingFile(file: File, embedding: FloatArray) {
        FileOutputStream(file).use { fos ->
            val buf = ByteBuffer.allocate(4 + embedding.size * 4)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(embedding.size)
            for (v in embedding) buf.putFloat(v)
            fos.write(buf.array())
        }
    }

    private fun loadEmbeddingFile(file: File): FloatArray {
        FileInputStream(file).use { fis ->
            val bytes = fis.readBytes()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val dim = buf.getInt()
            return FloatArray(dim) { buf.getFloat() }
        }
    }

    private fun saveClassifier(file: File) {
        FileOutputStream(file).use { fos ->
            val buf = ByteBuffer.allocate(4 + weights.size * 4 + 4)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(weights.size)
            for (v in weights) buf.putFloat(v)
            buf.putFloat(bias)
            fos.write(buf.array())
        }
    }

    private fun loadClassifier(file: File) {
        FileInputStream(file).use { fis ->
            val bytes = fis.readBytes()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val dim = buf.getInt()
            weights = FloatArray(dim) { buf.getFloat() }
            bias = buf.getFloat()
            isTrained = true
        }
    }
}
