package com.bm.structure

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class Application {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            ensureOnnxRuntime()
            runApplication<Application>(*args)
        }

        /**
         * ONNX Runtime 被刻意排除在可执行 jar 之外（见 app/pom.xml 的 external.lib 清单），
         * 由 jar 清单里的 `Loader-Path: ./lib/` 在启动时挂进 classpath。
         * 漏带 lib/ 时默认报错是一串 NoClassDefFoundError 栈，看不出问题在哪，
         * 所以在这里提前拦住，直说怎么修。
         */
        private fun ensureOnnxRuntime() {
            try {
                Class.forName("ai.onnxruntime.OrtEnvironment")
            } catch (_: ClassNotFoundException) {
                System.err.println(
                    """
                    ============================================================
                    找不到 ONNX Runtime（ai.onnxruntime）。
                    推理引擎不打在 jar 里，放在 jar 同目录的 lib/ 下（清单已写 Loader-Path: ./lib/）。
                    构建时带 -Plib 才会生成它：
                        mvn clean package -Plib
                    部署时 jar 和 lib/ 要一起拷，然后：
                        java -jar pdf-structure.jar
                    ============================================================
                    """.trimIndent(),
                )
                kotlin.system.exitProcess(1)
            }
        }
    }
}
