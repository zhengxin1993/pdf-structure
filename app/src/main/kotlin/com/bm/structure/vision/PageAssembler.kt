package com.bm.structure.vision

import com.bm.structure.vision.TableTransformer.Companion.LABEL_COLUMN
import com.bm.structure.vision.TableTransformer.Companion.LABEL_COLUMN_HEADER
import com.bm.structure.vision.TableTransformer.Companion.LABEL_PROJECTED_ROW_HEADER
import com.bm.structure.vision.TableTransformer.Companion.LABEL_ROW

/**
 * 把「网格几何」和「词」装订成表格。
 *
 * TATR 给的是行列框，PP-OCR 给的是词框，两者只靠坐标对齐：词心落在第 r 行第 c 列就归到那个单元格。
 * 这层是纯几何运算，不含任何模型，改起来最自由。
 */
object PageAssembler {

    /** 一张已装订好的表格。[rows] 是逐行的单元格文本，[markdown] 可直接拼进页面。 */
    data class Grid(
        val box: Box,
        val rowBoxes: List<Box>,
        val colCount: Int,
        val rows: List<List<String>>,
        val markdown: String,
    ) {
        val rowCount: Int get() = rows.size
    }

    /** 一行普通文字（表格之外的标题、说明、页脚）。 */
    data class TextLine(val box: Box, val text: String)

    /**
     * 表格装订。
     *
     * [tableBox] 是表格在页面上的位置，[struct] 是 TATR 给出的行列框（**已换算到页面坐标**），
     * [words] 是整页的词（页面坐标）。三者同一坐标系，纯几何匹配。
     */
    fun buildGrid(tableBox: Box, struct: List<TableTransformer.Det>, words: List<OcrEngine.Word>): Grid? {
        val rows = coverEdges(
            pick(struct, setOf(LABEL_ROW, LABEL_PROJECTED_ROW_HEADER), horizontal = true),
            tableBox, horizontal = true,
        )
        val cols = coverEdges(
            pick(struct, setOf(LABEL_COLUMN, LABEL_COLUMN_HEADER), horizontal = false),
            tableBox, horizontal = false,
        )
        if (rows.isEmpty() || cols.isEmpty()) return null

        val nr = rows.size
        val nc = cols.size
        val cells = MutableList(nr) { MutableList(nc) { StringBuilder() } }

        for (w in words) {
            if (w.text.isBlank()) continue
            // 先按「中心点落在行列带内」精确匹配；落不进去（合并单元格、跨行文字）就取最近的一行一列，
            // 否则这类词会被整段丢掉——表里最要紧的数字往往正好在这样的格里
            val ri = rows.indexOfFirst { w.box.cy >= it.y1 - 4 && w.box.cy <= it.y2 + 4 }.takeIf { it >= 0 }
                ?: nearest(rows, w.box.cy, vertical = true) ?: continue
            val ci = cols.indexOfFirst { w.box.cx >= it.x1 - 4 && w.box.cx <= it.x2 + 4 }.takeIf { it >= 0 }
                ?: nearest(cols, w.box.cx, vertical = false) ?: continue
            val sb = cells[ri][ci]
            if (sb.isNotEmpty() && needsSpace(sb.last(), w.text)) sb.append(' ')
            sb.append(w.text)
        }

        // Markdown 表达不了合并单元格，被合并的行会让某些列整列为空。
        // 这类空列并到左边最近的实列上，比留一堆空竖线可读得多。
        val hits = IntArray(nc) { c -> (0 until nr).count { cells[it][c].isNotEmpty() } }
        val keep = (0 until nc).filter { hits[it] > 0 }
        if (keep.isEmpty()) return null
        val merged = (0 until nr).map { r ->
            keep.map { c -> cells[r][c].toString().trim().replace("|", "\\|") }
        }

        val md = StringBuilder()
        md.append("| ").append(merged[0].joinToString(" | ")).append(" |\n")
        md.append("|").append(" --- |".repeat(keep.size)).append("\n")
        for (r in 1 until nr) md.append("| ").append(merged[r].joinToString(" | ")).append(" |\n")

        return Grid(tableBox, rows, keep.size, merged, md.toString())
    }

