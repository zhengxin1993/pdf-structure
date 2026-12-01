package com.bm.structure.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.springframework.stereotype.Component
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Table Transformer（TATR）：检测表格位置、还原表格内部的行列网格。
 *
 * 这是 DETR 系列的检测模型，一次前向就出结果，不做自回归解码，所以比生成式 VLM 快两个数量级；
 * 它只输出几何框，与语言无关，中文病历不需要额外适配。
 *
 * 两个模型：
 * - detection：整页 -> 表格外框（2 类：table / 无物体）
 * - structure：表格裁图 -> 列 / 行 / 列表头 / 跨列单元格（6 类）
 */
@Component
class TableTransformer(private val store: ModelStore) {

    /** 一次检测结果。[cls] 是模型标签下标，见 [LABEL_TABLE] 等常量。 */
    data class Det(val cls: Int, val score: Float, val box: Box)

    /**
     * 整页找表格，返回按阅读顺序（上到下）排好的外框。
     * 同一张表被多个 query 命中时用 IoU 抑制，避免重复处理。
     */
    fun detectTables(img: Img, threshold: Float = 0.5f): List<Box> {
        val dets = run(ModelStore.TATR_DET, img, threshold)
            .filter { it.cls == LABEL_TABLE }
            .sortedByDescending { it.score }
        val kept = ArrayList<Box>()
        for (d in dets) {
            if (kept.none { it.iou(d.box) > 0.5f }) kept.add(d.box)
        }
        return kept.sortedBy { it.y1 }
    }

    /** 在表格裁图里找行列。坐标是裁图局部坐标。 */
    fun structure(table: Img, threshold: Float = 0.5f): List<Det> = run(ModelStore.TATR_STRUCT, table, threshold)

    /**
     * 预处理 + 一次前向。
     *
     * 两个坑：
     * 1. 输出比 config.json 的 id2label 多一维，**no-object 排在最后**，必须循环到 `classes - 1`，
     *    否则 15 个 query 全部以 1.0 的 softmax 输出「无物体」，看着像检测成功其实是全错；
     * 2. 输入是等比例缩放 + 右下补黑（pixel_mask=0），不是拉伸，拉伸会让框位置整体偏移。
     */
    private fun run(modelPath: String, img: Img, threshold: Float): List<Det> {
        val scale = minOf(SIZE.toDouble() / img.w, SIZE.toDouble() / img.h)
        val nw = maxOf(1, Math.round(img.w * scale).toInt())
        val nh = maxOf(1, Math.round(img.h * scale).toInt())
        val rs = img.resize(nw, nh)

        val plane = SIZE * SIZE
        val pixel = FloatArray(3 * plane)
        val mask = LongArray(plane)
        for (y in 0 until nh) {
            for (x in 0 until nw) {
                val p = rs.px[y * nw + x]
                mask[y * SIZE + x] = 1L
                for (c in 0 until 3) {
                    val v = ((p shr (16 - 8 * c)) and 255) / 255f
                    pixel[c * plane + y * SIZE + x] = (v - MEAN[c]) / STD[c]
                }
            }
        }

        val session = store.session(modelPath)
        val env = store.env
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pixel), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
            .use { px ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(mask), longArrayOf(1, SIZE.toLong(), SIZE.toLong()))
                    .use { mk ->
                        session.run(mapOf("pixel_values" to px, "pixel_mask" to mk)).use { res ->
                            val logits = res.get("logits").get().value as Array<Array<FloatArray>>
                            val boxes = res.get("pred_boxes").get().value as Array<Array<FloatArray>>
                            val queries = logits[0].size
                            val classes = logits[0][0].size
                            val out = ArrayList<Det>()
                            for (q in 0 until queries) {
                                val row = logits[0][q]
                                var max = Float.NEGATIVE_INFINITY
                                for (c in 0 until classes) max = maxOf(max, row[c])
                                var sum = 0.0
                                for (c in 0 until classes) sum += Math.exp((row[c] - max).toDouble())
                                // 最后一类是 no-object
                                for (c in 0 until classes - 1) {
                                    val p = (Math.exp((row[c] - max).toDouble()) / sum).toFloat()
                                    if (p < threshold) continue
                                    val b = boxes[0][q]
                                    val cx = b[0] * img.w
                                    val cy = b[1] * img.h
                                    val bw = b[2] * img.w
                                    val bh = b[3] * img.h
                                    out.add(
                                        Det(
                                            c, p,
                                            Box(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2),
                                        ),
                                    )
                                }
                            }
                            return out.sortedByDescending { it.score }
                        }
                    }
            }
    }

    companion object {
        private const val SIZE = 800
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        const val LABEL_TABLE = 0
        const val LABEL_COLUMN = 1
        const val LABEL_ROW = 2
        const val LABEL_COLUMN_HEADER = 3
        const val LABEL_PROJECTED_ROW_HEADER = 4
        const val LABEL_SPANNING = 5
    }
}
