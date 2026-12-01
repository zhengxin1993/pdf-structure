package com.bm.structure

import com.bm.structure.format.Box4
import com.bm.structure.format.JsonFormatter
import com.bm.structure.format.MarkdownFormatter
import com.bm.structure.format.PageStructure
import com.bm.structure.format.PdfStructure
import com.bm.structure.format.StructureLine
import com.bm.structure.pdf.PdfRenderer
import com.bm.structure.pdf.PdfTextLayer
import com.bm.structure.structure.DocumentStructureService
import com.bm.structure.vision.Box
import com.bm.structure.vision.ModelStore
import com.bm.structure.vision.OcrEngine
import com.bm.structure.vision.PageAssembler
import com.bm.structure.vision.TableTransformer
import com.bm.structure.vision.TableTransformer.Companion.LABEL_COLUMN
import com.bm.structure.vision.TableTransformer.Companion.LABEL_ROW
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 只测纯逻辑：格式化、文字层取词、表格装订。
 *
 * 不加载 ONNX 模型（模型包 240 MB，单元测试不该依赖它）——`tableEnabled=false` +
 * `textSource=layer` 时链路完全不碰推理，仍能验证「渲染 -> 取词 -> 排版」这一段。
 */
class StructurePipelineTest {

    /** 生成一份纯文字 PDF，不依赖任何测试资源文件。 */
    private fun textPdf(): ByteArray = PDDocument().use { doc ->
        doc.addPage(PDPage())
        PDPageContentStream(doc, doc.getPage(0)).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
            cs.newLineAtOffset(72f, 720f)
            cs.showText("Hello World")
            cs.endText()
            cs.beginText()
            cs.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
            cs.newLineAtOffset(72f, 690f)
            cs.showText("Second Line")
            cs.endText()
        }
        ByteArrayOutputStream().use { out -> doc.save(out); out.toByteArray() }
    }

    /** 不碰模型的 service：只走渲染 + 文字层。 */
    private fun offlineService(): DocumentStructureService {
        val store = ModelStore()
        return DocumentStructureService(
            renderer = PdfRenderer(),
            textLayer = PdfTextLayer(),
            tables = TableTransformer(store),
            ocr = OcrEngine(store),
            store = store,
            dpi = 150f,
            textSource = "layer",
            tableEnabled = false,
            warmup = false,
        )
    }

    @Test
    fun `extracts text lines with normalized boxes from pdf`() {
        val doc = offlineService().extract(textPdf(), "sample.pdf")
        assertEquals(1, doc.pageCount)
        assertTrue(doc.lines()["Hello World"] != null, "应提取到 Hello World 行")
        assertTrue(doc.lines()["Second Line"] != null, "应提取到 Second Line 行")
        val box = doc.pages[0].lines.first { it.text == "Hello World" }.box
        assertNotNull(box)
        assertTrue(box.x in 0f..1f && box.y in 0f..1f)
        assertTrue(doc.lineCount >= 2)
    }

    @Test
    fun `rejects non pdf bytes`() {
        val e = assertFailsWith<IllegalArgumentException> {
            offlineService().extract("not a pdf".toByteArray(), "fake.pdf")
        }
        assertTrue(e.message!!.contains("PDF"))
    }

    @Test
    fun `renders markdown with page heading`() {
        val sample = sample()
        val md = MarkdownFormatter.format(sample)
        assertTrue(md.startsWith("# sample.pdf"))
        assertTrue(md.contains("## 第 1 页"))
        assertTrue(md.contains("姓名：张三"))
        assertTrue(md.contains("## 第 2 页"))
        assertTrue(md.contains("（本页未提取到文字）"))
    }

    @Test
    fun `renders restored tables and headings in markdown`() {
        val doc = PdfStructure(
            fileName = "table.pdf",
            pageCount = 1,
            lineCount = 3,
            charCount = 30,
            costMs = 5,
            pages = listOf(
                PageStructure(
                    1, 595f, 842f,
                    listOf(
                        StructureLine("一、产品是什么", headingLevel = 2),
                        StructureLine("项目 说明", cells = listOf("项目", "说明")),
                        StructureLine("形态 本地部署", cells = listOf("形态", "本地部署的 Web 工作台")),
                    ),
                ),
            ),
        )
        val md = MarkdownFormatter.format(doc)
        assertTrue(md.contains("### 一、产品是什么"))
        assertTrue(md.contains("| 项目 | 说明 |"))
        assertTrue(md.contains("| --- | --- |"))
        assertTrue(md.contains("| 形态 | 本地部署的 Web 工作台 |"))
    }

    @Test
    fun `uses page markdown when provided`() {
        val doc = PdfStructure(
            fileName = "pp.pdf",
            pageCount = 1,
            lineCount = 1,
            charCount = 9,
            costMs = 1,
            pages = listOf(
                PageStructure(
                    1, 1190f, 1684f, emptyList(),
                    markdown = "| 项目 | 说明 |\n| --- | --- |\n| 形态 | 本地部署 |",
                ),
            ),
        )
        val md = MarkdownFormatter.format(doc)
        assertTrue(md.contains("| 项目 | 说明 |"))
        assertTrue(md.contains("| 形态 | 本地部署 |"))
    }

    @Test
    fun `renders json with and without boxes`() {
        val formatter = JsonFormatter(JsonMapper.builder().build())
        val withBox = formatter.format(sample(), includeBox = true, pretty = false)
        assertTrue(withBox.contains("\"box\""))
        assertTrue(withBox.contains("\"fileName\":\"sample.pdf\""))
        val noBox = formatter.format(sample(), includeBox = false, pretty = false)
        assertTrue(!noBox.contains("\"box\""))
        assertTrue(noBox.contains("\"text\":\"姓名：张三\""))
        val withCells = formatter.format(
            sample().copy(
                pages = listOf(
                    PageStructure(
                        1, 595f, 842f,
                        listOf(StructureLine("项目 说明", cells = listOf("项目", "说明"))),
                    ),
                ),
            ),
            includeBox = false,
            pretty = false,
        )
        assertTrue(withCells.contains("\"cells\":[\"项目\",\"说明\"]"))
    }

    @Test
    fun `assembles table grid from detected rows and columns`() {
        val table = Box(0f, 0f, 200f, 60f)
        val struct = listOf(
            TableTransformer.Det(LABEL_COLUMN, 0.99f, Box(0f, 0f, 100f, 60f)),
            TableTransformer.Det(LABEL_COLUMN, 0.99f, Box(100f, 0f, 200f, 60f)),
            TableTransformer.Det(LABEL_ROW, 0.99f, Box(0f, 0f, 200f, 30f)),
            TableTransformer.Det(LABEL_ROW, 0.99f, Box(0f, 30f, 200f, 60f)),
        )
        val words = listOf(
            OcrEngine.Word(Box(10f, 8f, 80f, 25f), "项目", 0.9f),
            OcrEngine.Word(Box(110f, 8f, 180f, 25f), "分值", 0.9f),
            OcrEngine.Word(Box(10f, 38f, 80f, 55f), "体温单", 0.9f),
            OcrEngine.Word(Box(110f, 38f, 180f, 55f), "15", 0.9f),
        )
        val grid = PageAssembler.buildGrid(table, struct, words)
        assertNotNull(grid)
        assertEquals(2, grid.rowCount)
        assertEquals(2, grid.colCount)
        assertEquals(listOf("项目", "分值"), grid.rows[0])
        assertEquals(listOf("体温单", "15"), grid.rows[1])
        assertTrue(grid.markdown.contains("| 项目 | 分值 |"))
        assertTrue(grid.markdown.contains("| 体温单 | 15 |"))
    }

    @Test
    fun `groups words into visual lines without spaces between cjk`() {
        val words = listOf(
            OcrEngine.Word(Box(10f, 10f, 40f, 30f), "体温", 0.9f),
            OcrEngine.Word(Box(42f, 10f, 72f, 30f), "单", 0.9f),
            OcrEngine.Word(Box(10f, 60f, 120f, 80f), "Total", 0.9f),
            OcrEngine.Word(Box(130f, 60f, 190f, 80f), "75", 0.9f),
        )
        val lines = PageAssembler.groupLines(words)
        assertEquals(2, lines.size)
        assertEquals("体温单", lines[0].text)
        assertEquals("Total 75", lines[1].text)
    }

    private fun PdfStructure.lines(): Map<String, StructureLine> =
        pages.flatMap { it.lines }.associateBy { it.text }

    private fun sample() = PdfStructure(
        fileName = "sample.pdf",
        pageCount = 2,
        lineCount = 2,
        charCount = 10,
        costMs = 12,
        pages = listOf(
            PageStructure(
                1, 595f, 842f,
                listOf(
                    StructureLine("姓名：张三", Box4(0.1f, 0.2f, 0.5f, 0.02f)),
                    StructureLine("# 不是标题", Box4(0.1f, 0.25f, 0.5f, 0.02f)),
                ),
            ),
            PageStructure(2, 595f, 842f, emptyList()),
        ),
    )
}
