package com.bm.structure.pdf

import com.bm.structure.vision.Img
import com.bm.structure.vision.OcrEngine
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.springframework.stereotype.Service

/**
 * PDF 文字层：把每页的文字取成带坐标的 token。
 *
 * 电子文档（Word 导出、电子发票等）的文字层是**精确的**，用它比 OCR 更准也更快，
 * 所以链路里优先取文字层，只有扫描件（token 为空）才走 OCR。两者在这里统一成同样的
 * 「词 + 框」结构，后续的表格装订完全不用区分来源。
 */
@Service
class PdfTextLayer {

    /** 文字 token，PDF 坐标（单位 pt，原点左下）。 */
    data class Token(val text: String, val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    data class PageText(
        val index: Int,
        val widthPt: Float,
        val heightPt: Float,
        val rotation: Int,
        val tokens: List<Token>,
    )

    fun extract(bytes: ByteArray): List<PageText> {
        Loader.loadPDF(bytes).use { doc: PDDocument ->
            val stripper = TokenStripper()
            stripper.getText(doc)
            return (0 until doc.numberOfPages).map { i ->
                val page = doc.getPage(i)
                val media = page.mediaBox
                PageText(i, media.width, media.height, (page.rotation % 360 + 360) % 360, stripper.tokens(i))
            }
        }
    }

    /**
     * 文字层 token -> 像素坐标的词，与 OCR 结果同构。
     * PDF 原点在左下，图像原点在左上，纵向要翻转。
     *
     * 旋转页（/Rotate 90 等）的坐标变换与渲染结果不是简单翻转，这里直接返回空，
     * 让调用方回退到 OCR，避免用错位的文字拼出乱序表格。
     */
    fun toWords(page: PageText, img: Img, scale: Float): List<OcrEngine.Word> {
        if (page.rotation != 0 || page.tokens.isEmpty()) return emptyList()
        return page.tokens.mapNotNull { t ->
            val x1 = t.x0 * scale
            val x2 = t.x1 * scale
            val y1 = (page.heightPt - t.y1) * scale
            val y2 = (page.heightPt - t.y0) * scale
            if (x2 - x1 < 1f || y2 - y1 < 1f) return@mapNotNull null
            val clamped = com.bm.structure.vision.Box(
                x1.coerceIn(0f, img.w.toFloat()),
                y1.coerceIn(0f, img.h.toFloat()),
                x2.coerceIn(0f, img.w.toFloat()),
                y2.coerceIn(0f, img.h.toFloat()),
            )
            OcrEngine.Word(clamped, t.text, 1f)
        }
    }

    /** 按页收集 token。同一行被多次绘制（常见于表单）时按基线跳跃切成多段，避免行框横跨整页。 */
    private class TokenStripper : PDFTextStripper() {
        private val pages = mutableListOf<MutableList<Token>>()
        private var current = -1

        init {
            sortByPosition = false
        }

        override fun processPage(page: PDPage) {
            pages.add(mutableListOf())
            current = pages.lastIndex
            super.processPage(page)
        }

        fun tokens(i: Int): List<Token> = pages.getOrNull(i) ?: emptyList()

        override fun writeString(text: String, positions: List<TextPosition>) {
            if (positions.isEmpty() || text.isEmpty()) return
            if (positions.size != text.length) {
                // 连字 / 合成字形：位置索引对不上文本索引，整块收下
                add(text, positions, 0, positions.size)
                return
            }
            val (ax, ay) = advanceOf(positions[0])
            fun along(p: TextPosition) = p.textMatrix.translateX * ax + p.textMatrix.translateY * ay
            var start = 0
            var end = along(positions[0]) + positions[0].width
            for (k in 1 until positions.size) {
                val p = positions[k]
                val tol = maxOf(8f, 3f * p.height)
                val jump = along(p) - end
                if (jump > tol || jump < -tol) {
                    add(text.substring(start, k), positions, start, k)
                    start = k
                    end = along(p) + p.width
                } else {
                    end = maxOf(end, along(p) + p.width)
                }
            }
            if (start < positions.size) add(text.substring(start), positions, start, positions.size)
        }

        /** 基线方向单位向量（支持旋转文字）。 */
        private fun advanceOf(p: TextPosition): Pair<Float, Float> {
            val m = p.textMatrix
            val len = kotlin.math.hypot(m.scaleX, m.shearY)
            return if (len < 1e-4f) 1f to 0f else m.scaleX / len to m.shearY / len
        }

        /** 取一段字符的外接框；四角按基线方向与法向投影，旋转文字也能框住。 */
        private fun add(piece: String, positions: List<TextPosition>, from: Int, to: Int) {
            if (to <= from || piece.isBlank()) return
            var x0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var y1 = -Float.MAX_VALUE
            for (k in from until to) {
                val p = positions[k]
                val (ux, uy) = advanceOf(p)
                val vx = -uy
                val vy = ux
                val ox = p.textMatrix.translateX
                val oy = p.textMatrix.translateY
                val desc = -DESCENT_FACTOR * p.height
                for (a in floatArrayOf(0f, p.width)) {
                    for (b in floatArrayOf(desc, p.height)) {
                        val px = ox + a * ux + b * vx
                        val py = oy + a * uy + b * vy
                        if (px < x0) x0 = px
                        if (px > x1) x1 = px
                        if (py < y0) y0 = py
                        if (py > y1) y1 = py
                    }
                }
            }
            pages[current].add(Token(piece, x0, y0, x1, y1))
        }

        private companion object {
            const val DESCENT_FACTOR = 0.25f
        }
    }
}
