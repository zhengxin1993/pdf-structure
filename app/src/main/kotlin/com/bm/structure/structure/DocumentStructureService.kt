package com.bm.structure.structure

import com.bm.structure.format.Box4
import com.bm.structure.format.ExtractOptions
import com.bm.structure.format.PageStructure
import com.bm.structure.format.PdfStructure
import com.bm.structure.format.StructureLine
import com.bm.structure.pdf.PdfRenderer
import com.bm.structure.pdf.PdfTextLayer
import com.bm.structure.vision.Box
import com.bm.structure.vision.ModelStore
import com.bm.structure.vision.OcrEngine
import com.bm.structure.vision.PageAssembler
import com.bm.structure.vision.TableTransformer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.security.MessageDigest
import kotlin.system.measureTimeMillis

/**
 * PDF -> 结构化内容（纯 Java/Kotlin，无 Python）。
 *
 * 每页的处理链路：
 * ```
 * PDF ──PDFBox 渲染──> 位图 ─┬─ TATR 检测表格 ── TATR 还原行列 ──┐
 *                            └─ 文字层（电子文档）或 PP-OCR（扫描件）─┴─ 按坐标装订 ── Markdown
 * ```
 *
 * 表格用判别式模型（TATR，一次前向出几何框），文字用 PP-OCR（检测 + 识别），都跑在
 * ONNX Runtime 上。这样拼出来的每个字都能追到具体的 OCR 框和单元格，不像生成式模型
 * 那样可能凭空补字——病历里的数字错一个字符就是事故。
 */
