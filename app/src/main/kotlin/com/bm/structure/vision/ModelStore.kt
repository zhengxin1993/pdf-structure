package com.bm.structure.vision

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

/**
 * ONNX 模型仓库：负责把 jar 内置的模型包解出来，并持有 ONNX Runtime 会话。
 *
 * 模型是 295 MB 的 onnx-models.zip，塞在 `BOOT-INF/classes/models/` 下。首次启动解压到
 * `~/.pdf-structure/models/<版本>`，之后按 marker 文件复用，运行端不需要 Python、不需要联网。
 *
 * 版本号进 marker：换模型包时改 [MODELS_VERSION]，旧的解压目录不再命中，自动重解。
 *
 * 推理引擎本身不在 jar 里（见 app/pom.xml 的 external.lib 清单），由清单里的 `Loader-Path: ./lib/`
 * 在启动时挂进 classpath。所以换引擎只是换 `lib/` 下的那个 jar，不需要重新打包。
 * 用哪个执行提供者由 `structure.ort.execution-provider` 决定，**加速不可用只回退 CPU、不阻止启动**。
 */
@Component
class ModelStore(
    @Value("\${structure.models.dir:}") private val customDir: String = "",
    @Value("\${structure.ort.execution-provider:cpu}") private val requestedProvider: String = "cpu",
    @Value("\${structure.ort.gpu-device-id:0}") private val gpuDeviceId: Int = 0,
    @Value("\${structure.ort.native-library-path:}") private val nativeLibraryPath: String = "",
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val sessions = ConcurrentHashMap<String, OrtSession>()

    /**
     * 原生库目录必须在 [OrtEnvironment.getEnvironment] **之前**落到系统属性上：
     * ORT 只在首次初始化环境时读一次 `onnxruntime.native.path`，之后改无效。
     * 已显式给 JVM 参数时以 JVM 参数为准。典型场景是 ROCm —— 官方 Maven 构件不含 ROCm 执行提供器。
     */
    init {
        val dir = nativeLibraryPath.trim()
        if (dir.isNotEmpty() && System.getProperty(NATIVE_PATH_PROPERTY).isNullOrBlank()) {
            System.setProperty(NATIVE_PATH_PROPERTY, dir)
            log.info("ONNX Runtime 原生库目录：{}（-D{}）", dir, NATIVE_PATH_PROPERTY)
        }
    }

    val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    /** 当前 lib/ 里那份 ONNX Runtime 编译进去的执行提供者（CPU 版只有 CPU，GPU 版多一个 CUDA）。 */
    private val available: Set<OrtProvider> by lazy {
        runCatching { OrtEnvironment.getAvailableProviders() }.getOrElse {
            log.warn("读不到 ONNX Runtime 的 provider 列表：{}", it.toString())
            emptySet<OrtProvider>()
        }
    }

    /**
     * 实际生效的执行提供者，null 表示 CPU。
     *
     * 用 `var` 而不是 `val`：原生库里有 CUDA，不代表这台机器能跑 —— 驱动缺失、cuDNN 版本不对，
     * 都要到建会话那一刻才暴露。那种情况会回退 CPU 并改这里，后续会话直接走 CPU。
     * （kotlin-spring 的 allopen 会把 @Component 的属性也 open 掉，所以对外只暴露只读 getter。）
     */
    @Volatile
    private var activeProvider: OrtProvider? = initialProvider()

    val provider: OrtProvider? get() = activeProvider

    /** 实际生效的设备描述（日志与 status 用）：`CPU` / `CUDA:0` / `ROCM:0`。 */
    val providerLabel: String get() = provider?.let { "${it.name}:$gpuDeviceId" } ?: "CPU"

    init {
        log.info(
            "ONNX Runtime {}（lib/ 外部加载，可用 provider {}，使用 {}）",
            runtimeVersion(),
            available.map { it.name }.sorted().joinToString(","),
            providerLabel,
        )
    }

    /** 模型根目录，`--structure.models.dir` 指向现成目录时直接用，否则用内置模型包。 */
    val root: Path by lazy { resolveRoot() }

    /** 取（并缓存）一个会话。[relative] 相对模型根目录，如 `ocr/rec/model.onnx`。 */
    fun session(relative: String): OrtSession = sessions.computeIfAbsent(relative) { rel ->
        val file = root.resolve(rel)
        require(file.exists()) { "缺少 ONNX 模型：$file（模型包不完整，请重新打包 onnx-models.zip）" }
        createSession(file, rel)
    }

    /**
     * 建会话：请求了加速就先按加速建，失败则回退 CPU 重建。
     *
     * 回退信息里带上失败的原始异常，能直接区分「原生库没编进这个 provider」和
     * 「机器上驱动/cuDNN 不匹配」，省去猜部署问题。
     */
    private fun createSession(file: Path, relative: String): OrtSession {
        val accelerator = provider
        if (accelerator != null) {
            try {
                return env.createSession(file.toString(), options(accelerator))
            } catch (e: Exception) {
                log.warn("{} 建会话失败，回退 CPU（{}）：{}", providerLabel, relative, e.message)
                activeProvider = null
            }
        }
        return env.createSession(file.toString(), options(null))
    }

    /** 会话选项。加速 provider 只在这里挂，CPU 路径不会触碰任何原生加速库。 */
    private fun options(accelerator: OrtProvider?): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            // 单页推理的算子图很短，线程数给到核数一半即可；开太多反而把时间花在等待上
            setIntraOpNumThreads(THREADS)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            when (accelerator) {
                OrtProvider.CUDA -> addCUDA(gpuDeviceId)
                OrtProvider.ROCM -> addROCM(gpuDeviceId)
                else -> Unit
            }
        }

    /**
     * 预热：把所有会话建出来。建会话要读 200 多 MB 权重，放在第一个请求里会白等好几秒，
     * 所以启动后异步跑一次（失败只记日志，不影响启动）。
     */
    fun warmUp() {
        val t0 = System.currentTimeMillis()
        MODELS.forEach { session(it) }
        log.info(
            "ONNX 模型就绪（{} 个会话，{} ms，{}，目录 {}）",
            MODELS.size, System.currentTimeMillis() - t0, providerLabel, root,
        )
    }

    fun status(): Map<String, Any> = mapOf(
        "engine" to "onnxruntime",
        "onnxRuntime" to runtimeVersion(),
        "provider" to providerLabel,
        "requestedProvider" to requestedProvider.trim().lowercase(),
        "availableProviders" to available.map { it.name.lowercase() }.sorted(),
        "nativeLibraryPath" to nativeLibraryPath.trim().ifEmpty { "jar 自带" },
        "ready" to sessions.isNotEmpty(),
        "sessions" to sessions.keys.sorted(),
        "modelsDir" to root.toString(),
        "embedded" to customDir.isBlank(),
    )

    /**
     * 决定初始执行提供者。原则：**加速不可用不阻止启动**，但必须在启动日志里说清
     * 「要了什么、给了什么、为什么退」—— 部署到新机器时，这三句话直接决定排查时间。
     *
     * - `cpu`（默认）/ 空：始终 CPU；
     * - `cuda` / `rocm`：要 GPU，原生库里没有对应 provider 就警告并回退；
     * - `auto`：原生库编进了哪个加速 provider 就用哪个（换 lib/ 里的 jar 即换引擎）。
     */
    private fun initialProvider(): OrtProvider? {
        val requested = requestedProvider.trim().lowercase()
        when (requested) {
            "", "cpu" -> return null
            "auto" -> return when {
                available.contains(OrtProvider.CUDA) -> OrtProvider.CUDA
                available.contains(OrtProvider.ROCM) -> OrtProvider.ROCM
                else -> null
            }
            "cuda", "rocm" -> Unit
            else -> {
                log.warn(
                    "未知的 structure.ort.execution-provider=「{}」（支持 auto / cpu / cuda / rocm），按 CPU 运行",
                    requestedProvider,
                )
                return null
            }
        }
        val target = if (requested == "cuda") OrtProvider.CUDA else OrtProvider.ROCM
        if (!available.contains(target)) {
            log.warn(
                "{} 不可用，回退 CPU：lib/ 下的 ONNX Runtime 只编进了 {}。" +
                    "GPU 版请用 mvn package -Plib -Pgpu 构建，或把 lib/ 里的 onnxruntime jar 换成 GPU 版。",
                target.name, available.map { it.name },
            )
            return null
        }
        return target
    }

    private fun runtimeVersion(): String = runCatching { env.version }.getOrDefault("unknown")

    private fun resolveRoot(): Path {
        if (customDir.isNotBlank()) {
            val dir = Path.of(customDir)
            require(dir.exists()) { "structure.models.dir 指向的目录不存在：$dir" }
            log.info("使用外部模型目录：{}", dir)
            return dir
        }
        val base = Path.of(System.getProperty("user.home"), ".pdf-structure", "models")
        val dir = base.resolve("onnx-$MODELS_VERSION")
        val marker = dir.resolve(".ready")
        if (marker.exists() && requiredFiles().all { dir.resolve(it).exists() }) return dir

        log.info("解压内置 ONNX 模型到 {}（首次启动需要一点时间）", dir)
        dir.createDirectories()
        val t0 = System.currentTimeMillis()
        val zip = javaClass.classLoader.getResourceAsStream(ZIP_RESOURCE)
            ?: error("jar 内缺少模型包 $ZIP_RESOURCE —— 用 mvn package 重新构建（会从 assets/onnx/ 自动压包）")
        ZipInputStream(zip.buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val target = dir.resolve(entry.name).normalize()
                require(target.startsWith(dir)) { "模型包内含非法路径：${entry.name}" }
                if (entry.isDirectory) {
                    target.createDirectories()
                } else {
                    target.parent?.createDirectories()
                    Files.newOutputStream(target).use { out -> zis.copyTo(out, 1 shl 16) }
                }
                zis.closeEntry()
            }
        }
        val missing = requiredFiles().filterNot { dir.resolve(it).exists() }
        require(missing.isEmpty()) { "模型包缺少文件：$missing" }
        Files.writeString(marker, MODELS_VERSION)
        log.info("模型解压完成（{} ms）", System.currentTimeMillis() - t0)
        return dir
    }

    /** 关键文件抽检：少任何一个都视为模型包损坏，宁可报错也不要在推理时抛诡异异常。 */
    private fun requiredFiles() = listOf(
        TATR_DET, TATR_STRUCT, OCR_DET, OCR_REC, OCR_DICT,
    )

    companion object {
        const val MODELS_VERSION = "v2"
        const val ZIP_RESOURCE = "models/onnx-models.zip"
        private const val THREADS = 4

        /** ONNX Runtime 读原生库目录的系统属性名（对应启动参数 `-Donnxruntime.native.path`）。 */
        const val NATIVE_PATH_PROPERTY = "onnxruntime.native.path"

        const val TATR_DET = "tatr/detection/model.onnx"
        const val TATR_STRUCT = "tatr/structure/model.onnx"
        const val OCR_DET = "ocr/det/model.onnx"
        const val OCR_REC = "ocr/rec/model.onnx"
        const val OCR_REC_SERVER = "ocr/rec-server/model.onnx"
        const val OCR_DICT = "ocr/rec/dict.txt"

        private val MODELS = listOf(TATR_DET, TATR_STRUCT, OCR_DET, OCR_REC)
    }
}
