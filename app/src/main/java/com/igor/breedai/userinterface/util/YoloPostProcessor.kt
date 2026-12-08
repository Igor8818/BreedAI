package com.igor.breedai.userinterface.util

import android.graphics.RectF
import org.tensorflow.lite.DataType
import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Parâmetros geométricos do Letterbox isomórfico para projeção direta e inversa
 * entre as dimensões originais da imagem e o tensor de entrada do modelo.
 */
internal data class LetterboxGeometry(
    val scale: Float,
    val newWidth: Int,
    val newHeight: Int,
    val padX: Float,
    val padY: Float
)

/**
 * Utilitários puros de pós-processamento para tensores YOLO raw, YOLO End2End NMS,
 * EfficientDet/SSD 2-saídas, dequantização, geometria Letterbox, IoU e NMS multi-classe.
 */
internal object YoloPostProcessor {

    fun computeLetterboxGeometry(
        imgWidth: Float,
        imgHeight: Float,
        inputWidth: Int,
        inputHeight: Int
    ): LetterboxGeometry {
        val scale = min(inputWidth.toFloat() / imgWidth, inputHeight.toFloat() / imgHeight)
        val newW = round(imgWidth * scale).toInt().coerceAtLeast(1)
        val newH = round(imgHeight * scale).toInt().coerceAtLeast(1)
        val padX = (inputWidth - newW) / 2f
        val padY = (inputHeight - newH) / 2f
        return LetterboxGeometry(scale, newW, newH, padX, padY)
    }

    fun mapTensorBoxToImageRect(
        x1Tensor: Float,
        y1Tensor: Float,
        x2Tensor: Float,
        y2Tensor: Float,
        padX: Float,
        padY: Float,
        scale: Float,
        imgW: Float,
        imgH: Float
    ): RectF? {
        val left = ((x1Tensor - padX) / scale).coerceIn(0f, imgW)
        val top = ((y1Tensor - padY) / scale).coerceIn(0f, imgH)
        val right = ((x2Tensor - padX) / scale).coerceIn(0f, imgW)
        val bottom = ((y2Tensor - padY) / scale).coerceIn(0f, imgH)
        return if (right <= left || bottom <= top) null else RectF(left, top, right, bottom)
    }

    fun copiarSaidaPlanaParaMatriz(
        buffer: ByteBuffer,
        dataType: DataType,
        dim1: Int,
        dim2: Int,
        dest: Array<FloatArray>,
        quantScale: Float = 1f,
        quantZeroPoint: Int = 0,
        scratchBytes: ByteArray? = null,
        scratchFloats: FloatArray? = null
    ) {
        if (dim1 <= 0 || dim2 <= 0) return
        buffer.rewind()
        val total = dim1 * dim2
        if (dataType == DataType.UINT8 || dataType == DataType.INT8) {
            val bytes = if (scratchBytes != null && scratchBytes.size >= total) scratchBytes else ByteArray(total)
            buffer.get(bytes, 0, total)
            val isUint8 = dataType == DataType.UINT8
            var offset = 0
            for (r in 0 until dim1) {
                val row = dest[r]
                for (c in 0 until dim2) {
                    val b = bytes[offset++]
                    val q = if (isUint8) (b.toInt() and 0xFF) else b.toInt()
                    row[c] = (q - quantZeroPoint) * quantScale
                }
            }
        } else {
            val floats = if (scratchFloats != null && scratchFloats.size >= total) scratchFloats else FloatArray(total)
            buffer.asFloatBuffer().get(floats, 0, total)
            var offset = 0
            for (r in 0 until dim1) {
                System.arraycopy(floats, offset, dest[r], 0, dim2)
                offset += dim2
            }
        }
    }

    fun buildQuantLutForParams(
        type: DataType,
        rawScale: Float,
        zp: Int
    ): ByteArray? {
        if (type != DataType.UINT8 && type != DataType.INT8) return null
        val qMin = if (type == DataType.UINT8) 0 else -128
        val qMax = if (type == DataType.UINT8) 255 else 127

        if (rawScale <= 0f || (type == DataType.UINT8 && rawScale in 0.99f..1.01f && zp == 0)) {
            return ByteArray(256) { v ->
                val q = if (type == DataType.UINT8) v else (v - 128)
                q.toByte()
            }
        }

        val minFloat = (qMin - zp) * rawScale
        val maxFloat = (qMax - zp) * rawScale
        val isSignedNormalized = minFloat < -0.25f && maxFloat <= 2.5f
        val isRaw255Range = !isSignedNormalized && maxFloat > 10f

        return ByteArray(256) { v ->
            val real = when {
                isSignedNormalized -> (v / 127.5f) - 1.0f
                isRaw255Range -> v.toFloat()
                else -> v / 255f
            }
            (real / rawScale + zp).roundToInt().coerceIn(qMin, qMax).toByte()
        }
    }

