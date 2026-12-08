package com.igor.breedai.userinterface.util

import android.content.Context
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.Normalizer
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.min

/**
 * Extrator de metadados, rótulos e diagnóstico estrutural de modelos TensorFlow Lite (.tflite).
 * Suporta pacotes ZIP embutidos (TFLite Metadata), FlatBuffers Ultralytics (names / task) e arquivos YAML/TXT.
 */
internal object TfliteMetadataExtractor {

    fun isTfliteFlatBuffer(bytes: ByteArray): Boolean {
        return bytes.size >= 8 && String(bytes, 4, 4, Charsets.US_ASCII) == "TFL3"
    }

    fun extrairLabelsDeAsset(context: Context, assetName: String): List<String> {
        return try {
            val targetFile = File(context.cacheDir, assetName)
            val assetFd = try { context.assets.openFd(assetName) } catch (_: Exception) { null }
            val assetLen = assetFd?.length ?: -1L
            assetFd?.close()
            if (!targetFile.exists() || (assetLen > 0L && targetFile.length() != assetLen)) {
                context.assets.open(assetName).use { input ->
                    FileOutputStream(targetFile).use { output -> input.copyTo(output) }
                }
            }
            extractLabelsFromFile(targetFile)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun inspecionarModeloArquivo(file: File): ObjectDetectorHelper.ModelInspectionReport {
        if (!file.exists() || file.length() < 16L) {
            return ObjectDetectorHelper.ModelInspectionReport(
                compativel = false,
                arquiteturaResumo = "Arquivo inválido",
                detalhesTecnicos = "Arquivo vazio ou muito pequeno.",
                avisoUsuario = "Este arquivo não contém um modelo TensorFlow Lite válido.",
                numClasses = 0,
                labelsExtraidas = emptyList()
            )
        }
        val header = ByteArray(8)
        try {
            RandomAccessFile(file, "r").use { it.readFully(header) }
        } catch (_: Exception) {
            return ObjectDetectorHelper.ModelInspectionReport(
                compativel = false,
                arquiteturaResumo = "Erro de leitura",
                detalhesTecnicos = "Falha ao ler cabeçalho.",
                avisoUsuario = "Não foi possível ler o arquivo selecionado.",
                numClasses = 0,
                labelsExtraidas = emptyList()
            )
        }
        if (!isTfliteFlatBuffer(header)) {
            return ObjectDetectorHelper.ModelInspectionReport(
                compativel = false,
                arquiteturaResumo = "Formato inválido",
                detalhesTecnicos = "Assinatura TFL3 ausente.",
                avisoUsuario = "O arquivo não é um modelo TensorFlow Lite (.tflite) válido (assinatura TFL3 ausente).",
                numClasses = 0,
                labelsExtraidas = emptyList()
            )
        }

        val labelsExtraidas = extractLabelsFromFile(file)
        val taskExtraida = extrairTaskDeArquivo(file)
        if (taskExtraida == "pose") {
            return ObjectDetectorHelper.ModelInspectionReport(
                compativel = false,
                arquiteturaResumo = "Modelo de pontos-chave (Pose)",
                detalhesTecnicos = "Task pose",
                avisoUsuario = "Este modelo detecta pontos-chave (pose) e não caixas de objetos. Exporte um modelo de detecção ou segmentação.",
                numClasses = 0,
                labelsExtraidas = labelsExtraidas
            )
        }
        var interp: Interpreter? = null
        return try {
            interp = Interpreter(file, Interpreter.Options().apply { setNumThreads(2) })
            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape()
            val inType = inTensor.dataType()
            val ehNhwc = inShape.size == 4 && inShape[3] == 3
            val ehNchw = inShape.size == 4 && inShape[1] == 3 && inShape[3] > 3
            if ((!ehNhwc && !ehNchw) || (inType != DataType.FLOAT32 && inType != DataType.UINT8 && inType != DataType.INT8)) {
                return ObjectDetectorHelper.ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Entrada incompatível",
                    detalhesTecnicos = "Input ${inShape.toList()} $inType",
                    avisoUsuario = "Modelo incompatível com câmera RGB: entrada esperada [1, H, W, 3] ou [1, 3, H, W] FLOAT32/UINT8/INT8, mas o modelo espera ${inShape.toList()} ($inType).",
                    numClasses = 0,
                    labelsExtraidas = labelsExtraidas
                )
            }

            val numOutputs = interp.outputTensorCount
            val inResumo = if (ehNchw) "${inShape[2]}x${inShape[3]} NCHW $inType" else "${inShape[1]}x${inShape[2]} $inType"
            val isTwoOutSsd = numOutputs == 2 && YoloPostProcessor.isTwoOutputBoxAndScoresDetector(
                interp.getOutputTensor(0).shape(),
                interp.getOutputTensor(1).shape()
            )
            if (numOutputs >= 4 || isTwoOutSsd) {
                val labelsValidas = labelsExtraidas.filter { it != "???" && it.isNotBlank() }
                val prefixoArch = if (isTwoOutSsd) "SSD / EfficientDet" else "SSD"
                return ObjectDetectorHelper.ModelInspectionReport(
                    compativel = true,
                    arquiteturaResumo = "Modelo pronto para uso",
                    detalhesTecnicos = "$prefixoArch ($inResumo) • ${labelsValidas.size} classes nos metadados",
                    avisoUsuario = if (labelsValidas.isEmpty()) {
                        "Compatível com a câmera, mas não trouxe nomes prontos. Escreva abaixo o que deseja contar."
                    } else {
                        "Compatível! Encontramos ${labelsValidas.size} tipos de itens que você pode marcar/desmarcar abaixo."
                    },
                    numClasses = labelsValidas.size.coerceAtLeast(1),
                    labelsExtraidas = labelsExtraidas
                )
            }

            val outShape = interp.getOutputTensor(0).shape()
            val outType = interp.getOutputTensor(0).dataType()
            if (outShape.size == 2) {
                return ObjectDetectorHelper.ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Modelo incompatível para contagem",
                    detalhesTecnicos = "Classificador puro ${outShape.toList()}",
                    avisoUsuario = "Este arquivo apenas dá um nome para a foto inteira e não consegue localizar nem contar frutos separados. Envie um modelo de detecção de objetos.",
                    numClasses = outShape[1],
                    labelsExtraidas = labelsExtraidas
                )
            }

            var segMaskChannels = 0
            if (numOutputs == 2) {
                val outShape1 = interp.getOutputTensor(1).shape()
                if (outShape1.size == 4) {
                    segMaskChannels = when {
                        outShape1[3] in 1..128 && outShape1[1] > 8 -> outShape1[3]
                        outShape1[1] in 1..128 && outShape1[3] > 8 -> outShape1[1]
                        else -> 32
                    }
                }
            }

            val isEnd2End = numOutputs == 1 && outShape.size == 3 && outShape[2] == 6 && outShape[1] in 1..1000
            val isYoloRawTransposed = outShape.size == 3 && outShape[1] in 5..400 && outShape[2] > outShape[1]
            val isYoloRawNormal = outShape.size == 3 && outShape[2] in 5..400 && outShape[1] > outShape[2]

            if (!isEnd2End && !isYoloRawTransposed && !isYoloRawNormal) {
                return ObjectDetectorHelper.ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Formato não compatível",
                    detalhesTecnicos = "Saída ${outShape.toList()} ($outType)",
                    avisoUsuario = "Este modelo usa um formato que não marca caixas na câmera (ex.: saída incompatível).",
                    numClasses = 0,
                    labelsExtraidas = labelsExtraidas
                )
            }

            val totalChannels = when {
                isYoloRawTransposed -> outShape[1]
                isYoloRawNormal -> outShape[2]
                else -> 0
            }
            val numAnchors = when {
                isYoloRawTransposed -> outShape[2]
                isYoloRawNormal -> outShape[1]
                else -> outShape[1]
            }
            val extraChannels = when {
                segMaskChannels > 0 && totalChannels > 4 + segMaskChannels -> segMaskChannels
                taskExtraida == "obb" && totalChannels > 5 -> 1
                else -> 0
            }
            val hasObj = !isEnd2End && extraChannels == 0 && taskExtraida != "obb" && (
                (labelsExtraidas.isNotEmpty() && totalChannels == 5 + labelsExtraidas.size) ||
                (numAnchors in setOf(25200, 6300, 10647, 15120) && labelsExtraidas.isEmpty() && totalChannels == 6)
            )

            val numClasses = when {
                isEnd2End -> labelsExtraidas.size.coerceAtLeast(1)
                else -> (totalChannels - (if (hasObj) 5 else 4) - extraChannels).coerceAtLeast(1)
            }
            val archNome = when {
                isEnd2End -> "YOLO End2End NMS"
                segMaskChannels > 0 -> "YOLO Segmentação (Caixas)"
                taskExtraida == "obb" -> "YOLO OBB"
                hasObj -> "YOLOv5 (Objectness)"
                else -> "YOLO Raw"
            }
            val avisoLabels = when {
                labelsExtraidas.isEmpty() && numClasses > 1 ->
                    "Modelo compatível com $numClasses categorias, mas sem os nomes salvos no arquivo — informe os $numClasses nomes abaixo para separar na planilha."
                labelsExtraidas.isEmpty() ->
                    "Modelo pronto para contar (1 categoria). Escreva abaixo o nome do objeto (ex: fruto, espiga, planta)."
                else ->
                    "Compatível e pronto para uso! Identificamos ${labelsExtraidas.size} categoria(s) automaticamente."
            }
            ObjectDetectorHelper.ModelInspectionReport(
                compativel = true,
                arquiteturaResumo = "Modelo pronto para uso",
                detalhesTecnicos = "$archNome • Entrada $inResumo • Saída $outType • $numClasses classe(s)",
                avisoUsuario = avisoLabels,
                numClasses = numClasses,
                labelsExtraidas = labelsExtraidas
            )
        } catch (e: Exception) {
            ObjectDetectorHelper.ModelInspectionReport(
                compativel = false,
                arquiteturaResumo = "Falha ao inicializar modelo",
                detalhesTecnicos = e.message?.take(140) ?: "Erro desconhecido",
                avisoUsuario = "Não foi possível abrir o modelo no interpretador TFLite: ${e.message?.take(120) ?: "arquivo incompatível"}",
                numClasses = 0,
                labelsExtraidas = labelsExtraidas
            )
        } finally {
            interp?.close()
        }
    }

    fun resolverRotuloPorIndice(
        classIdx: Int,
        numClasses: Int,
        modelLabels: List<String>,
        customLabels: List<String>,
        fallbackDefault: String,
        modelPath: String = ""
    ): String {
        if (modelLabels.isNotEmpty()) {
            val hasLeadingPlaceholder = modelLabels.firstOrNull() == "???"
            val efetivoIdx = if (hasLeadingPlaceholder) classIdx + 1 else classIdx
            val candidato = modelLabels.getOrNull(efetivoIdx)?.trim()
            if (!candidato.isNullOrEmpty() && candidato != "???") {
                return candidato
            }
        }

        val ehDoencaCacau = numClasses == 4 && CacaoDiseaseHeuristics.isModeloDoencaCacau(modelPath, modelLabels, customLabels)
        if (ehDoencaCacau) {
            val especificos = customLabels.filter { lbl ->
                val low = lbl.trim().lowercase()
                low.isNotEmpty() && low != "cacau" && low != "fruto" && low != "objeto"
            }
            if (especificos.size >= 4) {
                especificos.getOrNull(classIdx)?.let { return it }
            }
            CacaoDiseaseHeuristics.DEFAULT_4CLASS_DOENCA_LABELS.getOrNull(classIdx)?.let { return it }
        }

        if (numClasses > 1) {
            customLabels.getOrNull(classIdx)?.takeIf { it.isNotBlank() }?.let { return it }
            return "classe_$classIdx"
        }

        customLabels.firstOrNull { it.isNotBlank() }?.let { return it }
        return fallbackDefault.ifBlank { "objeto" }
    }

    private fun normalizarChaveLabel(s: String): String {
        val nfd = Normalizer.normalize(s.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return nfd.replace(Regex("\\p{M}+"), "")
    }

    fun labelEquivalente(a: String, b: String): Boolean {
        val na = normalizarChaveLabel(a)
        val nb = normalizarChaveLabel(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        val aliases = mapOf(
            "maca" to "apple",
            "apple" to "maca",
            "laranja" to "orange",
            "orange" to "laranja"
        )
        return aliases[na] == nb
    }

    fun extrairTaskMetadadosUltralytics(textoAscii: String): String? {
        val match = Regex("""(?im)\btask\s*:\s*['"]?(detect|segment|obb|classify|pose)['"]?""").find(textoAscii)
        return match?.groupValues?.get(1)?.lowercase(Locale.ROOT)
    }

    fun extrairTaskDeArquivo(file: File): String? {
        return try {
            val tamanho = file.length()
            val bytesLer = min(tamanho, 262_144L).toInt()
            if (bytesLer <= 16) return null
            val tail = ByteArray(bytesLer)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(tamanho - bytesLer)
                raf.readFully(tail)
            }
            extrairTaskMetadadosUltralytics(String(tail, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    fun parseLabelsDeTextoOuYaml(conteudo: String, nomeArquivo: String = ""): List<String> {
        val texto = conteudo.trim()
        if (texto.isEmpty()) return emptyList()

        val ehYaml = nomeArquivo.endsWith(".yaml", ignoreCase = true) ||
            nomeArquivo.endsWith(".yml", ignoreCase = true) ||
            Regex("""(?m)^\s*names\s*:""").containsMatchIn(texto)

        if (ehYaml) {
            val dictLabels = extrairLabelsMetadadosUltralytics(texto)
            if (dictLabels.isNotEmpty()) return dictLabels

            val inlineListMatch = Regex("""(?m)^\s*names\s*:\s*\[([^\]]+)\]""").find(texto)
            if (inlineListMatch != null) {
                val itens = inlineListMatch.groupValues[1]
                    .split(",")
                    .map { it.trim().trim('\'', '"').trim() }
                    .filter { it.isNotEmpty() }
                if (itens.isNotEmpty()) return itens
            }

            val linhas = texto.lines()
            val idxNames = linhas.indexOfFirst { Regex("""^\s*names\s*:\s*(#.*)?$""").matches(it) }
            if (idxNames >= 0) {
                val pares = linkedMapOf<Int, String>()
                val listaSeq = mutableListOf<String>()
                for (i in (idxNames + 1) until linhas.size) {
                    val raw = linhas[i]
                    val trim = raw.trim()
                    if (trim.isEmpty() || trim.startsWith("#")) continue
                    if (!raw.startsWith(" ") && !raw.startsWith("\t") && !trim.startsWith("-")) break

                    val mMap = Regex("""^\s*(\d{1,3})\s*:\s*['"]?([^'"#\r\n]+?)['"]?\s*(?:#.*)?$""").find(raw)
                    if (mMap != null) {
                        val idx = mMap.groupValues[1].toIntOrNull()
                        val nome = mMap.groupValues[2].trim()
                        if (idx != null && nome.isNotEmpty()) pares[idx] = nome
                        continue
                    }
                    val mItem = Regex("""^\s*-\s*['"]?([^'"#\r\n]+?)['"]?\s*(?:#.*)?$""").find(raw)
                    if (mItem != null) {
                        val nome = mItem.groupValues[1].trim()
                        if (nome.isNotEmpty()) listaSeq.add(nome)
                    }
                }
                if (pares.isNotEmpty()) {
                    val maxIdx = pares.keys.maxOrNull() ?: 0
                    return (0..maxIdx).mapNotNull { pares[it] }
                }
                if (listaSeq.isNotEmpty()) return listaSeq
            }
        }

        return texto.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
    }

    fun extrairLabelsMetadadosUltralytics(textoAscii: String): List<String> {
        val idxNames = textoAscii.indexOf("names")
        val janela = if (idxNames >= 0) {
            textoAscii.substring(idxNames, min(textoAscii.length, idxNames + 8192))
        } else {
            textoAscii
        }
        val regexBloco = Regex("""\{([^{}]{3,4096})\}""")
        val parRegex = Regex("""['"]?(\d{1,3})['"]?\s*:\s*['"]([^'"]{1,80})['"]""")

        for (match in regexBloco.findAll(janela)) {
            val pares = mutableMapOf<Int, String>()
            parRegex.findAll(match.groupValues[1]).forEach { m ->
                val idx = m.groupValues[1].toIntOrNull()
                val nome = m.groupValues[2].trim()
                if (idx != null && idx in 0..200 && nome.isNotEmpty() && nome.none { it.isISOControl() }) {
                    pares[idx] = nome
                }
            }
            if (pares.isNotEmpty()) {
                val maxIdx = pares.keys.maxOrNull() ?: continue
                if (pares.size == maxIdx + 1 && pares.containsKey(0)) {
                    return (0..maxIdx).map { pares[it]!! }
                }
            }
        }
        return emptyList()
    }

    /**
     * Extrai rótulos (labelmap.txt / labels.txt) eventualmente embutidos nos metadados ZIP do .tflite.
     */
    fun extractLabelsFromFile(file: File): List<String> {
        val labels = mutableListOf<String>()
        try {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory &&
                        ImportadorPlanilhaUniversal.isSafeZipEntryName(entry.name) &&
                        entry.name.contains("label", ignoreCase = true)
                    ) {
                        zip.getInputStream(entry).use { entryStream ->
                            val bytes = ImportadorPlanilhaUniversal.readZipEntryBounded(entryStream, 512 * 1024)
                            if (bytes != null) {
                                String(bytes, Charsets.UTF_8).lineSequence().forEach { line ->
                                    val trimmed = line.trim()
                                    if (trimmed.isNotEmpty()) labels.add(trimmed)
                                }
                            }
                        }
                        if (labels.isNotEmpty()) break
                    }
                }
            }
        } catch (_: Exception) {
            // Metadados opcionais (nem todo .tflite traz bloco ZIP anexado)
        }
        if (labels.isEmpty()) {
            try {
                val tamanho = file.length()
                val bytesLer = min(tamanho, 262_144L).toInt()
                if (bytesLer > 32) {
                    val tail = ByteArray(bytesLer)
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(tamanho - bytesLer)
                        raf.readFully(tail)
                    }
                    val tailText = String(tail, Charsets.UTF_8)
                    labels.addAll(extrairLabelsMetadadosUltralytics(tailText))
                }
            } catch (_: Exception) {
                // Metadados opcionais
            }
        }
        if (labels.isEmpty() && file.name.equals("detector_doenca.tflite", ignoreCase = true)) {
            labels.addAll(CacaoDiseaseHeuristics.DEFAULT_4CLASS_DOENCA_LABELS)
        }
        return labels
    }
}
