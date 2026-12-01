package com.bm.structure.format

import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper

/**
 * 把结构结果渲染成 JSON。
 *
 * schema：
 * ```json
 * {
 *   "fileName": "a.pdf",
 *   "pageCount": 2,
 *   "lineCount": 3,
 *   "charCount": 12,
 *   "costMs": 123,
 *   "pages": [
 *     { "page": 1, "widthPt": 595.0, "heightPt": 842.0,
 *       "lines": [ { "text": "姓名：张三", "box": {"x":0.1,"y":0.2,"w":0.3,"h":0.02} } ] }
 *   ]
 * }
 * ```
 * includeBox=false 时每行只保留 text。
 */
@Component
class JsonFormatter(private val mapper: ObjectMapper) {

    fun format(doc: PdfStructure, includeBox: Boolean = true, pretty: Boolean = true): String {
        val pages = doc.pages.map { page ->
            buildMap {
                put("page", page.page)
                put("widthPt", page.widthPt)
                put("heightPt", page.heightPt)
                if (!page.markdown.isNullOrBlank()) put("markdown", page.markdown)
                put(
                    "lines",
                    page.lines.map { line ->
                        buildMap {
                            put("text", line.text)
                            if (includeBox && line.box != null) {
                                put(
                                    "box",
                                    mapOf(
                                        "x" to line.box.x,
                                        "y" to line.box.y,
                                        "w" to line.box.w,
                                        "h" to line.box.h,
                                    ),
                                )
                            }
                            if (!line.cells.isNullOrEmpty()) put("cells", line.cells)
                            if (line.headingLevel != null) put("headingLevel", line.headingLevel)
                        }
                    },
                )
            }
        }
        val root = buildMap {
            put("fileName", doc.fileName)
            put("pageCount", doc.pageCount)
            put("lineCount", doc.lineCount)
            put("charCount", doc.charCount)
            put("costMs", doc.costMs)
            put("pages", pages)
        }
        return if (pretty) {
            mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root)
        } else {
            mapper.writeValueAsString(root)
        }
    }
}
