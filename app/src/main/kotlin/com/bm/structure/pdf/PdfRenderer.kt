package com.bm.structure.pdf

import com.bm.structure.vision.Img
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.springframework.stereotype.Service

/**
 * PDF -> 位图。
 *
 * 用 PDFBox 自带的光栅化（Sambox 之上的纯 Java 实现）：不依赖 pdfium、不依赖系统库，
 * 一台机器上没有装任何 PDF 工具也能跑。渲染质量在这条链路上够用——OCR 只看字形轮廓，
 * PDFBox 的抗锯齿已经能把「体/休」「手/于」这类细节笔画画清楚。
 */
@Service
class PdfRenderer {

    /** 一页的渲染结果。[img] 是像素图，尺寸单位 pt 与像素比例由 [scale] 表示。 */
    data class PageImage(
        val index: Int,
        val img: Img,
        val widthPt: Float,
        val heightPt: Float,
        val scale: Float,
        val rotation: Int,
    )

    /**
     * 逐页渲染并回调，一次只在内存里留一页。
     * 返回总页数，`maxPages > 0` 时只渲染前 [maxPages] 页。
     */
    fun render(bytes: ByteArray, dpi: Float, maxPages: Int = 0, onPage: (PageImage) -> Unit): Int {
        Loader.loadPDF(bytes).use { doc: PDDocument ->
            val total = doc.numberOfPages
            val limit = if (maxPages > 0) minOf(maxPages, total) else total
            val renderer = PDFRenderer(doc)
            for (i in 0 until limit) {
                val page = doc.getPage(i)
                val media = page.mediaBox
                val bi = renderer.renderImageWithDPI(i, dpi, ImageType.RGB)
                onPage(
                    PageImage(
                        index = i,
                        img = Img.of(bi),
                        widthPt = media.width,
                        heightPt = media.height,
                        scale = dpi / 72f,
                        rotation = (page.rotation % 360 + 360) % 360,
                    ),
                )
            }
            return total
        }
    }
}
