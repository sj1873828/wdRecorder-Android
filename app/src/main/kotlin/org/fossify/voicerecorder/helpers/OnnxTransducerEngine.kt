package org.fossify.voicerecorder.helpers

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object OnnxTransducerEngine {

    private const val SAMPLE_RATE = 16000
    private const val N_FFT = 512
    private const val WIN_LENGTH = 400
    private const val HOP_LENGTH = 160
    private const val PREEMPH = 0.97f
    private const val DEFAULT_CHUNK_SEC = 45

    fun transcribe(
        modelDir: File,
        pcm16k: FloatArray,
        fastMode: Boolean,
        segmentMinutes: Int,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int) -> Unit
    ): String {
        if (!modelDir.exists() || !modelDir.isDirectory) {
            throw IOException("ONNX model directory missing: ${modelDir.name}")
        }
        if (pcm16k.isEmpty()) return ""

        val files = modelDir.listFiles().orEmpty().filter { it.isFile }
        val encoderFile = files.firstOrNull { it.name.equals("encoder-int8.onnx", ignoreCase = true) }
            ?: files.firstOrNull {
                val n = it.name.lowercase(Locale.ROOT)
                n.startsWith("encoder") && n.endsWith(".onnx")
            }
            ?: throw IOException("Missing encoder-int8.onnx in ${modelDir.name}")

        val decoderFile = files.firstOrNull { it.name.equals("decoder-joint-int8.onnx", ignoreCase = true) }
            ?: files.firstOrNull {
                val n = it.name.lowercase(Locale.ROOT)
                n.startsWith("decoder") && n.endsWith(".onnx")
            }
            ?: throw IOException("Missing decoder-joint-int8.onnx in ${modelDir.name}")

        val vocabFile = files.firstOrNull { it.name.equals("vocab.txt", ignoreCase = true) }
            ?: files.firstOrNull { it.name.equals("tokens.txt", ignoreCase = true) }
            ?: files.firstOrNull { it.name.lowercase(Locale.ROOT).endsWith(".txt") }
            ?: throw IOException("Missing vocab.txt or tokens.txt in ${modelDir.name}")

        val preprocessorFile = files.firstOrNull {
            val n = it.name.lowercase(Locale.ROOT)
            n.endsWith(".onnx") && (n.startsWith("nemo") || n.startsWith("preprocessor") || n.startsWith("feature"))
        }

        val configJson = files.firstOrNull { it.name.equals("config.json", ignoreCase = true) }
            ?.let { runCatching { JSONObject(it.readText(Charsets.UTF_8)) }.getOrNull() }

        val vocab = loadVocabulary(vocabFile)
        if (vocab.tokens.isEmpty()) {
            throw IOException("Empty vocabulary in ${vocabFile.name}")
        }
        val durations = loadDurations(configJson)

        val env = OrtEnvironment.getEnvironment()
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val threads = if (fastMode) cores.coerceAtMost(6) else (cores / 2).coerceIn(2, 4)

        val sessionOpts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }

        var preprocSession: OrtSession? = null
        var encoderSession: OrtSession? = null
        var decoderSession: OrtSession? = null

        try {
            if (preprocessorFile != null) {
                preprocSession = env.createSession(preprocessorFile.absolutePath, sessionOpts)
            }
            encoderSession = env.createSession(encoderFile.absolutePath, sessionOpts)
            decoderSession = env.createSession(decoderFile.absolutePath, sessionOpts)

            val melBins = resolveMelBins(encoderSession, configJson)
            val chunkSamples = if (segmentMinutes > 0) {
                minOf(segmentMinutes * 60, 120) * SAMPLE_RATE
            } else {
                DEFAULT_CHUNK_SEC * SAMPLE_RATE
            }
            val totalChunks = ((pcm16k.size + chunkSamples - 1) / chunkSamples).coerceAtLeast(1)

            val sb = StringBuilder()
            for (chunkIdx in 0 until totalChunks) {
                if (isCancelled()) throw IOException("Cancelled")
                val start = chunkIdx * chunkSamples
                val end = (start + chunkSamples).coerceAtMost(pcm16k.size)
                val slice = if (start == 0 && end == pcm16k.size) pcm16k else pcm16k.copyOfRange(start, end)
                if (slice.size < SAMPLE_RATE / 10) continue

                val text = decodeChunk(
                    env = env,
                    preprocSession = preprocSession,
                    encoderSession = encoderSession,
                    decoderSession = decoderSession,
                    pcmChunk = slice,
                    melBins = melBins,
                    vocab = vocab,
                    durations = durations,
                    isCancelled = isCancelled
                )

                if (text.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(text.trim())
                }
                val pct = (15 + (((chunkIdx + 1) * 85) / totalChunks)).coerceIn(15, 100)
                onProgress(pct)
            }
            return sb.toString().replace(Regex("\\s+"), " ").trim()
        } finally {
            runCatching { preprocSession?.close() }
            runCatching { encoderSession?.close() }
            runCatching { decoderSession?.close() }
            runCatching { sessionOpts.close() }
        }
    }

    private data class VocabData(
        val tokens: Array<String>,
        val blankId: Int
    )

    private fun loadVocabulary(vocabFile: File): VocabData {
        val indexed = HashMap<Int, String>()
        val sequential = ArrayList<String>()
        var explicitBlank = -1

        vocabFile.readLines(Charsets.UTF_8).forEach { rawLine ->
            val line = rawLine.trimEnd('\r', '\n')
            if (line.isBlank()) return@forEach

            // Support formats: "<token> <id>", "<id> <token>", "<id>\t<token>", or single "<token>" per line
            val tabParts = line.split('\t')
            val parsedPair: Pair<Int, String>? = when {
                tabParts.size == 2 -> {
                    val leftId = tabParts[0].trim().toIntOrNull()
                    val rightId = tabParts[1].trim().toIntOrNull()
                    when {
                        leftId != null -> leftId to tabParts[1]
                        rightId != null -> rightId to tabParts[0]
                        else -> null
                    }
                }
                else -> {
                    val lastSpace = line.lastIndexOf(' ')
                    val maybeRightId = if (lastSpace > 0) line.substring(lastSpace + 1).trim().toIntOrNull() else null
                    val firstSpace = line.indexOf(' ')
                    val maybeLeftId = if (firstSpace > 0) line.substring(0, firstSpace).trim().toIntOrNull() else null
                    when {
                        maybeRightId != null -> maybeRightId to line.substring(0, lastSpace)
                        maybeLeftId != null -> maybeLeftId to line.substring(firstSpace + 1)
                        else -> null
                    }
                }
            }

            if (parsedPair != null) {
                indexed[parsedPair.first] = parsedPair.second
                if (parsedPair.second == "<blk>" || parsedPair.second == "<blank>") {
                    explicitBlank = parsedPair.first
                }
            } else {
                val idx = sequential.size
                sequential.add(line)
                if (line == "<blk>" || line == "<blank>") {
                    explicitBlank = idx
                }
            }
        }

        val tokens = if (indexed.isNotEmpty()) {
            val maxId = indexed.keys.maxOrNull() ?: 0
            Array(maxId + 1) { id -> indexed[id] ?: "" }
        } else {
            sequential.toTypedArray()
        }

        val blankId = if (explicitBlank in tokens.indices) {
            explicitBlank
        } else {
            (tokens.size - 1).coerceAtLeast(0)
        }
        return VocabData(tokens, blankId)
    }

    private fun loadDurations(configJson: JSONObject?): IntArray {
        val arr = configJson?.optJSONArray("durations")
            ?: configJson?.optJSONObject("decoding")?.optJSONArray("durations")
        if (arr != null && arr.length() > 0) {
            return IntArray(arr.length()) { arr.optInt(it, it) }
        }
        return intArrayOf(0, 1, 2, 3, 4)
    }

    private fun resolveMelBins(encoderSession: OrtSession, configJson: JSONObject?): Int {
        val cfgBins = configJson?.optInt("features_size", 0)?.takeIf { it > 0 }
            ?: configJson?.optInt("n_mels", 0)?.takeIf { it > 0 }
        if (cfgBins != null) return cfgBins

        for ((_, node) in encoderSession.inputInfo) {
            val ti = node.info as? TensorInfo ?: continue
            if (ti.type == OnnxJavaType.FLOAT && ti.shape.size == 3 && ti.shape[1] > 0) {
                return ti.shape[1].toInt()
            }
        }
        return 128
    }

    private fun decodeChunk(
        env: OrtEnvironment,
        preprocSession: OrtSession?,
        encoderSession: OrtSession,
        decoderSession: OrtSession,
        pcmChunk: FloatArray,
        melBins: Int,
        vocab: VocabData,
        durations: IntArray,
        isCancelled: () -> Boolean
    ): String {
        val encInputs = LinkedHashMap<String, OnnxTensor>()
        val featOutput = if (preprocSession != null) {
            runPreprocessor(env, preprocSession, pcmChunk)
        } else {
            computeNemoLogMelFeatures(pcmChunk, melBins)
        }

        val (featuresFlat, actualMelBins, numFrames) = featOutput
        var encResult: OrtSession.Result? = null

        try {
            // Prepare encoder inputs dynamically
            for ((name, node) in encoderSession.inputInfo) {
                val ti = node.info as? TensorInfo ?: continue
                if (ti.type == OnnxJavaType.FLOAT) {
                    val shape = if (ti.shape.size == 3 && ti.shape[2] == actualMelBins.toLong()) {
                        // [B, T, M] layout -> transpose
                        val transposed = FloatArray(featuresFlat.size)
                        for (m in 0 until actualMelBins) {
                            for (t in 0 until numFrames) {
                                transposed[t * actualMelBins + m] = featuresFlat[m * numFrames + t]
                            }
                        }
                        encInputs[name] = OnnxTensor.createTensor(
                            env, FloatBuffer.wrap(transposed), longArrayOf(1L, numFrames.toLong(), actualMelBins.toLong())
                        )
                        continue
                    } else {
                        longArrayOf(1L, actualMelBins.toLong(), numFrames.toLong())
                    }
                    encInputs[name] = OnnxTensor.createTensor(env, FloatBuffer.wrap(featuresFlat), shape)
                } else if (ti.type == OnnxJavaType.INT64) {
                    encInputs[name] = OnnxTensor.createTensor(
                        env, LongBuffer.wrap(longArrayOf(numFrames.toLong())), longArrayOf(1L)
                    )
                } else if (ti.type == OnnxJavaType.INT32) {
                    encInputs[name] = OnnxTensor.createTensor(
                        env, IntBuffer.wrap(intArrayOf(numFrames)), longArrayOf(1L)
                    )
                }
            }

            encResult = encoderSession.run(encInputs)
            val encOutTensor = encResult[0] as OnnxTensor
            val encShape = encOutTensor.info.shape
            val encFloatBuf = encOutTensor.floatBuffer
            val encFloatArray = FloatArray(encFloatBuf.remaining()).also { encFloatBuf.get(it) }

            val encLen = if (encResult.size() > 1) {
                val lenTensor = encResult[1] as OnnxTensor
                when (lenTensor.info.type) {
                    OnnxJavaType.INT64 -> lenTensor.longBuffer.get(0).toInt()
                    OnnxJavaType.INT32 -> lenTensor.intBuffer.get(0)
                    else -> encShape.last().toInt()
                }
            } else {
                encShape.last().toInt()
            }

            // Determine encoder output axis order: standard NeMo is [1, D, T]
            val decoderEncShape = decoderSession.inputInfo.entries
                .firstOrNull { (k, v) ->
                    val ti = v.info as? TensorInfo
                    ti?.type == OnnxJavaType.FLOAT && (k.contains("enc", true) || ti.shape.size == 3)
                }?.value?.info?.let { (it as? TensorInfo)?.shape }

            val isChannelFirst = if (encShape.size == 3) {
                val d1 = encShape[1].toInt()
                val d2 = encShape[2].toInt()
                when {
                    decoderEncShape != null && decoderEncShape.size == 3 && decoderEncShape[1] > 0 ->
                        d1.toLong() == decoderEncShape[1]
                    decoderEncShape != null && decoderEncShape.size == 3 && decoderEncShape[2] > 0 ->
                        d2.toLong() != decoderEncShape[2]
                    else -> d1 > d2 || d2 >= encLen
                }
            } else {
                true
            }

            val encDim = if (encShape.size == 3) {
                if (isChannelFirst) encShape[1].toInt() else encShape[2].toInt()
            } else {
                encShape.last().toInt()
            }
            val totalEncFrames = if (encShape.size == 3) {
                (if (isChannelFirst) encShape[2].toInt() else encShape[1].toInt()).coerceAtMost(encLen)
            } else {
                1
            }

            return runDecoderLoop(
                env = env,
                decoderSession = decoderSession,
                encData = encFloatArray,
                encDim = encDim,
                totalFrames = totalEncFrames,
                isChannelFirst = isChannelFirst,
                vocab = vocab,
                durations = durations,
                isCancelled = isCancelled
            )
        } finally {
            encInputs.values.forEach { runCatching { it.close() } }
            runCatching { encResult?.close() }
        }
    }

    private fun runPreprocessor(
        env: OrtEnvironment,
        preprocSession: OrtSession,
        pcm: FloatArray
    ): Triple<FloatArray, Int, Int> {
        val inputs = LinkedHashMap<String, OnnxTensor>()
        var res: OrtSession.Result? = null
        try {
            for ((name, node) in preprocSession.inputInfo) {
                val ti = node.info as? TensorInfo ?: continue
                when (ti.type) {
                    OnnxJavaType.FLOAT -> inputs[name] = OnnxTensor.createTensor(
                        env, FloatBuffer.wrap(pcm), longArrayOf(1L, pcm.size.toLong())
                    )
                    OnnxJavaType.INT64 -> inputs[name] = OnnxTensor.createTensor(
                        env, LongBuffer.wrap(longArrayOf(pcm.size.toLong())), longArrayOf(1L)
                    )
                    OnnxJavaType.INT32 -> inputs[name] = OnnxTensor.createTensor(
                        env, IntBuffer.wrap(intArrayOf(pcm.size)), longArrayOf(1L)
                    )
                    else -> {}
                }
            }
            res = preprocSession.run(inputs)
            val featTensor = res[0] as OnnxTensor
            val shape = featTensor.info.shape
            val melBins = shape[1].toInt()
            val numFrames = shape[2].toInt()
            val fb = featTensor.floatBuffer
            val arr = FloatArray(fb.remaining()).also { fb.get(it) }
            return Triple(arr, melBins, numFrames)
        } finally {
            inputs.values.forEach { runCatching { it.close() } }
            runCatching { res?.close() }
        }
    }

    private fun runDecoderLoop(
        env: OrtEnvironment,
        decoderSession: OrtSession,
        encData: FloatArray,
        encDim: Int,
        totalFrames: Int,
        isChannelFirst: Boolean,
        vocab: VocabData,
        durations: IntArray,
        isCancelled: () -> Boolean
    ): String {
        val inputInfos = decoderSession.inputInfo
        val encInputName = inputInfos.keys.firstOrNull { it.contains("enc", true) }
            ?: inputInfos.entries.first { (it.value.info as TensorInfo).type == OnnxJavaType.FLOAT }.key
        val encInputShape = (inputInfos[encInputName]!!.info as TensorInfo).shape
        val decoderExpectsChannelFirst = encInputShape.size != 3 || encInputShape[2] == 1L

        val targetsName = inputInfos.keys.firstOrNull {
            val l = it.lowercase(Locale.ROOT)
            l == "targets" || l.contains("target") && !l.contains("len")
        }
        val targetLenName = inputInfos.keys.firstOrNull {
            val l = it.lowercase(Locale.ROOT)
            l.contains("target_len") || l.contains("targets_len")
        }

        val targetsType = targetsName?.let { (inputInfos[it]!!.info as TensorInfo).type } ?: OnnxJavaType.INT32
        val targetLenType = targetLenName?.let { (inputInfos[it]!!.info as TensorInfo).type } ?: OnnxJavaType.INT32

        val stateSpecs = inputInfos.entries
            .filter { it.key != encInputName && it.key != targetsName && it.key != targetLenName }
            .mapNotNull { (name, node) ->
                val ti = node.info as? TensorInfo ?: return@mapNotNull null
                val resolvedShape = LongArray(ti.shape.size) { idx ->
                    if (ti.shape[idx] > 0L) ti.shape[idx] else 1L
                }
                val elemCount = resolvedShape.fold(1L) { acc, v -> acc * v }.toInt()
                Triple(name, resolvedShape, FloatArray(elemCount))
            }

        var currentStates = stateSpecs.map { it.third }.toTypedArray()
        var lastToken = vocab.blankId
        val emittedIds = ArrayList<Int>()
        val encSlice = FloatArray(encDim)
        val encSliceShape = if (decoderExpectsChannelFirst) {
            longArrayOf(1L, encDim.toLong(), 1L)
        } else {
            longArrayOf(1L, 1L, encDim.toLong())
        }

        var t = 0
        var emittedAtStep = 0
        val maxSymbolsPerStep = 8

        while (t < totalFrames) {
            if (isCancelled()) throw IOException("Cancelled")

            if (isChannelFirst) {
                for (d in 0 until encDim) {
                    encSlice[d] = encData[d * totalFrames + t]
                }
            } else {
                System.arraycopy(encData, t * encDim, encSlice, 0, encDim)
            }

            val decInputs = LinkedHashMap<String, OnnxTensor>()
            var decResult: OrtSession.Result? = null
            try {
                decInputs[encInputName] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(encSlice), encSliceShape
                )

                if (targetsName != null) {
                    decInputs[targetsName] = if (targetsType == OnnxJavaType.INT64) {
                        OnnxTensor.createTensor(
                            env, LongBuffer.wrap(longArrayOf(lastToken.toLong())), longArrayOf(1L, 1L)
                        )
                    } else {
                        OnnxTensor.createTensor(
                            env, IntBuffer.wrap(intArrayOf(lastToken)), longArrayOf(1L, 1L)
                        )
                    }
                }

                if (targetLenName != null) {
                    decInputs[targetLenName] = if (targetLenType == OnnxJavaType.INT64) {
                        OnnxTensor.createTensor(
                            env, LongBuffer.wrap(longArrayOf(1L)), longArrayOf(1L)
                        )
                    } else {
                        OnnxTensor.createTensor(
                            env, IntBuffer.wrap(intArrayOf(1)), longArrayOf(1L)
                        )
                    }
                }

                stateSpecs.forEachIndexed { idx, spec ->
                    decInputs[spec.first] = OnnxTensor.createTensor(
                        env, FloatBuffer.wrap(currentStates[idx]), spec.second
                    )
                }

                decResult = decoderSession.run(decInputs)
                val logitsTensor = decResult[0] as OnnxTensor
                val lb = logitsTensor.floatBuffer
                val logits = FloatArray(lb.remaining()).also { lb.get(it) }

                val vocabSize = vocab.tokens.size
                val isTdt = logits.size > vocabSize
                val tokenScoreCount = minOf(vocabSize, logits.size)

                var bestToken = 0
                var bestScore = Float.NEGATIVE_INFINITY
                for (k in 0 until tokenScoreCount) {
                    if (logits[k] > bestScore) {
                        bestScore = logits[k]
                        bestToken = k
                    }
                }

                val durationStep = if (isTdt) {
                    var bestDurIdx = 0
                    var bestDurScore = Float.NEGATIVE_INFINITY
                    val numDur = logits.size - vocabSize
                    for (d in 0 until numDur) {
                        val v = logits[vocabSize + d]
                        if (v > bestDurScore) {
                            bestDurScore = v
                            bestDurIdx = d
                        }
                    }
                    durations.getOrElse(bestDurIdx) { bestDurIdx }
                } else {
                    1
                }

                if (bestToken != vocab.blankId) {
                    emittedIds.add(bestToken)
                    lastToken = bestToken

                    // Update hidden states from decoder outputs matching float state tensors
                    val outFloatTensors = ArrayList<FloatArray>()
                    for (oIdx in 1 until decResult.size()) {
                        val ot = decResult[oIdx] as? OnnxTensor ?: continue
                        if (ot.info.type == OnnxJavaType.FLOAT) {
                            val fb = ot.floatBuffer
                            outFloatTensors.add(FloatArray(fb.remaining()).also { fb.get(it) })
                        }
                    }
                    if (outFloatTensors.size >= currentStates.size) {
                        val nextStates = Array(currentStates.size) { idx ->
                            val candidate = outFloatTensors[idx]
                            if (candidate.size == currentStates[idx].size) candidate else currentStates[idx]
                        }
                        currentStates = nextStates
                    }

                    if (isTdt) {
                        t += durationStep.coerceAtLeast(0)
                        if (durationStep <= 0) {
                            emittedAtStep++
                            if (emittedAtStep >= maxSymbolsPerStep) {
                                t++
                                emittedAtStep = 0
                            }
                        } else {
                            emittedAtStep = 0
                        }
                    } else {
                        emittedAtStep++
                        if (emittedAtStep >= maxSymbolsPerStep) {
                            t++
                            emittedAtStep = 0
                        }
                    }
                } else {
                    t += if (isTdt) durationStep.coerceAtLeast(1) else 1
                    emittedAtStep = 0
                }
            } finally {
                decInputs.values.forEach { runCatching { it.close() } }
                runCatching { decResult?.close() }
            }
        }

        val decoded = StringBuilder()
        for (id in emittedIds) {
            if (id in vocab.tokens.indices && id != vocab.blankId) {
                val tok = vocab.tokens[id]
                if (!tok.startsWith("<|") && tok != "<unk>" && tok != "<s>" && tok != "</s>") {
                    decoded.append(tok.replace('\u2581', ' '))
                }
            }
        }
        return decoded.toString().replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Computes NeMo-compatible Log-Mel Spectrogram [nMels, numFrames] with per-feature normalization.
     */
    private fun computeNemoLogMelFeatures(pcm: FloatArray, nMels: Int): Triple<FloatArray, Int, Int> {
        val preemph = FloatArray(pcm.size)
        preemph[0] = pcm[0]
        for (i in 1 until pcm.size) {
            preemph[i] = pcm[i] - PREEMPH * pcm[i - 1]
        }

        // Center padding by nFft / 2
        val pad = N_FFT / 2
        val padded = FloatArray(preemph.size + 2 * pad)
        System.arraycopy(preemph, 0, padded, pad, preemph.size)

        val numFrames = ((padded.size - N_FFT) / HOP_LENGTH + 1).coerceAtLeast(1)
        val hann = FloatArray(WIN_LENGTH) { idx ->
            (0.5 - 0.5 * cos(2.0 * PI * idx / WIN_LENGTH)).toFloat()
        }
        val windowOffset = (N_FFT - WIN_LENGTH) / 2

        val numBins = N_FFT / 2 + 1
        val melFilters = buildSlaneyMelFilterbank(nMels, N_FFT, SAMPLE_RATE)

        val re = FloatArray(N_FFT)
        val im = FloatArray(N_FFT)
        val power = FloatArray(numBins)

        val features = FloatArray(nMels * numFrames)
        val fft = Radix2Fft(N_FFT)
        val epsLog = 5.9604645e-8f

        for (t in 0 until numFrames) {
            val frameStart = t * HOP_LENGTH
            re.fill(0f)
            im.fill(0f)
            for (k in 0 until WIN_LENGTH) {
                re[windowOffset + k] = padded[frameStart + k] * hann[k]
            }

            fft.transform(re, im)
            for (b in 0 until numBins) {
                power[b] = re[b] * re[b] + im[b] * im[b]
            }

            for (m in 0 until nMels) {
                val filterRow = melFilters[m]
                var energy = 0f
                for (b in 0 until numBins) {
                    energy += filterRow[b] * power[b]
                }
                features[m * numFrames + t] = ln((energy + epsLog).toDouble()).toFloat()
            }
        }

        // Per-feature mean/std normalization (NeMo normalize="per_feature")
        if (numFrames > 1) {
            for (m in 0 until nMels) {
                val rowStart = m * numFrames
                var sum = 0.0
                for (t in 0 until numFrames) {
                    sum += features[rowStart + t]
                }
                val mean = (sum / numFrames).toFloat()
                var varSum = 0.0
                for (t in 0 until numFrames) {
                    val d = features[rowStart + t] - mean
                    varSum += (d * d).toDouble()
                }
                val std = sqrt(varSum / (numFrames - 1).coerceAtLeast(1)).toFloat() + 1e-5f
                for (t in 0 until numFrames) {
                    features[rowStart + t] = (features[rowStart + t] - mean) / std
                }
            }
        }

        return Triple(features, nMels, numFrames)
    }

    private fun hzToMelSlaney(hz: Double): Double {
        val fSp = 200.0 / 3.0
        var mel = hz / fSp
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        if (hz >= minLogHz) {
            mel = minLogMel + ln(hz / minLogHz) / logStep
        }
        return mel
    }

    private fun melToHzSlaney(mel: Double): Double {
        val fSp = 200.0 / 3.0
        var freq = fSp * mel
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        if (mel >= minLogMel) {
            freq = minLogHz * kotlin.math.exp(logStep * (mel - minLogMel))
        }
        return freq
    }

    private fun buildSlaneyMelFilterbank(nMels: Int, nFft: Int, sampleRate: Int): Array<FloatArray> {
        val numBins = nFft / 2 + 1
        val minMel = hzToMelSlaney(0.0)
        val maxMel = hzToMelSlaney(sampleRate / 2.0)

        val melPoints = DoubleArray(nMels + 2) { i ->
            minMel + (maxMel - minMel) * i / (nMels + 1)
        }
        val hzPoints = DoubleArray(nMels + 2) { i -> melToHzSlaney(melPoints[i]) }
        val fftFreqs = DoubleArray(numBins) { b -> b.toDouble() * sampleRate / nFft }

        return Array(nMels) { m ->
            val fLeft = hzPoints[m]
            val fCenter = hzPoints[m + 1]
            val fRight = hzPoints[m + 2]
            val enorm = 2.0 / (fRight - fLeft).coerceAtLeast(1e-9)
            FloatArray(numBins) { b ->
                val f = fftFreqs[b]
                val w = when {
                    f >= fLeft && f <= fCenter -> (f - fLeft) / (fCenter - fLeft).coerceAtLeast(1e-9)
                    f > fCenter && f <= fRight -> (fRight - f) / (fRight - fCenter).coerceAtLeast(1e-9)
                    else -> 0.0
                }
                (w * enorm).toFloat()
            }
        }
    }

    private class Radix2Fft(private val n: Int) {
        private val bitRev = IntArray(n)
        private val cosTable = FloatArray(n / 2)
        private val sinTable = FloatArray(n / 2)

        init {
            val bits = Integer.numberOfTrailingZeros(n)
            for (i in 0 until n) {
                bitRev[i] = Integer.reverse(i) ushr (32 - bits)
            }
            for (i in 0 until n / 2) {
                val angle = -2.0 * PI * i / n
                cosTable[i] = cos(angle).toFloat()
                sinTable[i] = sin(angle).toFloat()
            }
        }

        fun transform(re: FloatArray, im: FloatArray) {
            for (i in 0 until n) {
                val j = bitRev[i]
                if (i < j) {
                    val tr = re[i]
                    val ti = im[i]
                    re[i] = re[j]
                    im[i] = im[j]
                    re[j] = tr
                    im[j] = ti
                }
            }

            var len = 2
            while (len <= n) {
                val half = len / 2
                val step = n / len
                var i = 0
                while (i < n) {
                    var k = 0
                    for (j in 0 until half) {
                        val c = cosTable[k]
                        val s = sinTable[k]
                        val idx1 = i + j
                        val idx2 = idx1 + half
                        val tRe = re[idx2] * c - im[idx2] * s
                        val tIm = re[idx2] * s + im[idx2] * c
                        re[idx2] = re[idx1] - tRe
                        im[idx2] = im[idx1] - tIm
                        re[idx1] += tRe
                        im[idx1] += tIm
                        k += step
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