@Service
class DocumentStructureService(
    private val renderer: PdfRenderer,
    private val textLayer: PdfTextLayer,
    private val tables: TableTransformer,
    private val ocr: OcrEngine,
    private val store: ModelStore,
    @Value("\${structure.dpi:200}") private val dpi: Float = 200f,
    /** auto：有文字层就用文字层；ocr：一律 OCR；layer：只用文字层（扫描件会得到空页） */
    @Value("\${structure.text-source:auto}") private val textSource: String = "auto",
    @Value("\${structure.table.enabled:true}") private val tableEnabled: Boolean = true,
    @Value("\${structure.table.threshold:0.5}") private val tableThreshold: Float = 0.5f,
    @Value("\${structure.max-lines-per-page:0}") private val defaultMaxLines: Int = 0,
    @Value("\${structure.cache-size:8}") private val cacheSize: Int = 8,
    @Value("\${structure.warmup:true}") private val warmup: Boolean = true,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val maxCached = cacheSize.coerceAtLeast(0)
    private val cache = object : LinkedHashMap<String, PdfStructure>(maxCached.coerceAtLeast(1), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PdfStructure>): Boolean = size > maxCached
    }

    fun extract(
        bytes: ByteArray,
        fileName: String,
        options: ExtractOptions = ExtractOptions(),
    ): PdfStructure {
        if (bytes.size < 4 || bytes[0] != '%'.code.toByte() || bytes[1] != 'P'.code.toByte() ||
            bytes[2] != 'D'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) {
            throw IllegalArgumentException("只支持 PDF 文件（文件内容不是 %PDF 头）")
        }
        val key = cacheKey(bytes, options)
        if (maxCached > 0) synchronized(cache) { cache[key] }?.let { return it }

        val limit = if (options.maxLinesPerPage > 0) options.maxLinesPerPage else defaultMaxLines
        val layer = readTextLayer(bytes)
        val pages = ArrayList<PageStructure>()
        var pageCount = 0
        val cost = measureTimeMillis {
            pageCount = renderer.render(bytes, dpi) { page ->
                pages.add(processPage(page, layer.getOrNull(page.index), limit))
            }
        }

        val doc = PdfStructure(
            fileName = fileName,
            pageCount = pageCount,
            lineCount = pages.sumOf { it.lines.size },
            charCount = pages.sumOf { p -> p.lines.sumOf { it.text.length } },
            costMs = cost,
            pages = pages,
        )
        if (maxCached > 0) synchronized(cache) { cache[key] = doc }
        log.info("解析完成：{}（{} 页，{} ms，{} 行）", fileName, pageCount, cost, doc.lineCount)
        return doc
    }

    /** 单页：取文字 -> 找表 -> 装订。 */
    private fun processPage(page: PdfRenderer.PageImage, layer: PdfTextLayer.PageText?, limit: Int): PageStructure {
        val img = page.img
        val words = selectWords(img, layer, page.rotation, page.scale)

        val tableBoxes = if (tableEnabled) {
            tables.detectTables(img, tableThreshold).filter { it.w > 40 && it.h > 20 }
        } else {
            emptyList()
        }

        val blocks = ArrayList<Block>()
        val lines = ArrayList<StructureLine>()

        for (tb in tableBoxes) {
            // 结构模型跑在向外扩过的裁图上，它给出的坐标要平移回页面坐标
            val ox = tb.x1 - TABLE_PAD
            val oy = tb.y1 - TABLE_PAD
            val crop = img.crop(tb.expand(TABLE_PAD))
            val struct = tables.structure(crop).map { it.copy(box = it.box.shift(ox, oy)) }
            // 只把表格范围内的词交给装订：几何兜底（取最近行列）对表外的词是灾难
            val inTable = words.filter { tb.contains(it.box.cx, it.box.cy) }
            val grid = PageAssembler.buildGrid(tb, struct, inTable) ?: continue
            blocks.add(Block(tb.y1, tb.h, grid.markdown))
            grid.rows.forEachIndexed { i, cells ->
                lines.add(
                    StructureLine(
                        text = cells.filter { it.isNotBlank() }.joinToString(" ").trim(),
                        box = norm(grid.rowBoxes.getOrNull(i) ?: tb, img.w, img.h),
                        cells = cells.map { it.trim() },
                    ),
                )
            }
        }

        val outside = words.filter { w -> tableBoxes.none { it.contains(w.box.cx, w.box.cy) } }
        val textLines = PageAssembler.groupLines(outside).filter { it.text.isNotBlank() }
        // 正文字高取 25 分位而不是中位数：标题行本身也是样本，会把中位数抬上去，导致标题判不出来
        val heights = textLines.map { it.box.h }.sorted()
        val bodyH = if (heights.isEmpty()) 0f else heights[(heights.size * 0.25).toInt().coerceIn(0, heights.size - 1)]
        for (line in textLines) {
            val heading = bodyH > 0 && line.box.h >= bodyH * 1.5f && line.text.length <= 40
            val text = if (heading) "### ${line.text}" else line.text
            blocks.add(Block(line.box.y1, line.box.h, text))
            lines.add(
                StructureLine(
                    text = line.text,
                    box = norm(line.box, img.w, img.h),
                    headingLevel = if (heading) 3 else null,
                ),
            )
        }

        val ordered = lines.sortedBy { it.box?.y ?: 1f }
        return PageStructure(
            page = page.index + 1,
            widthPt = page.widthPt,
            heightPt = page.heightPt,
            lines = if (limit > 0) ordered.take(limit) else ordered,
            markdown = renderBlocks(blocks).ifBlank { null },
        )
    }

    /**
     * 文字来源：电子文档用文字层（精确、免费），扫描件走 OCR。
     * 旋转页的文字层坐标与渲染结果不是简单翻转，直接退回 OCR，避免拼出乱序表格。
     */
    private fun selectWords(
        img: com.bm.structure.vision.Img,
        layer: PdfTextLayer.PageText?,
        rotation: Int,
        scale: Float,
    ): List<OcrEngine.Word> {
        if (textSource != "ocr" && layer != null && rotation == 0) {
            val words = textLayer.toWords(layer, img, scale)
            if (words.isNotEmpty()) return words
            // 文字层为空 = 扫描件（图片 PDF），转 OCR
        }
        return ocr.read(img)
    }

    /** 按纵坐标把块串起来：表格单独成块，文字行之间按行距决定硬换行还是分段。 */
    private fun renderBlocks(blocks: List<Block>): String {
        val sb = StringBuilder()
        var prev: Block? = null
        for (b in blocks.sortedBy { it.top }) {
            if (b.markdown.isBlank()) continue
            val isTable = b.markdown.startsWith("|")
            val prevTable = prev?.let { it.markdown.startsWith("|") } ?: false
            if (prev != null) {
                val gap = b.top - prev.top - prev.h
                if (isTable || prevTable) sb.append('\n')
                else if (gap > prev.h * 0.8f) sb.append('\n')
                // 行内换行：两个空格 + 换行，Markdown 会渲染成硬换行而不是把两行并成一段
                else sb.append("  \n")
            }
            sb.append(b.markdown.trim())
            prev = b
        }
        return sb.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun readTextLayer(bytes: ByteArray): List<PdfTextLayer.PageText> {
        if (textSource == "ocr") return emptyList()
        return try {
            textLayer.extract(bytes)
        } catch (e: Exception) {
            // 文字层坏了不影响主流程，退回 OCR 即可
            log.warn("读取 PDF 文字层失败，改用 OCR：{}", e.message)
            emptyList()
        }
    }

    /** 像素框 -> 归一化框（原点左上）。 */
    private fun norm(box: Box, w: Int, h: Int): Box4 {
        val x = (box.x1 / w).coerceIn(0f, 1f)
        val y = (box.y1 / h).coerceIn(0f, 1f)
        val r = (box.x2 / w).coerceIn(0f, 1f)
        val b = (box.y2 / h).coerceIn(0f, 1f)
        return Box4(x, y, (r - x).coerceAtLeast(0f), (b - y).coerceAtLeast(0f))
    }

    fun clearCache() = synchronized(cache) { cache.clear() }

    /** 页面与运维用的状态：模型会话是否就绪、缓存条数。 */
    fun status(): Map<String, Any> = store.status() + mapOf(
        "cachedDocuments" to synchronized(cache) { cache.size },
        "dpi" to dpi,
        "textSource" to textSource,
        "tables" to tableEnabled,
    )

    /** 启动后异步预热 ONNX 会话：加载 240 MB 权重不该让第一个真实请求来等。 */
    @EventListener(ApplicationReadyEvent::class)
    fun warmUp() {
        if (!warmup) return
        Thread {
            try {
                store.warmUp()
            } catch (e: Exception) {
                log.warn("模型预热失败（不影响启动，首次解析会重试）：{}", e.message)
            }
        }.apply { name = "onnx-warmup"; isDaemon = true }.start()
    }

    private fun cacheKey(bytes: ByteArray, options: ExtractOptions): String {
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return "$hex:${options.maxLinesPerPage}"
    }

    private data class Block(val top: Float, val h: Float, val markdown: String)

    private companion object {
        /** 表格裁图外扩：贴边切会丢掉最外圈框线，TATR 会把首列/末行判错。 */
        const val TABLE_PAD = 8f
    }
}
