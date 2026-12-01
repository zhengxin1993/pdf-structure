package com.bm.structure.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path

/**
 * PP-OCR 的检测 + 识别，全部在 JVM 内跑 ONNX。
 *
 * 检测（DBNet）出文本框，后处理要自己在 Java 里做：概率图二值化 -> 连通域 -> 按面积/周长外扩；
 * 识别（CRNN + CTC）要求输入补零到 320 宽，这是 Paddle 的预处理约定，少这一步会把
 * `/`、`1` 这类窄字符整段吞掉。
 */
@Component
class OcrEngine(
    private val store: ModelStore,
    @Value("\${structure.ocr.det-limit:1600}") private val detLimit: Int = 1600,
    @Value("\${structure.ocr.min-score:0.30}") private val minScore: Float = 0.30f,
    /** v5：mobile 识别模型（快，单页约 0.7 s）；v5-server：server 识别模型（慢约 3 倍，笔画细节更准） */
    @Value("\${structure.ocr.rec-model:v5-server}") private val recModel: String = "v5-server",
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** 识别出的一个词/一行文字。[box] 是输入图上的像素坐标。 */
    data class Word(val box: Box, val text: String, val score: Float)

    private val dict: Array<String> by lazy {
        val file = store.root.resolve(ModelStore.OCR_DICT)
        Files.readAllLines(file).filter { it.isNotEmpty() }.toTypedArray()
    }

    /** 识别模型在模型包里的相对路径，由配置决定。 */
    val recModelPath: String
        get() = if (recModel.equals("v5-server", ignoreCase = true) || recModel.equals("server", true)) {
            ModelStore.OCR_REC_SERVER
        } else {
            ModelStore.OCR_REC
        }

    fun read(img: Img): List<Word> = recognize(img, detect(img))

    /** 文本框检测。输入长边超过 [detLimit] 时等比缩小，模型对尺度不敏感但显存/内存敏感。 */
    fun detect(img: Img): List<Box> {
        val ratio = minOf(1.0, detLimit.toDouble() / maxOf(img.w, img.h))
        val rw = maxOf(32, (Math.round(img.w * ratio / 32) * 32).toInt())
        val rh = maxOf(32, (Math.round(img.h * ratio / 32) * 32).toInt())
        val rs = img.resize(rw, rh)

        val plane = rw * rh
        val data = FloatArray(3 * plane)
        for (y in 0 until rh) {
            for (x in 0 until rw) {
                val p = rs.px[y * rw + x]
                val r = (p shr 16) and 255
                val g = (p shr 8) and 255
                val b = p and 255
                // PaddleOCR 训练时用 cv2 读图，通道是 BGR，这里保持一致
                data[y * rw + x] = (b / 255f - DET_MEAN[0]) / DET_STD[0]
                data[plane + y * rw + x] = (g / 255f - DET_MEAN[1]) / DET_STD[1]
                data[2 * plane + y * rw + x] = (r / 255f - DET_MEAN[2]) / DET_STD[2]
            }
        }

        val session = store.session(ModelStore.OCR_DET)
        val inputName = session.inputNames.first()
        OnnxTensor.createTensor(store.env, FloatBuffer.wrap(data), longArrayOf(1, 3, rh.toLong(), rw.toLong()))
            .use { t ->
                session.run(mapOf(inputName to t)).use { res ->
                    val prob = res.get(0).value as Array<Array<Array<FloatArray>>>
                    return dbPostProcess(prob[0][0], rw, rh, img.w, img.h)
                }
            }
    }

    /** 批量识别。每张裁图单独跑一次前向（宽度不同，批不起来）。 */
    fun recognize(img: Img, boxes: List<Box>): List<Word> {
        if (boxes.isEmpty()) return emptyList()
        val session = store.session(recModelPath)
        val inputName = session.inputNames.first()
        val words = ArrayList<Word>(boxes.size)
        for (b0 in boxes) {
            // 裁图要留边：紧贴字形切会把「手」的第一笔切掉，被读成「于」
            val padY = maxOf(2f, b0.h * 0.10f)
            val padX = maxOf(2f, b0.h * 0.06f)
            val b = Box(
                maxOf(0f, b0.x1 - padX), maxOf(0f, b0.y1 - padY),
                minOf(img.w.toFloat(), b0.x2 + padX), minOf(img.h.toFloat(), b0.y2 + padY),
            )
            val crop = img.crop(b)
            if (crop.w < 2 || crop.h < 2) continue
            val rw0 = maxOf(16, Math.round(REC_H.toDouble() * crop.w / crop.h).toInt())
            val rs = crop.resize(rw0, REC_H)
            // Paddle 的识别输入固定补零到 320 宽
            val nw = maxOf(320, rw0)
            val plane = REC_H * nw
            val data = FloatArray(3 * plane)
            for (y in 0 until REC_H) {
                for (x in 0 until rw0) {
                    val p = rs.px[y * rw0 + x]
                    val r = (p shr 16) and 255
                    val g = (p shr 8) and 255
                    val bl = p and 255
                    data[y * nw + x] = (bl / 255f - 0.5f) / 0.5f
                    data[plane + y * nw + x] = (g / 255f - 0.5f) / 0.5f
                    data[2 * plane + y * nw + x] = (r / 255f - 0.5f) / 0.5f
                }
            }
            OnnxTensor.createTensor(store.env, FloatBuffer.wrap(data), longArrayOf(1, 3, REC_H.toLong(), nw.toLong()))
                .use { t ->
                    session.run(mapOf(inputName to t)).use { res ->
                        val out = res.get(0).value as Array<Array<FloatArray>>
                        val decoded = ctcDecode(out[0])
                        if (decoded.text.isNotEmpty() && decoded.score >= minScore) {
                            words.add(Word(b, decoded.text, decoded.score))
                        }
                    }
                }
        }
        if (log.isDebugEnabled) {
            val worst = words.sortedBy { it.score }.take(8)
                .joinToString("，") { "${it.text}:${"%.2f".format(it.score)}" }
            log.debug("识别 {} 词，置信度最低的 8 个：{}", words.size, worst)
        }
        return words
    }

    /** DB 后处理：概率二值化 -> 8 邻域连通域 -> 按面积/周长算外扩距离。 */
    private fun dbPostProcess(prob: Array<FloatArray>, rw: Int, rh: Int, ow: Int, oh: Int): List<Box> {
        val bin = BooleanArray(rw * rh)
        for (y in 0 until rh) for (x in 0 until rw) bin[y * rw + x] = prob[y][x] > BIN_THRESH

        val label = IntArray(rw * rh) { -1 }
        val stack = IntArray(rw * rh)
        val boxes = ArrayList<Box>()
        var cur = 0
        for (start in 0 until rw * rh) {
            if (!bin[start] || label[start] >= 0) continue
            var sp = 0
            stack[sp++] = start
            label[start] = cur
            var minX = rw
            var minY = rh
            var maxX = 0
            var maxY = 0
            var area = 0
            var sumP = 0.0
            while (sp > 0) {
                val idx = stack[--sp]
                val y = idx / rw
                val x = idx % rw
                area++
                sumP += prob[y][x]
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx < 0 || ny < 0 || nx >= rw || ny >= rh) continue
                        val ni = ny * rw + nx
                        if (bin[ni] && label[ni] < 0) {
                            label[ni] = cur
                            stack[sp++] = ni
                        }
                    }
                }
            }
            cur++
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (bw < 3 || bh < 3) continue
            if (sumP / area < BOX_THRESH) continue
            val perim = 2.0 * (bw + bh)
            val dist = area * UNCLIP / maxOf(1.0, perim)
            val sx = ow.toFloat() / rw
            val sy = oh.toFloat() / rh
            boxes.add(
                Box(
                    (minX - dist.toFloat()) * sx, (minY - dist.toFloat()) * sy,
                    (maxX + 1 + dist.toFloat()) * sx, (maxY + 1 + dist.toFloat()) * sy,
                ),
            )
        }
        // 按行读：先上后下，同一行内先左后右
        return boxes.sortedWith(
            compareBy<Box> { Math.round(it.cy / 16f) }.thenBy { it.x1 },
        )
    }

    private data class Decoded(val text: String, val score: Float)

    /** CTC 贪心解码：去掉 blank（下标 0）与连续重复，分数取输出字符的平均置信度。 */
    private fun ctcDecode(logits: Array<FloatArray>): Decoded {
        val sb = StringBuilder()
        var prev = -1
        var sum = 0f
        var n = 0
        for (step in logits) {
            var best = 0
            for (i in 1 until step.size) if (step[i] > step[best]) best = i
            if (best != 0 && best != prev) {
                val ch = charOf(best)
                if (ch.isNotEmpty()) {
                    sb.append(ch)
                    sum += step[best]
                    n++
                }
            }
            prev = best
        }
        return Decoded(sb.toString(), if (n == 0) 0f else sum / n)
    }

    private fun charOf(idx: Int): String {
        if (idx == 0) return ""
        val d = dict
        return if (idx - 1 < d.size) d[idx - 1] else " "
    }

    companion object {
        private const val REC_H = 48
        private const val BIN_THRESH = 0.3f
        private const val BOX_THRESH = 0.55f
        private const val UNCLIP = 1.6

        private val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }
}