    fun decodeYoloRawCandidates(
        out: Array<FloatArray>,
        numAnchors: Int,
        numClasses: Int,
        transposed: Boolean,
        inputWidth: Int,
        inputHeight: Int,
        scoreThreshold: Float,
        hasObjectness: Boolean = false,
        minBoxNorm: Float = 0.004f
    ): List<FloatArray> {
        if (numAnchors <= 0 || numClasses <= 0) return emptyList()
        val lastIdx = numAnchors - 1
        val midIdx = numAnchors / 2
        val classOffset = if (hasObjectness) 5 else 4

        fun readVal(coordOrClass: Int, anchor: Int): Float =
            if (transposed) out[coordOrClass][anchor] else out[anchor][coordOrClass]

        val sampleIndices = LinkedHashSet<Int>(68).apply {
            add(0)
            add(midIdx)
            add(lastIdx)
            val step = max(1, numAnchors / 64)
            var idx = 0
            while (idx < numAnchors) {
                add(idx)
                idx += step
            }
        }

        var maxSampleCoord = 0f
        var minSampleScore = Float.MAX_VALUE
        var maxSampleScore = -Float.MAX_VALUE
        for (idx in sampleIndices) {
            for (coord in 0..3) {
                val cv = readVal(coord, idx)
                if (cv > maxSampleCoord) maxSampleCoord = cv
            }
            if (hasObjectness) {
                val ov = readVal(4, idx)
                if (ov < minSampleScore) minSampleScore = ov
                if (ov > maxSampleScore) maxSampleScore = ov
            }
            for (c in 0 until numClasses) {
                val v = readVal(classOffset + c, idx)
                if (v < minSampleScore) minSampleScore = v
                if (v > maxSampleScore) maxSampleScore = v
            }
        }
        val coordsArePixels = maxSampleCoord > 2.0f
        val scaleX = if (coordsArePixels) 1f / inputWidth.coerceAtLeast(1).toFloat() else 1f
        val scaleY = if (coordsArePixels) 1f / inputHeight.coerceAtLeast(1).toFloat() else 1f
        val needsSigmoid = minSampleScore < -0.001f || maxSampleScore > 1.001f

        val candidates = mutableListOf<FloatArray>()
        for (i in 0 until numAnchors) {
            val prob: Float
            var bestClass = 0
            val probClass0: Float

            if (hasObjectness) {
                val rawObj = readVal(4, i)
                val objProb = if (needsSigmoid) sigmoidFn(rawObj) else rawObj.coerceIn(0f, 1f)
                if (objProb < scoreThreshold) continue

                var bestClsRaw = -Float.MAX_VALUE
                for (c in 0 until numClasses) {
                    val s = readVal(5 + c, i)
                    if (s > bestClsRaw) {
                        bestClsRaw = s
                        bestClass = c
                    }
                }
                val clsProb = if (needsSigmoid) sigmoidFn(bestClsRaw) else bestClsRaw.coerceIn(0f, 1f)
                prob = (objProb * clsProb).coerceIn(0f, 1f)
                if (prob < scoreThreshold) continue
                val rawC0 = readVal(5, i)
                val c0Prob = if (needsSigmoid) sigmoidFn(rawC0) else rawC0.coerceIn(0f, 1f)
                probClass0 = (objProb * c0Prob).coerceIn(0f, 1f)
            } else {
                var rawScore = -Float.MAX_VALUE
                val rawClass0 = readVal(4, i)
                for (c in 0 until numClasses) {
                    val s = readVal(4 + c, i)
                    if (s > rawScore) {
                        rawScore = s
                        bestClass = c
                    }
                }
                prob = if (needsSigmoid) sigmoidFn(rawScore) else rawScore.coerceIn(0f, 1f)
                if (prob < scoreThreshold) continue
                probClass0 = if (needsSigmoid) sigmoidFn(rawClass0) else rawClass0.coerceIn(0f, 1f)
            }

            val normCx = readVal(0, i) * scaleX
            val normCy = readVal(1, i) * scaleY
            val normW = readVal(2, i) * scaleX
            val normH = readVal(3, i) * scaleY

            if (normW > minBoxNorm && normH > minBoxNorm &&
                normW < 0.98f && normH < 0.98f &&
                normCx > 0.002f && normCy > 0.002f &&
                normCx < 0.998f && normCy < 0.998f
            ) {
                if (numClasses == 4 && !hasObjectness) {
                    val p0 = if (needsSigmoid) sigmoidFn(readVal(4, i)) else readVal(4, i).coerceIn(0f, 1f)
                    val p1 = if (needsSigmoid) sigmoidFn(readVal(5, i)) else readVal(5, i).coerceIn(0f, 1f)
                    val p2 = if (needsSigmoid) sigmoidFn(readVal(6, i)) else readVal(6, i).coerceIn(0f, 1f)
                    val p3 = if (needsSigmoid) sigmoidFn(readVal(7, i)) else readVal(7, i).coerceIn(0f, 1f)
                    candidates.add(floatArrayOf(normCx, normCy, normW, normH, prob, bestClass.toFloat(), p0, p1, p2, p3))
                } else {
                    candidates.add(floatArrayOf(normCx, normCy, normW, normH, prob, bestClass.toFloat(), probClass0))
                }
            }
        }
        return candidates
    }