    /** 中心点落在空隙里时取最近的一条带，但距离超过一条带的 0.6 倍就不认——否则会把邻行的字吃进来。 */
    private fun nearest(bands: List<Box>, v: Float, vertical: Boolean): Int? {
        var best = -1
        var bestD = Float.MAX_VALUE
        for ((i, b) in bands.withIndex()) {
            val d = if (vertical) {
                when {
                    v < b.y1 -> b.y1 - v
                    v > b.y2 -> v - b.y2
                    else -> 0f
                }
            } else {
                when {
                    v < b.x1 -> b.x1 - v
                    v > b.x2 -> v - b.x2
                    else -> 0f
                }
            }
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        if (best < 0) return null
        val size = if (vertical) bands[best].h else bands[best].w
        return if (bestD <= size * 0.6f) best else null
    }

    /**
     * 补齐表格边缘缺的行/列。
     *
     * TATR 有时漏掉表头或带签名的末行（合并单元格多的地方最容易漏），这些行里的字就会无处可去。
     * 表格外框是可靠的，所以首尾若与最近的带差出半行以上，就用外框边界补一条。
     */
    private fun coverEdges(bands: List<Box>, table: Box, horizontal: Boolean): List<Box> {
        if (bands.isEmpty()) return bands
        val out = bands.toMutableList()
        val size = if (horizontal) out.map { it.h }.sorted()[out.size / 2] else out.map { it.w }.sorted()[out.size / 2]
        if (size <= 0f) return out
        if (horizontal) {
            val top = out.minOf { it.y1 }
            if (top - table.y1 > size * 0.6f && top - table.y1 < size * 3f) {
                out.add(Box(table.x1, table.y1, table.x2, top))
            }
            val bottom = out.maxOf { it.y2 }
            if (table.y2 - bottom > size * 0.6f && table.y2 - bottom < size * 3f) {
                out.add(Box(table.x1, bottom, table.x2, table.y2))
            }
            return out.sortedBy { it.cy }
        }
        val left = out.minOf { it.x1 }
        if (left - table.x1 > size * 0.6f && left - table.x1 < size * 3f) {
            out.add(Box(table.x1, table.y1, left, table.y2))
        }
        val right = out.maxOf { it.x2 }
        if (table.x2 - right > size * 0.6f && table.x2 - right < size * 3f) {
            out.add(Box(right, table.y1, table.x2, table.y2))
        }
        return out.sortedBy { it.cx }
    }

    /**
     * 剔除互相重叠的行/列。
     *
     * 模型会为同一位置同时给出「整列」和「列表头」两个框，只按同一根轴去重：
     * 行按纵向重叠、列按横向重叠——行与行之间横向是重叠的，混着判会把所有行并成一行。
     */
    private fun pick(
        struct: List<TableTransformer.Det>,
        classes: Set<Int>,
        horizontal: Boolean,
    ): List<Box> {
        val candidate = struct.filter { it.cls in classes }.sortedByDescending { it.score }
        val kept = ArrayList<Box>()
        for (d in candidate) {
            val dup = kept.any { k ->
                if (horizontal) {
                    val o = minOf(k.y2, d.box.y2) - maxOf(k.y1, d.box.y1)
                    o > 0.8f * minOf(k.h, d.box.h)
                } else {
                    val o = minOf(k.x2, d.box.x2) - maxOf(k.x1, d.box.x1)
                    o > 0.8f * minOf(k.w, d.box.w)
                }
            }
            if (!dup) kept.add(d.box)
        }
        return if (horizontal) kept.sortedBy { it.cy } else kept.sortedBy { it.cx }
    }

    /**
     * 把词按行聚起来（表格之外的文字），返回从上到下、从左到右的视觉行。
     * 判断同一行用「纵向重叠超过较矮者的 60%」，比固定容差抗字号变化。
     */
    fun groupLines(words: List<OcrEngine.Word>): List<TextLine> {
        if (words.isEmpty()) return emptyList()
        val sorted = words.sortedBy { it.box.cy }
        val lines = ArrayList<MutableList<OcrEngine.Word>>()
        for (w in sorted) {
            val last = lines.lastOrNull()
            val ref = last?.firstOrNull()
            if (ref != null) {
                val overlap = minOf(ref.box.y2, w.box.y2) - maxOf(ref.box.y1, w.box.y1)
                val minH = minOf(ref.box.h, w.box.h).coerceAtLeast(1f)
                if (overlap > 0.6f * minH) {
                    last.add(w)
                    continue
                }
            }
            lines.add(mutableListOf(w))
        }
        return lines.flatMap { row -> splitRow(row) }
    }

    /**
     * 同一水平线上把距过远的词断成多段。
     *
     * 发票、表单常见左右两栏并排：左边「纳税人识别号」右边一整段说明，按 y 聚成一行会把它们
     * 搅在一起。间距超过 2 倍字高时断开，两栏各成一段。
     */
    private fun splitRow(row: MutableList<OcrEngine.Word>): List<TextLine> {
        val ws = row.sortedBy { it.box.x1 }
        if (ws.isEmpty()) return emptyList()
        val groups = ArrayList<MutableList<OcrEngine.Word>>()
        var cur = mutableListOf(ws[0])
        var right = ws[0].box.x2
        for (w in ws.drop(1)) {
            val h = maxOf(cur.maxOf { it.box.h }, w.box.h)
            if (w.box.x1 - right > h * 2.0f) {
                groups.add(cur)
                cur = mutableListOf(w)
            } else {
                cur.add(w)
            }
            right = maxOf(right, w.box.x2)
        }
        groups.add(cur)
        return groups.map { g ->
            val sb = StringBuilder()
            for (w in g) {
                if (sb.isNotEmpty() && needsSpace(sb.last(), w.text)) sb.append(' ')
                sb.append(w.text)
            }
            val box = Box(
                g.minOf { it.box.x1 }, g.minOf { it.box.y1 },
                g.maxOf { it.box.x2 }, g.maxOf { it.box.y2 },
            )
            TextLine(box, sb.toString().trim())
        }
    }

    /**
     * 相邻两段是否要插空格：中文之间不插，西文单词之间插。
     * OCR 出来的词天然不带空格信息，只能靠字符类别判断。
     */
    fun needsSpace(prev: Char, next: String): Boolean {
        if (next.isEmpty()) return false
        val a = next[0]
        val prevAscii = prev.code in 33..126
        val nextAscii = a.code in 33..126
        return prevAscii && nextAscii && !Character.isWhitespace(prev) && !Character.isWhitespace(a)
    }
}
