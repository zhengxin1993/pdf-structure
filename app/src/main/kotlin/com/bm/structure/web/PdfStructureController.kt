package com.bm.structure.web

import com.bm.structure.format.ExtractOptions
import com.bm.structure.format.JsonFormatter
import com.bm.structure.format.MarkdownFormatter
import com.bm.structure.structure.DocumentStructureService
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * PDF 结构化输出接口。
 *
 * - `POST /api/pdf/structure?format=json|md`  按格式返回
 * - `POST /api/pdf/structure/json`            固定返回 JSON
 * - `POST /api/pdf/structure/md`              固定返回 Markdown
 * - 任意接口加 `download=true` 则以附件形式下载 .json / .md 文件
 */
@RestController
@RequestMapping("/api/pdf/structure")
class PdfStructureController(
    private val structureService: DocumentStructureService,
    private val jsonFormatter: JsonFormatter,
) {

    /** 模型会话 / 缓存状态，便于页面与运维确认是否就绪。 */
    @GetMapping("/status")
    fun status(): Map<String, Any> = structureService.status()

    /** 清空解析结果缓存（换模型或调参后验证时用）。 */
    @DeleteMapping("/cache")
    fun clearCache(): Map<String, Any> {
        structureService.clearCache()
        return mapOf("cleared" to true)
    }

    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun structure(
        @RequestParam("file") file: MultipartFile,
        @RequestParam(defaultValue = "json") format: String,
        @RequestParam(required = false) includeBox: Boolean?,
        @RequestParam(required = false) maxLinesPerPage: Int?,
        @RequestParam(defaultValue = "true") pretty: Boolean,
        @RequestParam(defaultValue = "false") download: Boolean,
    ): ResponseEntity<String> {
        val kind = format.lowercase().removePrefix(".")
        if (kind != "json" && kind != "md" && kind != "markdown") {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "format 只支持 json 或 md")
        }
        return render(file, kind, includeBox, maxLinesPerPage, pretty, download)
    }

    @PostMapping("/json", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun json(
        @RequestParam("file") file: MultipartFile,
        @RequestParam(required = false) includeBox: Boolean?,
        @RequestParam(required = false) maxLinesPerPage: Int?,
        @RequestParam(defaultValue = "true") pretty: Boolean,
        @RequestParam(defaultValue = "false") download: Boolean,
    ): ResponseEntity<String> = render(file, "json", includeBox, maxLinesPerPage, pretty, download)

    @PostMapping("/md", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun markdown(
        @RequestParam("file") file: MultipartFile,
        @RequestParam(required = false) maxLinesPerPage: Int?,
        @RequestParam(defaultValue = "false") download: Boolean,
    ): ResponseEntity<String> = render(file, "md", null, maxLinesPerPage, true, download)

    private fun render(
        file: MultipartFile,
        kind: String,
        includeBox: Boolean?,
        maxLinesPerPage: Int?,
        pretty: Boolean,
        download: Boolean,
    ): ResponseEntity<String> {
        if (file.isEmpty) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "文件为空")
        val name = file.originalFilename?.ifBlank { "document.pdf" } ?: "document.pdf"
        val options = ExtractOptions(
            includeBox = includeBox ?: true,
            maxLinesPerPage = maxLinesPerPage ?: 0,
        )
        val doc = try {
            structureService.extract(file.bytes, name, options)
        } catch (e: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message)
        } catch (e: Exception) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "PDF 解析失败：${e.message}",
            )
        }

        val markdown = kind == "md" || kind == "markdown"
        val body = if (markdown) {
            MarkdownFormatter.format(doc)
        } else {
            jsonFormatter.format(doc, includeBox = options.includeBox, pretty = pretty)
        }
        val ext = if (markdown) "md" else "json"
        val mediaType = if (markdown) {
            MediaType.parseMediaType("text/markdown;charset=UTF-8")
        } else {
            MediaType.parseMediaType("application/json;charset=UTF-8")
        }

        val headers = HttpHeaders()
        headers.contentType = mediaType
        if (download) {
            val base = name.substringBeforeLast('.', name).ifBlank { "document" }
            val encoded = URLEncoder.encode("$base.$ext", StandardCharsets.UTF_8).replace("+", "%20")
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''$encoded")
        }
        return ResponseEntity.ok().headers(headers).body(body)
    }
}