    fun decodeYoloEnd2EndNms(
        out: Array<FloatArray>,
        numRows: Int,
        inputWidth: Int,
        inputHeight: Int,
        scoreThreshold: Float
    ): List<FloatArray> {
        if (numRows <= 0) return emptyList()
        val mid = numRows / 2
        val last = numRows - 1
        var maxSampleCoord = maxOf(
            out[0][2], out[0][3],
            out[mid][2], out[mid][3],
            out[last][2], out[last][3]
        )
        for (i in 0 until numRows) {
            if (out[i][4] > 0.005f) {
                maxSampleCoord = maxOf(maxSampleCoord, out[i][2], out[i][3])
            }
        }
        val coordsArePixels = maxSampleCoord > 2.0f
        val scaleX = if (coordsArePixels) 1f / inputWidth.coerceAtLeast(1).toFloat() else 1f
        val scaleY = if (coordsArePixels) 1f / inputHeight.coerceAtLeast(1).toFloat() else 1f

        val candidates = mutableListOf<FloatArray>()
        for (i in 0 until numRows) {
            val x1 = (out[i][0] * scaleX).coerceIn(0f, 1f)
            val y1 = (out[i][1] * scaleY).coerceIn(0f, 1f)
            val x2 = (out[i][2] * scaleX).coerceIn(0f, 1f)
            val y2 = (out[i][3] * scaleY).coerceIn(0f, 1f)
            val score = out[i][4]
            val cls = out[i][5].toInt().coerceAtLeast(0)

            val w = x2 - x1
            val h = y2 - y1
            if (score >= scoreThreshold && w > 0.004f && h > 0.004f && w < 0.99f && h < 0.99f) {
                val cx = (x1 + x2) / 2f
                val cy = (y1 + y2) / 2f
                candidates.add(floatArrayOf(cx, cy, w, h, score.coerceIn(0f, 1f), cls.toFloat(), score))
            }
        }
        return candidates
    }

    fun isTwoOutputBoxAndScoresDetector(shape0: IntArray, shape1: IntArray): Boolean {
        if (shape0.size != 3 || shape1.size != 3) return false
        if (shape0[0] != 1 || shape1[0] != 1) return false
        if (shape0[1] != shape1[1] || shape0[1] < 100) return false
        return (shape0[2] == 4 && shape1[2] >= 1) || (shape1[2] == 4 && shape0[2] >= 1)
    }

    fun generateEfficientDetAnchors(inputWidth: Int, inputHeight: Int): Array<FloatArray> {
        val wIn = inputWidth.coerceAtLeast(32).toFloat()
        val hIn = inputHeight.coerceAtLeast(32).toFloat()
        val sq2 = sqrt(2.0).toFloat()
        val invSq2 = (1.0 / sqrt(2.0)).toFloat()
        val aspects = arrayOf(
            1.0f to 1.0f,
            sq2 to invSq2,
            invSq2 to sq2
        )
        val list = ArrayList<FloatArray>(20000)
        for (level in 3..7) {
            val stride = 1 shl level
            val gridH = (inputHeight + stride - 1) / stride
            val gridW = (inputWidth + stride - 1) / stride
            val baseSize = 3.0f * stride
            for (y in 0 until gridH) {
                val yc = (y + 0.5f) * stride / hIn
                for (x in 0 until gridW) {
                    val xc = (x + 0.5f) * stride / wIn
                    for (o in 0..2) {
                        val octScale = 2.0.pow(o / 3.0).toFloat()
                        val s = baseSize * octScale
                        for ((arW, arH) in aspects) {
                            val ah = (s * arH) / hIn
                            val aw = (s * arW) / wIn
                            list.add(floatArrayOf(ah, aw, yc, xc))
                        }
                    }
                }
            }
        }
        return list.toTypedArray()
    }

