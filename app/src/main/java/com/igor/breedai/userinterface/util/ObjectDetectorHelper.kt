package com.igor.breedai.userinterface.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.label.Category
import org.tensorflow.lite.task.core.BaseOptions
import org.tensorflow.lite.task.vision.detector.Detection
import org.tensorflow.lite.task.vision.detector.ObjectDetector
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Helper de detecção universal que usa APENAS o Interpreter direto do TFLite.
 * Suporta automaticamente:
 * 1. Modelos YOLO raw (`[1, 4+C, anchors]` ou `[1, anchors, 4+C]`) — YOLOv5/v8/v11/v12.
 * 2. Modelos YOLO End-to-End com NMS embutido (`[1, N, 6]` = `[x1, y1, x2, y2, score, classId]`).
 * 3. Modelos SSD MobileNet / TFLite PostProcess (4 tensores de saída).
 * 4. Tensores FLOAT32, UINT8 e INT8 com dequantização automática e extração de labels Ultralytics.
 */
class ObjectDetectorHelper(
    val context: Context,
    var detectorListener: DetectorListener?,
    var modelSource: ModelSource = ModelSource.Asset("detector.tflite"),
    var scoreThreshold: Float = 0.30f,
    var maxResults: Int = 25,
    var defaultLabel: String = "objeto",
    var customLabels: List<String> = emptyList(),
    private val lazyInit: Boolean = false
) {
    sealed class ModelSource {
        data class Asset(val fileName: String) : ModelSource()
        data class External(val uri: Uri, val displayName: String) : ModelSource()
        data class InternalFile(val path: String, val displayName: String) : ModelSource()
    }

    private val lock = Any()
    private var isClosed = false
    private var interpreter: Interpreter? = null
    private var taskObjectDetector: ObjectDetector? = null

    private enum class ModelArchitecture {
        SSD_TASK_VISION,  // Modelo SSD/EfficientDet com metadados oficiais (Google Task Vision)
        SSD_POST_PROCESS, // Modelo de 4 tensores de saída via Interpreter direto
        SSD_RAW_ANCHORS,  // Modelo SSD/EfficientDet de 2 tensores de saída (scores + anchor deltas)
        YOLO_RAW,         // Modelo de saída única com âncoras brutas
        YOLO_END2END_NMS  // Modelo YOLO exportado com nms=True ([1, N, 6])
    }

    private var architecture = ModelArchitecture.YOLO_RAW

    // Configuração de entrada
    private var inputWidth = 640
    private var inputHeight = 640
    private var inputDataType = DataType.FLOAT32
    private var isInputChannelFirst = false
    private var quantByteLut: ByteArray? = null

    // Configuração de saída para YOLO
    private var outputDataType = DataType.FLOAT32
    private var outQuantScale = 1f
    private var outQuantZeroPoint = 0

    // Buffers reutilizáveis para zerar GC churn por frame
    private var letterboxBitmap: Bitmap? = null
    private var letterboxPixels: IntArray? = null
    private var inputByteBuffer: ByteBuffer? = null
    private var inputFloatView: java.nio.FloatBuffer? = null
    private var inputFloatArray: FloatArray? = null
    private var inputByteArray: ByteArray? = null
    private var cachedOutDim1 = 0
    private var cachedOutDim2 = 0
    private var cachedOutIsQuant = false
    private var reusableFloatOut: Array<Array<FloatArray>>? = null
    private var reusableByteOut: Array<Array<ByteArray>>? = null
    private var reusableDeqOut: Array<FloatArray>? = null
    private var reusableFlatOutBuf: ByteBuffer? = null
    private var reusableFlatOutBytes: ByteArray? = null
    private var reusableFlatOutFloats: FloatArray? = null
    private var reusableExtraOutputBuf: ByteBuffer? = null
    private val letterboxMatrix = Matrix()
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    // Índices e dimensões para SSD (4 saídas)
    private var ssdNumDetections = 10
    private var ssdBoxIndex = 0
    private var ssdClassIndex = 1
    private var ssdScoreIndex = 2
    private var ssdCountIndex = 3
    private var ssdAmbiguousShape2Pair: Pair<Int, Int>? = null

    // Índices, dimensões e buffers reutilizáveis para SSD_RAW_ANCHORS (2 saídas: scores + box deltas)
    private var rawBoxTensorIdx = 1
    private var rawScoreTensorIdx = 0
    private var rawAnchorCount = 0
    private var rawClassCount = 0
    private var rawBoxOutputType = DataType.FLOAT32
    private var rawBoxQuantScale = 1f
    private var rawBoxQuantZeroPoint = 0
    private var rawScoreOutputType = DataType.FLOAT32
    private var rawScoreQuantScale = 1f
    private var rawScoreQuantZeroPoint = 0
    private var cachedAnchorsW = 0
    private var cachedAnchorsH = 0
    private var cachedEfficientDetAnchors: Array<FloatArray>? = null
    private var reusableRawScoresFloat: Array<Array<FloatArray>>? = null
    private var reusableRawBoxesFloat: Array<Array<FloatArray>>? = null
    private var reusableRawScoresByte: Array<Array<ByteArray>>? = null
    private var reusableRawBoxesByte: Array<Array<ByteArray>>? = null
    private var reusableRawScoresDeq: Array<FloatArray>? = null
    private var reusableRawBoxesDeq: Array<FloatArray>? = null
    private var reusableRawScoresBuf: ByteBuffer? = null
    private var reusableRawBoxesBuf: ByteBuffer? = null
    private var reusableRawScoresFlatBytes: ByteArray? = null
    private var reusableRawScoresFlatFloats: FloatArray? = null
    private var reusableRawBoxesFlatBytes: ByteArray? = null
    private var reusableRawBoxesFlatFloats: FloatArray? = null

    // Configurações para YOLO
    private var yoloNumAnchors = 8400
    private var yoloNumClasses = 1
    private var yoloTransposed = true
    private var yoloHasObjectness = false
    private var yoloExtraChannels = 0
    private var modelTask = "detect"

    // Rótulos do modelo
    private val modelLabels = mutableListOf<String>()
    @Volatile
    private var modelLabelsSnapshot: List<String> = emptyList()

    var ultimoErro: String? = null
        private set

    @Volatile
    var lastBitmapWidth: Float = 1f
        private set
    @Volatile
    var lastBitmapHeight: Float = 1f
        private set

    private var loadedPath: String? = null

    init {
        if (!lazyInit) {
            setup()
        }
    }

    fun setListener(l: DetectorListener?) {
        synchronized(lock) {
            detectorListener = l
        }
    }

    fun reloadModel(source: ModelSource, threshold: Float = scoreThreshold, maxRes: Int = maxResults) {
        synchronized(lock) {
            close()
            isClosed = false
            modelSource = source
            scoreThreshold = threshold
            maxResults = maxRes
            ultimoErro = null
            loadedPath = null
            modelLabels.clear()
            modelLabelsSnapshot = emptyList()
            if (!lazyInit) {
                setup()
            }
        }
    }

    fun fechar() = synchronized(lock) {
        isClosed = true
        close()
    }

    private fun setup() {
        val file = resolveFile() ?: return
        if (file.absolutePath == loadedPath && interpreter != null) return

        close()

        try {
            val idealThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            // Threads adaptativas + XNNPACK entregam inferência fluida em vários aparelhos Android
            val options = Interpreter.Options().apply {
                setNumThreads(idealThreads)
                setUseXNNPACK(true)
            }
            interpreter = Interpreter(file, options)

            // Inspeciona tensor de entrada (suporta NHWC [1,H,W,3] e NCHW [1,3,H,W])
            val inTensor = interpreter!!.getInputTensor(0)
            val inShape = inTensor.shape()
            inputDataType = inTensor.dataType()
            quantByteLut = buildQuantLutIfNeeded(inputDataType, inTensor.quantizationParams())
            isInputChannelFirst = (inShape.size == 4 && inShape[1] == 3 && inShape[3] > 3)
            if (isInputChannelFirst) {
                inputHeight = if (inShape[2] > 0) inShape[2] else 640
                inputWidth = if (inShape[3] > 0) inShape[3] else 640
            } else {
                inputHeight = if (inShape.size >= 2 && inShape[1] > 0) inShape[1] else 640
                inputWidth = if (inShape.size >= 3 && inShape[2] > 0) inShape[2] else 640
            }

            val numOutputs = interpreter!!.outputTensorCount
            Log.d("Detector", "Modelo carregado: input=${inShape.toList()} nchw=$isInputChannelFirst type=$inputDataType outputs=$numOutputs size=${file.length()}")

            // Tenta extrair rótulos embutidos (ZIP Metadata ou FlatBuffer Ultralytics) e task
            extractLabelsFromModelFile(file)
            modelTask = extrairTaskDeArquivo(file) ?: "detect"

            val isTwoOutSsd = numOutputs == 2 && isTwoOutputBoxAndScoresDetector(
                interpreter!!.getOutputTensor(0).shape(),
                interpreter!!.getOutputTensor(1).shape()
            )

            if (numOutputs >= 4 || isTwoOutSsd) {
                if (numOutputs >= 4) {
                    identifySsdOutputs()
                } else {
                    configureTwoOutputSsdIndices()
                }
                val allowList = if (customLabels.isNotEmpty() && modelLabels.isNotEmpty()) {
                    modelLabels.filter { m ->
                        m.isNotBlank() && m != "???" &&
                            customLabels.any { c -> labelEquivalente(c, m) }
                    }.distinct()
                } else {
                    emptyList()
                }
                val idealThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
                val tvDet = try {
                    val tvOptsBuilder = ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setNumThreads(idealThreads).build())
                        .setScoreThreshold(min(scoreThreshold, 0.10f))
                        .setMaxResults(max(maxResults, 25))
                    if (allowList.isNotEmpty()) {
                        tvOptsBuilder.setLabelAllowList(allowList)
                    }
                    ObjectDetector.createFromFileAndOptions(file, tvOptsBuilder.build())
                } catch (t: Throwable) {
                    if (allowList.isNotEmpty()) {
                        try {
                            val fallbackOpts = ObjectDetector.ObjectDetectorOptions.builder()
                                .setBaseOptions(BaseOptions.builder().setNumThreads(idealThreads).build())
                                .setScoreThreshold(min(scoreThreshold, 0.10f))
                                .setMaxResults(max(maxResults, 25))
                                .build()
                            ObjectDetector.createFromFileAndOptions(file, fallbackOpts)
                        } catch (t2: Throwable) {
                            Log.w("Detector", "TaskVision indisponível (${t2.message}), usando Interpreter fallback")
                            null
                        }
                    } else {
                        Log.w("Detector", "TaskVision indisponível (${t.message}), usando Interpreter fallback")
                        null
                    }
                }
                if (tvDet != null) {
                    taskObjectDetector = tvDet
                    architecture = ModelArchitecture.SSD_TASK_VISION
                    Log.d("Detector", "Arquitetura identificada: SSD TaskVision Metadata ($inputWidth x $inputHeight, allowList=$allowList)")
                } else if (isTwoOutSsd) {
                    architecture = ModelArchitecture.SSD_RAW_ANCHORS
                    Log.d("Detector", "Arquitetura identificada: SSD Raw Anchors (anchors=$rawAnchorCount, classes=$rawClassCount, scoreIdx=$rawScoreTensorIdx, boxIdx=$rawBoxTensorIdx)")
                } else {
                    architecture = ModelArchitecture.SSD_POST_PROCESS
                    Log.d("Detector", "Arquitetura identificada: SSD (boxes=$ssdBoxIndex, classes=$ssdClassIndex, scores=$ssdScoreIndex, count=$ssdCountIndex, maxDets=$ssdNumDetections)")
                }
            } else {
                val outTensor = interpreter!!.getOutputTensor(0)
                val outShape = outTensor.shape()
                outputDataType = outTensor.dataType()
                val outQuant = outTensor.quantizationParams()
                outQuantScale = if (outQuant.scale > 0f) outQuant.scale else 1f
                outQuantZeroPoint = outQuant.zeroPoint
                Log.d("Detector", "YOLO outShape=${outShape.toList()} outType=$outputDataType scale=$outQuantScale zp=$outQuantZeroPoint task=$modelTask")

                var maskChannels = 0
                if (numOutputs == 2) {
                    val outShape1 = interpreter!!.getOutputTensor(1).shape()
                    if (outShape1.size == 4) {
                        maskChannels = when {
                            outShape1[3] in 1..128 && outShape1[1] > 8 -> outShape1[3]
                            outShape1[1] in 1..128 && outShape1[3] > 8 -> outShape1[1]
                            else -> 32
                        }
                    }
                }

                if (numOutputs == 1 && outShape.size == 3 && outShape[2] == 6 && outShape[1] in 1..1000) {
                    architecture = ModelArchitecture.YOLO_END2END_NMS
                    yoloTransposed = false
                    yoloHasObjectness = false
                    yoloExtraChannels = 0
                    yoloNumAnchors = outShape[1]
                    yoloNumClasses = max(1, modelLabels.size.coerceAtLeast(customLabels.size))
                } else {
                    architecture = ModelArchitecture.YOLO_RAW
                    val totalChannels: Int
                    when {
                        // [1, canais, anchors] (ex: YOLOv8 padrão 1x5x8400 ou YOLO-seg 1x37x8400)
                        outShape.size == 3 && outShape[1] in 5..400 && outShape[2] > outShape[1] -> {
                            yoloTransposed = true
                            totalChannels = outShape[1]
                            yoloNumAnchors = outShape[2]
                        }
                        // [1, anchors, canais] (ex: YOLOv5 1x25200x6)
                        outShape.size == 3 && outShape[2] in 5..400 && outShape[1] > outShape[2] -> {
                            yoloTransposed = false
                            yoloNumAnchors = outShape[1]
                            totalChannels = outShape[2]
                        }
                        else -> {
                            yoloTransposed = true
                            yoloNumAnchors = if (outShape.size >= 3) outShape[2] else 8400
                            totalChannels = if (outShape.size >= 2) outShape[1] else 5
                        }
                    }

                    yoloExtraChannels = when {
                        maskChannels > 0 && totalChannels > 4 + maskChannels -> maskChannels
                        modelTask == "obb" && totalChannels > 5 -> 1
                        else -> 0
                    }
                    yoloHasObjectness = yoloExtraChannels == 0 && modelTask != "obb" && (
                        (modelLabels.isNotEmpty() && totalChannels == 5 + modelLabels.size) ||
                        (yoloNumAnchors in setOf(25200, 6300, 10647, 15120) && modelLabels.isEmpty() && totalChannels == 6)
                    )
                    val headerCols = if (yoloHasObjectness) 5 else 4
                    yoloNumClasses = (totalChannels - headerCols - yoloExtraChannels).coerceAtLeast(1)
                }
                Log.d("Detector", "YOLO configurado ($architecture): anchors=$yoloNumAnchors, classes=$yoloNumClasses, transposto=$yoloTransposed, obj=$yoloHasObjectness, extra=$yoloExtraChannels")
            }

            loadedPath = file.absolutePath
            ultimoErro = null

        } catch (e: Exception) {
            ultimoErro = "Erro ao carregar modelo: ${e.message?.take(200)}"
            Log.e("Detector", ultimoErro!!, e)
            detectorListener?.onError(ultimoErro!!)
        }
    }

    private fun configureTwoOutputSsdIndices() {
        val interp = interpreter ?: return
        if (interp.outputTensorCount < 2) return
        val t0 = interp.getOutputTensor(0)
        val t1 = interp.getOutputTensor(1)
        val s0 = t0.shape()
        val s1 = t1.shape()
        when {
            s1.size == 3 && s1[2] == 4 && s0.size == 3 && s0[2] != 4 -> {
                rawScoreTensorIdx = 0
                rawBoxTensorIdx = 1
            }
            s0.size == 3 && s0[2] == 4 && s1.size == 3 && s1[2] != 4 -> {
                rawBoxTensorIdx = 0
                rawScoreTensorIdx = 1
            }
            else -> {
                val n0 = t0.name().lowercase()
                val n1 = t1.name().lowercase()
                if (n0.contains("box") || n0.contains("loc") || n1.contains("score")) {
                    rawBoxTensorIdx = 0
                    rawScoreTensorIdx = 1
                } else {
                    rawScoreTensorIdx = 0
                    rawBoxTensorIdx = 1
                }
            }
        }
        val scoreT = interp.getOutputTensor(rawScoreTensorIdx)
        val boxT = interp.getOutputTensor(rawBoxTensorIdx)
        rawAnchorCount = scoreT.shape().getOrNull(1)?.coerceAtLeast(1) ?: 19206
        rawClassCount = scoreT.shape().getOrNull(2)?.coerceAtLeast(1) ?: 1
        rawScoreOutputType = scoreT.dataType()
        rawScoreQuantScale = scoreT.quantizationParams().scale.let { if (it > 0f) it else 1f }
        rawScoreQuantZeroPoint = scoreT.quantizationParams().zeroPoint
        rawBoxOutputType = boxT.dataType()
        rawBoxQuantScale = boxT.quantizationParams().scale.let { if (it > 0f) it else 1f }
        rawBoxQuantZeroPoint = boxT.quantizationParams().zeroPoint
    }

    private fun identifySsdOutputs() {
        val count = interpreter!!.outputTensorCount
        val shape2Indices = mutableListOf<Int>()
        var scoreByName = -1
        var classByName = -1
        var classByInt32 = -1
        ssdAmbiguousShape2Pair = null

        for (i in 0 until count) {
            val t = interpreter!!.getOutputTensor(i)
            val shape = t.shape()
            val name = t.name().lowercase()

            when {
                // Locations: [1, N, 4]
                shape.size == 3 && shape[2] == 4 -> {
                    ssdBoxIndex = i
                    ssdNumDetections = shape[1]
                }
                // Locations transposto: [1, 4, N]
                shape.size == 3 && shape[1] == 4 -> {
                    ssdBoxIndex = i
                    ssdNumDetections = shape[2]
                }
                // Contagem total de detecções: [1]
                shape.size == 1 && shape[0] == 1 -> {
                    ssdCountIndex = i
                }
                // Classes ou Scores: [1, N]
                shape.size == 2 -> {
                    shape2Indices.add(i)
                    if (name.contains("score")) {
                        scoreByName = i
                    } else if (name.contains("class") || name.contains("category")) {
                        classByName = i
                    } else if (t.dataType() == DataType.INT32) {
                        classByInt32 = i
                    }
                }
            }
        }

        when {
            scoreByName >= 0 && classByName >= 0 -> {
                ssdScoreIndex = scoreByName
                ssdClassIndex = classByName
            }
            classByInt32 >= 0 && shape2Indices.size == 2 -> {
                ssdClassIndex = classByInt32
                ssdScoreIndex = shape2Indices.first { it != classByInt32 }
            }
            shape2Indices.size == 2 -> {
                // Ordem típica de StatefulPartitionedCall (EfficientDet) = [scores, classes]; verificada dinamicamente na 1ª detecção
                ssdScoreIndex = shape2Indices[0]
                ssdClassIndex = shape2Indices[1]
                ssdAmbiguousShape2Pair = shape2Indices[0] to shape2Indices[1]
            }
        }
    }

    private fun buildQuantLutIfNeeded(
        type: DataType,
        quant: org.tensorflow.lite.Tensor.QuantizationParams
    ): ByteArray? = buildQuantLutForParams(type, quant.scale, quant.zeroPoint)

    fun obterLabelsModelo(): List<String> = modelLabelsSnapshot

    private fun extractLabelsFromModelFile(file: File) {
        modelLabels.clear()
        modelLabels.addAll(extractLabelsFromFile(file))
        modelLabelsSnapshot = modelLabels.toList()
    }

    fun detect(image: Bitmap, rotationDegrees: Int = 0) {
        val resultado = executarInferencia(image, rotationDegrees) ?: return
        val listener = synchronized(lock) { detectorListener }
        listener?.onResults(resultado)
    }

    /**
     * Executa inferência de forma síncrona diretamente sobre um Bitmap (ex: foto estática em alta resolução na Tela de Revisão).
     * É thread-safe e reutiliza a calibração geométrica isomórfica (Letterbox) e NMS.
     */
    fun detectarSincrono(image: Bitmap, rotationDegrees: Int = 0): ResultadoDeteccao? {
        return executarInferencia(image, rotationDegrees)
    }

    private fun executarInferencia(image: Bitmap, rotationDegrees: Int = 0): ResultadoDeteccao? = synchronized(lock) {
        if (isClosed) return null

        val rawW = image.width.toFloat()
        val rawH = image.height.toFloat()
        if (rawW <= 0f || rawH <= 0f) return null

        val normRot = ((rotationDegrees % 360) + 360) % 360
        val imgW = if (normRot == 90 || normRot == 270) rawH else rawW
        val imgH = if (normRot == 90 || normRot == 270) rawW else rawH
        lastBitmapWidth = imgW
        lastBitmapHeight = imgH

        val interp = interpreter ?: run { setup(); interpreter ?: return null }
        val finalDetections = mutableListOf<Detection>()

        try {
            // 1. Prepara buffer de entrada via Letterbox Isomórfico (e rotação em 1 único passo sem copiar bitmap)
            val lbGeom = YoloPostProcessor.computeLetterboxGeometry(imgW, imgH, inputWidth, inputHeight)
            val scale = lbGeom.scale
            val newW = lbGeom.newWidth
            val newH = lbGeom.newHeight
            val padX = lbGeom.padX
            val padY = lbGeom.padY

            var lbBitmap = letterboxBitmap
            if (lbBitmap == null || lbBitmap.width != inputWidth || lbBitmap.height != inputHeight) {
                lbBitmap?.recycle()
                lbBitmap = Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
                letterboxBitmap = lbBitmap
            }

            val canvas = Canvas(lbBitmap)
            // Cor padrão cinza neutro do Ultralytics YOLO: RGB(114, 114, 114)
            canvas.drawColor(Color.rgb(114, 114, 114))
            if (normRot == 0) {
                val destRect = RectF(padX, padY, padX + newW, padY + newH)
                canvas.drawBitmap(image, null, destRect, letterboxPaint)
            } else {
                letterboxMatrix.reset()
                letterboxMatrix.postTranslate(-rawW / 2f, -rawH / 2f)
                letterboxMatrix.postRotate(normRot.toFloat())
                letterboxMatrix.postTranslate(imgW / 2f, imgH / 2f)
                letterboxMatrix.postScale(scale, scale)
                letterboxMatrix.postTranslate(padX, padY)
                canvas.drawBitmap(image, letterboxMatrix, letterboxPaint)
            }

            if (architecture == ModelArchitecture.SSD_TASK_VISION && taskObjectDetector != null) {
                try {
                    val tvResults = taskObjectDetector!!.detect(TensorImage.fromBitmap(lbBitmap))
                    for (tvDet in tvResults) {
                        val cat = tvDet.categories.firstOrNull() ?: continue
                        val score = cat.score
                        if (score < scoreThreshold) continue
                        val r = tvDet.boundingBox
                        val rect = YoloPostProcessor.mapTensorBoxToImageRect(
                            r.left, r.top, r.right, r.bottom, padX, padY, scale, imgW, imgH
                        ) ?: continue
                        val label = cat.label.trim().takeIf { it.isNotBlank() && it != "???" }
                            ?: resolverRotuloClasse(cat.index)
                        finalDetections.add(
                            Detection.create(
                                rect,
                                listOf(Category.create(label, label, score))
                            )
                        )
                        if (finalDetections.size >= maxResults) break
                    }
                    Log.d("Detector", "Detecções TaskVision encontradas: ${finalDetections.size}")
                    return@synchronized ResultadoDeteccao(finalDetections, imgW, imgH)
                } catch (t: Throwable) {
                    Log.w("Detector", "Falha TaskVision em frame, alternando para Interpreter: ${t.message}")
                    try { taskObjectDetector?.close() } catch (_: Exception) {}
                    taskObjectDetector = null
                    architecture = if (interp.outputTensorCount >= 4) {
                        ModelArchitecture.SSD_POST_PROCESS
                    } else {
                        configureTwoOutputSsdIndices()
                        ModelArchitecture.SSD_RAW_ANCHORS
                    }
                }
            }

            var pixels = letterboxPixels
            val totalPixels = inputWidth * inputHeight
            if (pixels == null || pixels.size != totalPixels) {
                pixels = IntArray(totalPixels)
                letterboxPixels = pixels
            }
            lbBitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            val lut = quantByteLut
            val bytesPerChannel = if (lut != null) 1 else 4
            val bufferCapacity = totalPixels * 3 * bytesPerChannel
            var buf = inputByteBuffer
            if (buf == null || buf.capacity() != bufferCapacity) {
                buf = ByteBuffer.allocateDirect(bufferCapacity).order(ByteOrder.nativeOrder())
                inputByteBuffer = buf
                inputFloatView = if (lut == null) buf.asFloatBuffer() else null
            } else {
                buf.rewind()
            }

            val neededChannels = totalPixels * 3
            if (lut != null) {
                var bArr = inputByteArray
                if (bArr == null || bArr.size != neededChannels) {
                    bArr = ByteArray(neededChannels)
                    inputByteArray = bArr
                }
                if (isInputChannelFirst) {
                    val planeG = totalPixels
                    val planeB = totalPixels * 2
                    for (idx in pixels.indices) {
                        val px = pixels[idx]
                        bArr[idx]          = lut[(px shr 16) and 0xFF]
                        bArr[planeG + idx] = lut[(px shr 8)  and 0xFF]
                        bArr[planeB + idx] = lut[px          and 0xFF]
                    }
                } else {
                    var outIdx = 0
                    for (px in pixels) {
                        bArr[outIdx++] = lut[(px shr 16) and 0xFF]
                        bArr[outIdx++] = lut[(px shr 8)  and 0xFF]
                        bArr[outIdx++] = lut[px          and 0xFF]
                    }
                }
                buf.put(bArr)
                buf.rewind()
            } else {
                var fArr = inputFloatArray
                if (fArr == null || fArr.size != neededChannels) {
                    fArr = FloatArray(neededChannels)
                    inputFloatArray = fArr
                }
                if (isInputChannelFirst) {
                    val planeG = totalPixels
                    val planeB = totalPixels * 2
                    for (idx in pixels.indices) {
                        val px = pixels[idx]
                        fArr[idx]          = FLOAT_NORM_LUT[(px shr 16) and 0xFF]
                        fArr[planeG + idx] = FLOAT_NORM_LUT[(px shr 8)  and 0xFF]
                        fArr[planeB + idx] = FLOAT_NORM_LUT[px          and 0xFF]
                    }
                } else {
                    var outIdx = 0
                    for (px in pixels) {
                        fArr[outIdx++] = FLOAT_NORM_LUT[(px shr 16) and 0xFF]
                        fArr[outIdx++] = FLOAT_NORM_LUT[(px shr 8)  and 0xFF]
                        fArr[outIdx++] = FLOAT_NORM_LUT[px          and 0xFF]
                    }
                }
                val fView = inputFloatView ?: buf.asFloatBuffer().also { inputFloatView = it }
                fView.rewind()
                fView.put(fArr)
                buf.rewind()
            }

            // 2. Executa inferência de acordo com a arquitetura
            if (architecture == ModelArchitecture.SSD_POST_PROCESS) {
                val maxDets = ssdNumDetections.coerceAtLeast(1)
                val locations = Array(1) { Array(maxDets) { FloatArray(4) } }
                val classes = Array(1) { FloatArray(maxDets) }
                val scores = Array(1) { FloatArray(maxDets) }
                val count = FloatArray(1)

                val outputMap = HashMap<Int, Any>()
                outputMap[ssdBoxIndex] = locations
                outputMap[ssdClassIndex] = classes
                outputMap[ssdScoreIndex] = scores
                outputMap[ssdCountIndex] = count

                interp.runForMultipleInputsOutputs(arrayOf(buf), outputMap)

                val numDetected = min(count[0].toInt(), maxDets).coerceAtLeast(0)
                var activeScores = scores[0]
                var activeClasses = classes[0]
                if (ssdAmbiguousShape2Pair != null && numDetected > 0) {
                    val sOverflowOrInt = (0 until numDetected).any { activeScores[it] > 1.001f }
                    val cHasFraction = (0 until numDetected).any {
                        val v = activeClasses[it]
                        v > 0.001f && v < 0.999f
                    }
                    if (sOverflowOrInt || cHasFraction) {
                        val tmpIdx = ssdScoreIndex
                        ssdScoreIndex = ssdClassIndex
                        ssdClassIndex = tmpIdx
                        activeScores = classes[0]
                        activeClasses = scores[0]
                    }
                    ssdAmbiguousShape2Pair = null
                }

                for (i in 0 until numDetected) {
                    val score = activeScores[i]
                    if (score < scoreThreshold) continue

                    val classIdx = activeClasses[i].toInt()
                    val ymin = locations[0][i][0]
                    val xmin = locations[0][i][1]
                    val ymax = locations[0][i][2]
                    val xmax = locations[0][i][3]

                    val rect = YoloPostProcessor.mapTensorBoxToImageRect(
                        xmin * inputWidth, ymin * inputHeight,
                        xmax * inputWidth, ymax * inputHeight,
                        padX, padY, scale, imgW, imgH
                    ) ?: continue

                    val label = resolverRotuloClasse(classIdx)

                    finalDetections.add(
                        Detection.create(
                            rect,
                            listOf(Category.create(label, label, score))
                        )
                    )

                    if (finalDetections.size >= maxResults) break
                }

            } else if (architecture == ModelArchitecture.SSD_RAW_ANCHORS) {
                val (scoresFloat, boxesFloat) = runTwoOutputTensorMatrix(
                    interp = interp,
                    inputBuf = buf,
                    scoreIdx = rawScoreTensorIdx,
                    boxIdx = rawBoxTensorIdx,
                    numAnchors = rawAnchorCount,
                    numClasses = rawClassCount
                )
                var anchors = cachedEfficientDetAnchors
                if (anchors == null || cachedAnchorsW != inputWidth || cachedAnchorsH != inputHeight || anchors.size != rawAnchorCount) {
                    anchors = generateEfficientDetAnchors(inputWidth, inputHeight)
                    cachedEfficientDetAnchors = anchors
                    cachedAnchorsW = inputWidth
                    cachedAnchorsH = inputHeight
                }

                val allowedIndices = if (customLabels.isNotEmpty() && modelLabels.isNotEmpty()) {
                    (0 until rawClassCount).filter { idx ->
                        val resolved = resolverRotuloClasse(idx)
                        customLabels.any { c -> labelEquivalente(c, resolved) }
                    }.toSet()
                } else {
                    emptySet()
                }

                val decoded = decodeEfficientDetTwoOutputs(
                    scores = scoresFloat,
                    boxes = boxesFloat,
                    anchors = anchors,
                    numClasses = rawClassCount,
                    scoreThreshold = scoreThreshold,
                    allowedClassIndices = allowedIndices
                )
                val nmsResult = nmsMultiClasse(decoded).take(maxResults)
                for (box in nmsResult) {
                    val rect = YoloPostProcessor.mapTensorBoxToImageRect(
                        (box[0] - box[2] / 2f) * inputWidth,
                        (box[1] - box[3] / 2f) * inputHeight,
                        (box[0] + box[2] / 2f) * inputWidth,
                        (box[1] + box[3] / 2f) * inputHeight,
                        padX, padY, scale, imgW, imgH
                    ) ?: continue

                    val label = resolverRotuloClasse(box[5].toInt())
                    finalDetections.add(
                        Detection.create(
                            rect,
                            listOf(Category.create(label, label, box[4]))
                        )
                    )
                }

            } else if (architecture == ModelArchitecture.YOLO_END2END_NMS) {
                val matrix = runYoloOutputMatrix(interp, buf, yoloNumAnchors, 6)
                val decoded = decodeYoloEnd2EndNms(
                    out = matrix,
                    numRows = yoloNumAnchors,
                    inputWidth = inputWidth,
                    inputHeight = inputHeight,
                    scoreThreshold = scoreThreshold
                )
                val nmsResult = nmsMultiClasse(decoded).take(maxResults)
                finalDetections.addAll(
                    buildYoloDetections(
                        boxes = nmsResult,
                        pixels = pixels,
                        padX = padX,
                        padY = padY,
                        scale = scale,
                        imgW = imgW,
                        imgH = imgH
                    )
                )
            } else {
                // Inferência YOLO raw (FLOAT32, UINT8 ou INT8, incluindo YOLOv5, YOLO-Seg e YOLO-OBB)
                val headerCols = if (yoloHasObjectness) 5 else 4
                val totalChannels = headerCols + yoloNumClasses + yoloExtraChannels
                val dim1 = if (yoloTransposed) totalChannels else yoloNumAnchors
                val dim2 = if (yoloTransposed) yoloNumAnchors else totalChannels
                val matrix = runYoloOutputMatrix(interp, buf, dim1, dim2)

                val candidates = decodeYoloRawCandidates(
                    out = matrix,
                    numAnchors = yoloNumAnchors,
                    numClasses = yoloNumClasses,
                    transposed = yoloTransposed,
                    inputWidth = inputWidth,
                    inputHeight = inputHeight,
                    scoreThreshold = scoreThreshold,
                    hasObjectness = yoloHasObjectness
                )

                val nmsResult = nmsMultiClasse(candidates).take(maxResults)
                finalDetections.addAll(
                    buildYoloDetections(
                        boxes = nmsResult,
                        pixels = pixels,
                        padX = padX,
                        padY = padY,
                        scale = scale,
                        imgW = imgW,
                        imgH = imgH
                    )
                )
            }

            Log.d("Detector", "Detecções encontradas: ${finalDetections.size}")
            ResultadoDeteccao(finalDetections, imgW, imgH)

        } catch (e: Exception) {
            Log.e("Detector", "Erro na detecção: ${e.message}", e)
            ResultadoDeteccao(emptyList(), imgW, imgH)
        }
    }

    private fun runTwoOutputTensorMatrix(
        interp: Interpreter,
        inputBuf: ByteBuffer,
        scoreIdx: Int,
        boxIdx: Int,
        numAnchors: Int,
        numClasses: Int
    ): Pair<Array<FloatArray>, Array<FloatArray>> {
        val scoresQuant = rawScoreOutputType == DataType.UINT8 || rawScoreOutputType == DataType.INT8
        val boxesQuant = rawBoxOutputType == DataType.UINT8 || rawBoxOutputType == DataType.INT8

        var scoresResult = reusableRawScoresDeq
        if (scoresResult == null || scoresResult.size != numAnchors || scoresResult.firstOrNull()?.size != numClasses) {
            scoresResult = Array(numAnchors) { FloatArray(numClasses) }
            reusableRawScoresDeq = scoresResult
            reusableRawScoresFloat = null
            reusableRawScoresByte = null
        }

        var boxesResult = reusableRawBoxesDeq
        if (boxesResult == null || boxesResult.size != numAnchors || boxesResult.firstOrNull()?.size != 4) {
            boxesResult = Array(numAnchors) { FloatArray(4) }
            reusableRawBoxesDeq = boxesResult
            reusableRawBoxesFloat = null
            reusableRawBoxesByte = null
        }

        val scoreElemBytes = if (scoresQuant) 1 else 4
        val scoreTotal = numAnchors * numClasses
        val scoreCap = (scoreTotal * scoreElemBytes).coerceAtLeast(4)
        var scoresBuf = reusableRawScoresBuf
        if (scoresBuf == null || scoresBuf.capacity() != scoreCap) {
            scoresBuf = ByteBuffer.allocateDirect(scoreCap).order(ByteOrder.nativeOrder())
            reusableRawScoresBuf = scoresBuf
        } else {
            scoresBuf.rewind()
        }

        val boxElemBytes = if (boxesQuant) 1 else 4
        val boxTotal = numAnchors * 4
        val boxCap = (boxTotal * boxElemBytes).coerceAtLeast(4)
        var boxesBuf = reusableRawBoxesBuf
        if (boxesBuf == null || boxesBuf.capacity() != boxCap) {
            boxesBuf = ByteBuffer.allocateDirect(boxCap).order(ByteOrder.nativeOrder())
            reusableRawBoxesBuf = boxesBuf
        } else {
            boxesBuf.rewind()
        }

        val outMap = HashMap<Int, Any>(2)
        outMap[scoreIdx] = scoresBuf
        outMap[boxIdx] = boxesBuf
        interp.runForMultipleInputsOutputs(arrayOf(inputBuf), outMap)

        val scoreScratchBytes = if (scoresQuant) {
            var arr = reusableRawScoresFlatBytes
            if (arr == null || arr.size != scoreTotal) {
                arr = ByteArray(scoreTotal)
                reusableRawScoresFlatBytes = arr
            }
            arr
        } else null
        val scoreScratchFloats = if (!scoresQuant) {
            var arr = reusableRawScoresFlatFloats
            if (arr == null || arr.size != scoreTotal) {
                arr = FloatArray(scoreTotal)
                reusableRawScoresFlatFloats = arr
            }
            arr
        } else null

        copiarSaidaPlanaParaMatriz(
            buffer = scoresBuf,
            dataType = rawScoreOutputType,
            dim1 = numAnchors,
            dim2 = numClasses,
            dest = scoresResult,
            quantScale = rawScoreQuantScale,
            quantZeroPoint = rawScoreQuantZeroPoint,
            scratchBytes = scoreScratchBytes,
            scratchFloats = scoreScratchFloats
        )

        val boxScratchBytes = if (boxesQuant) {
            var arr = reusableRawBoxesFlatBytes
            if (arr == null || arr.size != boxTotal) {
                arr = ByteArray(boxTotal)
                reusableRawBoxesFlatBytes = arr
            }
            arr
        } else null
        val boxScratchFloats = if (!boxesQuant) {
            var arr = reusableRawBoxesFlatFloats
            if (arr == null || arr.size != boxTotal) {
                arr = FloatArray(boxTotal)
                reusableRawBoxesFlatFloats = arr
            }
            arr
        } else null

        copiarSaidaPlanaParaMatriz(
            buffer = boxesBuf,
            dataType = rawBoxOutputType,
            dim1 = numAnchors,
            dim2 = 4,
            dest = boxesResult,
            quantScale = rawBoxQuantScale,
            quantZeroPoint = rawBoxQuantZeroPoint,
            scratchBytes = boxScratchBytes,
            scratchFloats = boxScratchFloats
        )

        return scoresResult to boxesResult
    }

    private fun runYoloOutputMatrix(
        interp: Interpreter,
        inputBuf: ByteBuffer,
        dim1: Int,
        dim2: Int
    ): Array<FloatArray> {
        fun execTarget(target: Any) {
            val count = interp.outputTensorCount
            if (count <= 1) {
                interp.run(inputBuf, target)
            } else {
                val outMap = HashMap<Int, Any>(count)
                outMap[0] = target
                val nb1 = interp.getOutputTensor(1).numBytes().coerceAtLeast(4)
                var extraBuf = reusableExtraOutputBuf
                if (extraBuf == null || extraBuf.capacity() != nb1) {
                    extraBuf = ByteBuffer.allocateDirect(nb1).order(ByteOrder.nativeOrder())
                    reusableExtraOutputBuf = extraBuf
                } else {
                    extraBuf.rewind()
                }
                outMap[1] = extraBuf
                for (i in 2 until count) {
                    val nb = interp.getOutputTensor(i).numBytes().coerceAtLeast(4)
                    outMap[i] = ByteBuffer.allocateDirect(nb).order(ByteOrder.nativeOrder())
                }
                interp.runForMultipleInputsOutputs(arrayOf(inputBuf), outMap)
            }
        }

        val isQuant = outputDataType == DataType.UINT8 || outputDataType == DataType.INT8
        if (dim1 > 64) {
            val total = dim1 * dim2
            val elemBytes = if (isQuant) 1 else 4
            val cap = (total * elemBytes).coerceAtLeast(4)
            var flatBuf = reusableFlatOutBuf
            if (flatBuf == null || flatBuf.capacity() != cap) {
                flatBuf = ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder())
                reusableFlatOutBuf = flatBuf
            } else {
                flatBuf.rewind()
            }

            var dest = reusableDeqOut
            if (dest == null || cachedOutDim1 != dim1 || cachedOutDim2 != dim2 || cachedOutIsQuant != isQuant) {
                dest = Array(dim1) { FloatArray(dim2) }
                reusableDeqOut = dest
                reusableFloatOut = null
                reusableByteOut = null
                cachedOutIsQuant = isQuant
                cachedOutDim1 = dim1
                cachedOutDim2 = dim2
            }

            execTarget(flatBuf)

            val scratchBytes = if (isQuant) {
                var arr = reusableFlatOutBytes
                if (arr == null || arr.size != total) {
                    arr = ByteArray(total)
                    reusableFlatOutBytes = arr
                }
                arr
            } else null
            val scratchFloats = if (!isQuant) {
                var arr = reusableFlatOutFloats
                if (arr == null || arr.size != total) {
                    arr = FloatArray(total)
                    reusableFlatOutFloats = arr
                }
                arr
            } else null

            copiarSaidaPlanaParaMatriz(
                buffer = flatBuf,
                dataType = outputDataType,
                dim1 = dim1,
                dim2 = dim2,
                dest = dest,
                quantScale = outQuantScale,
                quantZeroPoint = outQuantZeroPoint,
                scratchBytes = scratchBytes,
                scratchFloats = scratchFloats
            )
            return dest
        }

        if (isQuant) {
            var byteOut = reusableByteOut
            var deqOut = reusableDeqOut
            if (byteOut == null || deqOut == null || !cachedOutIsQuant || cachedOutDim1 != dim1 || cachedOutDim2 != dim2) {
                byteOut = Array(1) { Array(dim1) { ByteArray(dim2) } }
                deqOut = Array(dim1) { FloatArray(dim2) }
                reusableByteOut = byteOut
                reusableDeqOut = deqOut
                reusableFloatOut = null
                cachedOutIsQuant = true
                cachedOutDim1 = dim1
                cachedOutDim2 = dim2
            }
            execTarget(byteOut)
            val isUint8 = outputDataType == DataType.UINT8
            val zp = outQuantZeroPoint
            val scale = outQuantScale
            val src = byteOut[0]
            for (r in 0 until dim1) {
                val srcRow = src[r]
                val dstRow = deqOut[r]
                for (c in 0 until dim2) {
                    val q = if (isUint8) (srcRow[c].toInt() and 0xFF) else srcRow[c].toInt()
                    dstRow[c] = (q - zp) * scale
                }
            }
            return deqOut
        }
        var floatOut = reusableFloatOut
        if (floatOut == null || cachedOutIsQuant || cachedOutDim1 != dim1 || cachedOutDim2 != dim2) {
            floatOut = Array(1) { Array(dim1) { FloatArray(dim2) } }
            reusableFloatOut = floatOut
            reusableByteOut = null
            reusableDeqOut = null
            cachedOutIsQuant = false
            cachedOutDim1 = dim1
            cachedOutDim2 = dim2
        }
        execTarget(floatOut)
        return floatOut[0]
    }

    private fun buildYoloDetections(
        boxes: List<FloatArray>,
        pixels: IntArray,
        padX: Float,
        padY: Float,
        scale: Float,
        imgW: Float,
        imgH: Float
    ): List<Detection> {
        val modelPathAtual = loadedPath ?: ""
        val aplicarHeuristicaCacau = yoloNumClasses == 4 &&
                isModeloDoencaCacau(modelPathAtual, modelLabels, customLabels)
        val detections = mutableListOf<Detection>()

        for (box in boxes) {
            val x1Tensor = (box[0] - box[2] / 2f) * inputWidth
            val y1Tensor = (box[1] - box[3] / 2f) * inputHeight
            val x2Tensor = (box[0] + box[2] / 2f) * inputWidth
            val y2Tensor = (box[1] + box[3] / 2f) * inputHeight

            val rect = YoloPostProcessor.mapTensorBoxToImageRect(
                x1Tensor, y1Tensor, x2Tensor, y2Tensor, padX, padY, scale, imgW, imgH
            ) ?: continue

            val rawClassIdx = box[5].toInt()
            val classIdx = if (aplicarHeuristicaCacau) {
                refinarClasseDoencaPorMorfologiaCor(
                    classIdx = rawClassIdx,
                    probBest = box[4],
                    probClass0 = if (box.size > 6) box[6] else 0f,
                    pixels = pixels,
                    width = inputWidth,
                    height = inputHeight,
                    x1Tensor = x1Tensor,
                    y1Tensor = y1Tensor,
                    x2Tensor = x2Tensor,
                    y2Tensor = y2Tensor,
                    probClass1 = if (box.size > 7) box[7] else 0f,
                    probClass3 = if (box.size > 9) box[9] else 0f
                )
            } else {
                rawClassIdx
            }
            val label = resolverRotuloClasse(classIdx)

            detections.add(
                Detection.create(
                    rect,
                    listOf(Category.create(label, label, box[4]))
                )
            )
        }
        return detections
    }

    private fun resolverRotuloClasse(classIdx: Int): String = resolverRotuloPorIndice(
        classIdx = classIdx,
        numClasses = if (architecture == ModelArchitecture.SSD_POST_PROCESS) modelLabels.size else yoloNumClasses,
        modelLabels = modelLabels,
        customLabels = customLabels,
        fallbackDefault = defaultLabel,
        modelPath = loadedPath ?: ""
    )

    private fun resolveFile(): File? = when (val s = modelSource) {
        is ModelSource.Asset -> try {
            val targetFile = File(context.cacheDir, s.fileName)
            val assetFd = try { context.assets.openFd(s.fileName) } catch (_: Exception) { null }
            val assetLen = assetFd?.length ?: -1L
            assetFd?.close()

            // Se o arquivo em cache não existe ou tem tamanho diferente do asset, copia o novo
            if (!targetFile.exists() || (assetLen > 0L && targetFile.length() != assetLen)) {
                context.assets.open(s.fileName).use { input ->
                    FileOutputStream(targetFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
            targetFile
        } catch (e: Exception) {
            ultimoErro = "Modelo '${s.fileName}' não encontrado nos assets."
            detectorListener?.onError(ultimoErro!!)
            null
        }
        is ModelSource.InternalFile -> File(s.path).takeIf { it.exists() } ?: run {
            ultimoErro = "Arquivo do modelo não encontrado. Importe novamente."
            detectorListener?.onError(ultimoErro!!)
            null
        }
        is ModelSource.External -> try {
            File(context.cacheDir, "custom_model_cache.tflite").also { f ->
                context.contentResolver.openInputStream(s.uri)?.use { i ->
                    FileOutputStream(f).use { i.copyTo(it) }
                }
            }
        } catch (e: Exception) {
            ultimoErro = "Não foi possível acessar o arquivo. Selecione novamente."
            detectorListener?.onError(ultimoErro!!)
            null
        }
    }

    private fun close() {
        try { taskObjectDetector?.close() } catch (_: Exception) {}
        taskObjectDetector = null
        ssdAmbiguousShape2Pair = null
        interpreter?.close()
        interpreter = null
        loadedPath = null
        modelLabels.clear()
        modelLabelsSnapshot = emptyList()
        quantByteLut = null
        letterboxBitmap?.recycle()
        letterboxBitmap = null
        letterboxPixels = null
        inputByteBuffer = null
        inputFloatView = null
        inputFloatArray = null
        inputByteArray = null
        cachedOutDim1 = 0
        cachedOutDim2 = 0
        reusableFloatOut = null
        reusableByteOut = null
        reusableDeqOut = null
        reusableFlatOutBuf = null
        reusableFlatOutBytes = null
        reusableFlatOutFloats = null
        reusableExtraOutputBuf = null
        cachedAnchorsW = 0
        cachedAnchorsH = 0
        cachedEfficientDetAnchors = null
        reusableRawScoresFloat = null
        reusableRawBoxesFloat = null
        reusableRawScoresByte = null
        reusableRawBoxesByte = null
        reusableRawScoresDeq = null
        reusableRawBoxesDeq = null
        reusableRawScoresBuf = null
        reusableRawBoxesBuf = null
        reusableRawScoresFlatBytes = null
        reusableRawScoresFlatFloats = null
        reusableRawBoxesFlatBytes = null
        reusableRawBoxesFlatFloats = null
    }

    data class ResultadoDeteccao(
        val deteccoes: List<Detection>,
        val larguraImagem: Float,
        val alturaImagem: Float
    )

    data class ModelInspectionReport(
        val compativel: Boolean,
        val arquiteturaResumo: String,
        val detalhesTecnicos: String,
        val avisoUsuario: String,
        val numClasses: Int,
        val labelsExtraidas: List<String>
    )

    interface DetectorListener {
        fun onResults(resultado: ResultadoDeteccao)
        fun onError(mensagem: String) {}
    }

    companion object {
        private val FLOAT_NORM_LUT = FloatArray(256) { it / 255f }
        val DEFAULT_4CLASS_DOENCA_LABELS = CacaoDiseaseHeuristics.DEFAULT_4CLASS_DOENCA_LABELS

        internal fun copiarSaidaPlanaParaMatriz(
            buffer: ByteBuffer,
            dataType: DataType,
            dim1: Int,
            dim2: Int,
            dest: Array<FloatArray>,
            quantScale: Float = 1f,
            quantZeroPoint: Int = 0,
            scratchBytes: ByteArray? = null,
            scratchFloats: FloatArray? = null
        ) = YoloPostProcessor.copiarSaidaPlanaParaMatriz(
            buffer, dataType, dim1, dim2, dest, quantScale, quantZeroPoint, scratchBytes, scratchFloats
        )

        fun isTfliteFlatBuffer(bytes: ByteArray): Boolean =
            TfliteMetadataExtractor.isTfliteFlatBuffer(bytes)

        internal fun buildQuantLutForParams(
            type: DataType,
            rawScale: Float,
            zp: Int
        ): ByteArray? = YoloPostProcessor.buildQuantLutForParams(type, rawScale, zp)

        fun extrairLabelsDeAsset(context: Context, assetName: String): List<String> =
            TfliteMetadataExtractor.extrairLabelsDeAsset(context, assetName)

        fun inspecionarModeloArquivo(file: File): ModelInspectionReport =
            TfliteMetadataExtractor.inspecionarModeloArquivo(file)

        internal fun isModeloDoencaCacau(
            modelPath: String,
            modelLabels: List<String>,
            customLabels: List<String>
        ): Boolean = CacaoDiseaseHeuristics.isModeloDoencaCacau(modelPath, modelLabels, customLabels)

        fun resolverRotuloPorIndice(
            classIdx: Int,
            numClasses: Int,
            modelLabels: List<String>,
            customLabels: List<String>,
            fallbackDefault: String,
            modelPath: String = ""
        ): String = TfliteMetadataExtractor.resolverRotuloPorIndice(
            classIdx, numClasses, modelLabels, customLabels, fallbackDefault, modelPath
        )

        internal fun decodeYoloRawCandidates(
            out: Array<FloatArray>,
            numAnchors: Int,
            numClasses: Int,
            transposed: Boolean,
            inputWidth: Int,
            inputHeight: Int,
            scoreThreshold: Float,
            hasObjectness: Boolean = false,
            minBoxNorm: Float = 0.004f
        ): List<FloatArray> = YoloPostProcessor.decodeYoloRawCandidates(
            out, numAnchors, numClasses, transposed, inputWidth, inputHeight, scoreThreshold, hasObjectness, minBoxNorm
        )

        internal fun decodeYoloEnd2EndNms(
            out: Array<FloatArray>,
            numRows: Int,
            inputWidth: Int,
            inputHeight: Int,
            scoreThreshold: Float
        ): List<FloatArray> = YoloPostProcessor.decodeYoloEnd2EndNms(
            out, numRows, inputWidth, inputHeight, scoreThreshold
        )

        internal fun labelEquivalente(a: String, b: String): Boolean =
            TfliteMetadataExtractor.labelEquivalente(a, b)

        internal fun isTwoOutputBoxAndScoresDetector(shape0: IntArray, shape1: IntArray): Boolean =
            YoloPostProcessor.isTwoOutputBoxAndScoresDetector(shape0, shape1)

        internal fun generateEfficientDetAnchors(inputWidth: Int, inputHeight: Int): Array<FloatArray> =
            YoloPostProcessor.generateEfficientDetAnchors(inputWidth, inputHeight)

        internal fun decodeEfficientDetTwoOutputs(
            scores: Array<FloatArray>,
            boxes: Array<FloatArray>,
            anchors: Array<FloatArray>,
            numClasses: Int,
            scoreThreshold: Float,
            allowedClassIndices: Set<Int> = emptySet()
        ): List<FloatArray> = YoloPostProcessor.decodeEfficientDetTwoOutputs(
            scores, boxes, anchors, numClasses, scoreThreshold, allowedClassIndices
        )

        internal fun nmsMultiClasse(
            boxes: List<FloatArray>,
            iouMesmaClasse: Float = 0.45f,
            iouEntreClasses: Float = 0.85f
        ): List<FloatArray> = YoloPostProcessor.nmsMultiClasse(boxes, iouMesmaClasse, iouEntreClasses)

        internal fun extrairTaskMetadadosUltralytics(textoAscii: String): String? =
            TfliteMetadataExtractor.extrairTaskMetadadosUltralytics(textoAscii)

        internal fun extrairTaskDeArquivo(file: File): String? =
            TfliteMetadataExtractor.extrairTaskDeArquivo(file)

        internal fun parseLabelsDeTextoOuYaml(conteudo: String, nomeArquivo: String = ""): List<String> =
            TfliteMetadataExtractor.parseLabelsDeTextoOuYaml(conteudo, nomeArquivo)

        internal fun extrairLabelsMetadadosUltralytics(textoAscii: String): List<String> =
            TfliteMetadataExtractor.extrairLabelsMetadadosUltralytics(textoAscii)

        internal fun refinarClasseDoencaPorMorfologiaCor(
            classIdx: Int,
            probBest: Float,
            probClass0: Float,
            pixels: IntArray,
            width: Int,
            height: Int,
            x1Tensor: Float,
            y1Tensor: Float,
            x2Tensor: Float,
            y2Tensor: Float,
            probClass1: Float = 0f,
            probClass3: Float = 0f
        ): Int = CacaoDiseaseHeuristics.refinarClasseDoencaPorMorfologiaCor(
            classIdx, probBest, probClass0, pixels, width, height,
            x1Tensor, y1Tensor, x2Tensor, y2Tensor, probClass1, probClass3
        )

        fun classificarRecorteDoencaCacau(bmp: Bitmap, rect: RectF): String =
            CacaoDiseaseHeuristics.classificarRecorteDoencaCacau(bmp, rect)

        fun extractLabelsFromFile(file: File): List<String> =
            TfliteMetadataExtractor.extractLabelsFromFile(file)
    }
}