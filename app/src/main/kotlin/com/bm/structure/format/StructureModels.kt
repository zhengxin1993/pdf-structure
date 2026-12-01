package com.bm.structure.format

/**
 * PDF 结构化输出的统一数据模型。
 *
 * 一次提取的结果与输出格式无关：先得到 [PdfStructure]，再由 MarkdownFormatter / JsonFormatter 渲染。
 * 坐标统一为 0~1 的归一化比例，原点在页面左上角。
 */

/** 归一化坐标框：x/y/w/h 都是 0~1 的比例，原点在页面左上角。 */
data class Box4(val x: Float, val y: Float, val w: Float, val h: Float)

/**
 * 结构里的一行文字；[box] 是该行在页面上的位置。
 *
 * [cells] 不为空表示这行来自表格，按列拆好的单元格；Markdown 会还原成表格。
 * [headingLevel] 不为空表示标题（1/2/3），Markdown 会还原成对应层级的标题。
 * 这两个字段只用于 Markdown 渲染，JSON 输出保持 text/box 的精简结构。
 */
data class StructureLine(
    val text: String,
    val box: Box4? = null,
    val cells: List<String>? = null,
    val headingLevel: Int? = null,
)

/** 一页的结构。 */
data class PageStructure(
    val page: Int,
    val widthPt: Float,
    val heightPt: Float,
    val lines: List<StructureLine>,
    /** PP-Structure 直接产出的页面 Markdown（含表格），为空时由 [lines] 渲染。 */
    val markdown: String? = null,
)

/** 整份 PDF 的结构。 */
data class PdfStructure(
    val fileName: String,
    val pageCount: Int,
    val lineCount: Int,
    val charCount: Int,
    /** 提取耗时（扫描件要跑 OCR，秒级） */
    val costMs: Long,
    val pages: List<PageStructure>,
)

/** 提取选项，由接口查询参数覆盖 application.yml 里的默认值。 */
data class ExtractOptions(
    val includeBox: Boolean = true,
    /** 0 = 不截断 */
    val maxLinesPerPage: Int = 0,
)