    fun decodeEfficientDetTwoOutputs(
        scores: Array<FloatArray>,
        boxes: Array<FloatArray>,
        anchors: Array<FloatArray>,
        numClasses: Int,
        scoreThreshold: Float,
        allowedClassIndices: Set<Int> = emptySet()
    ): List<FloatArray> {
        val n = min(scores.size, min(boxes.size, anchors.size))
        if (n <= 0 || numClasses <= 0) return emptyList()

        val indicesToCheck = if (allowedClassIndices.isNotEmpty()) {
            allowedClassIndices.filter { it in 0 until numClasses }.toIntArray()
        } else {
            IntArray(numClasses) { it }
        }
        if (indicesToCheck.isEmpty()) return emptyList()

        var minSampleScore = Float.MAX_VALUE
        var maxSampleScore = -Float.MAX_VALUE
        val step = max(1, n / 64)
        var sIdx = 0
        while (sIdx < n) {
            val row = scores[sIdx]
            val cols = min(numClasses, row.size)
            for (c in 0 until cols) {
                val v = row[c]
                if (v < minSampleScore) minSampleScore = v
                if (v > maxSampleScore) maxSampleScore = v
            }
            sIdx += step
        }
        val needsSigmoid = minSampleScore < -0.001f || maxSampleScore > 1.001f
        val rawMin = if (needsSigmoid) {
            -ln((1.0 / scoreThreshold.coerceIn(0.01f, 0.99f)) - 1.0).toFloat()
        } else {
            0f
        }

        val candidates = mutableListOf<FloatArray>()
        for (i in 0 until n) {
            val sRow = scores[i]
            var bestClass = indicesToCheck[0]
            var bestRaw = -Float.MAX_VALUE
            for (c in indicesToCheck) {
                if (c < sRow.size) {
                    val v = sRow[c]
                    if (v > bestRaw) {
                        bestRaw = v
                        bestClass = c
                    }
                }
            }
            if (needsSigmoid && bestRaw < rawMin) continue
            val prob = if (needsSigmoid) sigmoidFn(bestRaw) else bestRaw.coerceIn(0f, 1f)
            if (prob < scoreThreshold) continue

            val a = anchors[i]
            val b = boxes[i]
            val yc = (b[0] / 10f) * a[0] + a[2]
            val xc = (b[1] / 10f) * a[1] + a[3]
            val h = exp((b[2] / 5f).coerceIn(-10f, 10f).toDouble()).toFloat() * a[0]
            val w = exp((b[3] / 5f).coerceIn(-10f, 10f).toDouble()).toFloat() * a[1]

            val x1 = (xc - w / 2f).coerceIn(0f, 1f)
            val y1 = (yc - h / 2f).coerceIn(0f, 1f)
            val x2 = (xc + w / 2f).coerceIn(0f, 1f)
            val y2 = (yc + h / 2f).coerceIn(0f, 1f)
            val cw = x2 - x1
            val ch = y2 - y1
            if (cw > 0.004f && ch > 0.004f) {
                candidates.add(floatArrayOf((x1 + x2) / 2f, (y1 + y2) / 2f, cw, ch, prob, bestClass.toFloat(), prob))
            }
        }
        return candidates
    }

    fun nmsMultiClasse(
        boxes: List<FloatArray>,
        iouMesmaClasse: Float = 0.45f,
        iouEntreClasses: Float = 0.85f
    ): List<FloatArray> {
        val sorted = boxes.sortedByDescending { it[4] }.toMutableList()
        val result = mutableListOf<FloatArray>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            result.add(best)
            val bestCls = best[5].toInt()
            sorted.removeAll { other ->
                val thresh = if (other[5].toInt() == bestCls) iouMesmaClasse else iouEntreClasses
                iouCaixas(best, other) > thresh
            }
        }
        return result
    }

    fun iouCaixas(a: FloatArray, b: FloatArray): Float {
        val ax1 = a[0] - a[2] / 2f; val ay1 = a[1] - a[3] / 2f
        val ax2 = a[0] + a[2] / 2f; val ay2 = a[1] + a[3] / 2f
        val bx1 = b[0] - b[2] / 2f; val by1 = b[1] - b[3] / 2f
        val bx2 = b[0] + b[2] / 2f; val by2 = b[1] + b[3] / 2f
        val inter = max(0f, min(ax2, bx2) - max(ax1, bx1)) * max(0f, min(ay2, by2) - max(ay1, by1))
        val union = (ax2 - ax1) * (ay2 - ay1) + (bx2 - bx1) * (by2 - by1) - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun iouRect(a: RectF, b: RectF): Float {
        val inter = max(0f, min(a.right, b.right) - max(a.left, b.left)) *
            max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val areaA = max(0f, a.width()) * max(0f, a.height())
        val areaB = max(0f, b.width()) * max(0f, b.height())
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    private fun sigmoidFn(x: Float) = (1f / (1f + exp(-x.toDouble()))).toFloat()
}
