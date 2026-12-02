# pdf-structure

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Rust 实现](https://img.shields.io/badge/姊妹项目-pdf--structure--rs-000000?logo=rust)](https://github.com/harrywang29/pdf-structure-rs)

只做一件事的工程：**把 PDF 结构化输出成 Markdown 或 JSON**。

整条链路是**纯 Java / Kotlin**，推理跑在 ONNX Runtime 上，没有 Python、没有子进程、没有外部服务：

```
PDF ──PDFBox 渲染──> 位图 ─┬─ TATR 检测表格 ── TATR 还原行列 ──┐
                          └─ 文字层（电子文档）或 PP-OCR（扫描件）─┴─ 按坐标装订 ── Markdown
```

> 同一套架构有 Rust 实现：[harrywang29/pdf-structure-rs](https://github.com/harrywang29/pdf-structure-rs)
> （PDFium 渲染 + 同样的 TATR / PP-OCR 模型，单文件 CLI）。要嵌入命令行工具链、或不想带 JVM，
> 用那个；要在 JVM 里当库、或当 HTTP 服务用，用这个。

- **一个 jar + 一个 lib 目录**：`java -jar pdf-structure.jar` 就起服务，运行端只装 JDK 21，不装 Python、不建 venv、不联网。
- **模型打进 jar**：TATR + PP-OCR 共 295 MB 内置在 jar 里，首次启动解压到 `~/.pdf-structure/models`，之后复用。
- **推理引擎放在外面**：ONNX Runtime 在 `lib/` 下，jar 的清单写了 `Loader-Path: ./lib/`，启动时自动挂上；换 CPU / GPU 版就是换那一个 jar，不用重打 325 MB 的包。
- **平台无关**：CPU 版 ONNX Runtime 自带全平台原生库，macOS / Linux / Windows 共用同一份 jar。
- **每个字都能溯源**：表格是判别式模型给出的几何框，文字是 OCR 框，按坐标装订；不像生成式模型那样可能凭空补字。
- **单页 4 秒**（扫描件）/ **0.4 秒**（电子文档），对比上一版 PP-Structure 的 20 秒。

## 为什么这么拆

Table Transformer（TATR）是 DETR 系检测模型，一次前向出结果，不做自回归解码——CPU 上表格结构识别在百毫秒级，
而且它只输出几何框，**与语言无关**，中文病历不需要额外适配。文字交给 PP-OCR（DBNet 检测 + CRNN/CTC 识别）。
两者都是 ONNX，DJL、llama.cpp、mmproj 这些多模态方案一个都不需要。

评测过但没采用的路线：

| 方案 | 不采用的原因 |
|---|---|
| Jlama 跑 MiniCPM-OCR | Jlama 只支持纯文本模型（无视觉塔、无 mmproj、不吃 GGUF），接不上视觉模型 |
| llama.cpp + GGUF VLM | 需要 JNI/JNA 绑定 mtmd，且 1.3B 生成模型在 8 核 CPU 上要 20–40 s/页，速度没有优势 |
| 生成式 VLM 直接吐 Markdown | 会漏字、会幻觉，病历里的剂量和日期错一个字符就是事故，且长页会被输出长度截断 |
| PaddleOCR PP-StructureV3（上一版） | 要在 jar 里塞 1~2 GB 的 CPython + Paddle 运行时；这台 macOS 上 Paddle wheel 没编 oneDNN，单页 20 s |

## 目录

```
pdf-structure/                      一个仓库、一条命令构建
├── pom.xml                         父 POM（Java 21 / Kotlin 2.3.21 / Spring Boot 4.1.1 / ONNX Runtime 1.31）
├── .gitattributes                  换行规范化（不做 LFS：仓库里只有代码）
├── LICENSE                         MIT
├── assets/
│   └── onnx/                       模型存放位置，326 MB —— **不进仓库**，clone 后下载
│       ├── tatr/detection|structure/  TATR 表格检测 / 行列结构
│       └── ocr/det|rec|rec-server/    PP-OCR 检测 / 识别 / server 版识别
├── tools/
│   └── prepare-onnx-assets.sh      下载缺失模型 + sha256 校验 + 打包（--check 只体检）
├── dist/                           构建产物（已加入 .gitignore）
│   ├── pdf-structure.jar           应用 + 模型，325 MB，清单里带 Loader-Path: ./lib/
│   └── lib/onnxruntime-1.31.0.jar  推理引擎，49 MB，可单独替换成 GPU 版
└── app/
    ├── pom.xml                     Web / Actuator / PDFBox / Jackson + 外置依赖清单与 profile
    └── src/main/kotlin/com/bm/structure/
        ├── pdf/       PdfRenderer（PDF -> 位图）、PdfTextLayer（文字层取词）
        ├── vision/    Image（缩放裁剪）、ModelStore（模型解包 + ONNX 会话 + 执行提供者选择）
        │              TableTransformer（TATR 检测/结构）、OcrEngine（PP-OCR 检测/识别）
        │              PageAssembler（词 -> 单元格 -> Markdown）
        ├── structure/ DocumentStructureService（唯一入口，串起整条链路）
        ├── format/    MarkdownFormatter / JsonFormatter / 数据模型
        └── web/       PdfStructureController
```

**仓库里只有代码，没有模型。** 326 MB 权重放进来，会让每次 `git clone`、每次备份、每次 CI
都拖着几百 MB 的二进制走，而它跟代码版本并无关系。所以模型放在 `assets/onnx/` 但被 `.gitignore`
挡住，clone 之后跑一次 `tools/prepare-onnx-assets.sh` 下载（脚本里有每个文件的 sha256，
下到的就是这份代码认可的那一版）。

`assets/onnx-models.zip` 是**中间产物**（约 295 MB），同样不进版本库：`mvn package` 发现它不存在
或比 `assets/onnx/` 里的文件旧时会自己压一份出来（`app/pom.xml` 的 `check-onnx-models`）。
压成 zip 再塞 jar，是因为 jar 里的 entry 是逐条 deflate 的，326 MB 模型直接铺进去会让 jar
更大、启动时还得一条条读；一个 zip 解压一次到本地缓存更省事。

模型文件弄丢了也不用重下，从成品 jar 里抽回来即可：

```bash
unzip -p dist/pdf-structure.jar BOOT-INF/classes/models/onnx-models.zip > assets/onnx-models.zip
unzip -o assets/onnx-models.zip -d assets/onnx      # 需要的是 zip 里的源目录时再解一层
```

### 模型从哪来，怎么补

`tools/prepare-onnx-assets.sh` 会**把缺的模型下载回来**，下载后逐个核对 sha256 再打包：

| 场景 | 做法 |
|---|---|
| 新 clone / 模型丢了 | `tools/prepare-onnx-assets.sh` |
| 只想看模型齐不齐 | `tools/prepare-onnx-assets.sh --check`（不动文件、不打包） |
| 完全离线 | 从别处拷 `assets/onnx/` 过去，或 `-Doffline.assets.dir=/path/to/assets` |

12 个文件的来源和哈希都写死在脚本里：

| 文件 | 来源 |
|---|---|
| `tatr/detection`、`tatr/structure` 各 4 个 | HF `welcomyou/gmft-tatr-onnx` 的 `gmft_onnx/` |
| `ocr/det/model.onnx`（4.7 MB，PP-OCRv4 mobile det） | HF `deepghs/paddleocr` 的 `det/ch_PP-OCRv4_det` |
| `ocr/rec/model.onnx`（16 MB，PP-OCRv5 rec） | HF `breezedeus/cnocr-ppocr-ch_PP-OCRv5` |
| `ocr/rec-server/model.onnx`（85 MB，PP-OCRv5 server rec） | HF `breezedeus/cnocr-ppocr-ch_PP-OCRv5_server` |
| `ocr/rec/dict.txt`（18383 字） | PaddleOCR 官方 `ppocr/utils/dict/ppocrv5_dict.txt` |

默认走 `hf-mirror.com`（`huggingface.co` 在国内多数网络下不通），要换官方源：

```bash
HF_ENDPOINT=https://huggingface.co tools/prepare-onnx-assets.sh
```

下载是可中断重来的：先写 `.part` 再改名，跑一半断网不会留下「大小对但内容半截」的文件骗过校验。
校验失败会直接删掉重下，并在结尾列出不合格清单。识别字典与官方文件差两个字节（第 16154 行
`'` vs `''`、末尾有无换行），脚本会还原成模型同批导出的样子再校验 —— 保证拿到的是导出时配套的
那份字典，OCR 结果不因用哪条路径获取而变。

### 克隆后第一次构建

```bash
git clone https://github.com/zhengxin1993/pdf-structure.git && cd pdf-structure
tools/prepare-onnx-assets.sh       # 下载 326 MB 模型并压包；只跑一次，之后复用
mvn clean package -Plib -DskipTests
```

没跑脚本时 `assets/onnx/` 是空的，构建会在 `check-onnx-models` 阶段直接停下并提示去跑它，
不会打出一个缺模型的 jar，也不会等到跑第一页 PDF 才崩。

## 安装与运行

```bash
# 1) 构建：一条命令出 jar + lib/（模型包缺了会自动从 assets/onnx/ 压出来），约 25 秒
mvn clean package -Plib -DskipTests

# 2) 启动（jar 和 lib/ 是同级，Loader-Path 自动生效）
cd dist && java -jar pdf-structure.jar
# 自定义端口
java -jar pdf-structure.jar --server.port=9090
```

模型齐不齐想先单独确认一遍，或者模型丢了要补回来，用这个脚本
（`--check` 只体检，不带参数就下载缺失的模型并打包）：

```bash
tools/prepare-onnx-assets.sh --check
tools/prepare-onnx-assets.sh
```

**`-Plib` 不能省**。不带这个 profile 只产出瘦 jar，运行时找不到引擎，启动阶段就会停下来提示。

部署包就是两样东西，**要一起拷**：

| 路径 | 作用 |
|---|---|
| `dist/pdf-structure.jar` | 应用代码 + 模型包（325 MB） |
| `dist/lib/onnxruntime-1.31.0.jar` | 推理引擎，可整体替换（49 MB） |

之所以拆开：模型是"跟版本走的"，推理引擎是"跟硬件走的"。混在一起的话，换 GPU 就得重打 325 MB 的包，
而换引擎本来只需要换 49 MB 的一个 jar（见下一节）。

实现方式和 java-ocr 一致：`app/pom.xml` 里一份 `structure.external.lib.groupIds` 清单同时喂给
`repackage` 的 `excludeGroupIds`（不打进 jar）和 `copy-dependencies` 的 `includeGroupIds`（复制到 lib），
再加上 `layout=ZIP`（PropertiesLauncher）+ 清单 `Loader-Path: ./lib/`，所以 `java -jar` 一条命令就够，
不需要启动脚本。

> 别用 `-Dloader.path=lib/*.jar`：PropertiesLauncher 对 `*.jar` 通配不买账，只会加载 jar 内的类，
> 外部引擎仍然是找不到。给它**目录**（`./lib/`）才对。

首次启动会打印「解压内置 ONNX 模型」，约 3 秒；随后后台预热 4 个 ONNX 会话。
服务默认 `http://localhost:8080`，健康检查 `/actuator/health`，状态 `/api/pdf/structure/status`。
浏览器打开首页是内置单页工作台（上传/拖拽、JSON/Markdown 切换、预览、复制、下载）。

### 你要关心的路径

| 项 | 默认 | 覆盖方式 |
|---|---|---|
| 模型解压目录 | `~/.pdf-structure/models/onnx-v2` | `STRUCTURE_MODELS_DIR`（直接指向现成目录可跳过解压） |
| 渲染分辨率 | 200 dpi | `STRUCTURE_DPI` |
| 识别模型 | `v5-server` | `STRUCTURE_OCR_REC_MODEL`（`v5` 快 2.3 倍） |
| 推理引擎 | `dist/lib/onnxruntime-1.31.0.jar` | 覆盖该 jar，或 `-Pgpu` 重新构建（见下一节） |

## 换成 GPU 版

ONNX Runtime 通过 `structure.external.lib.groupIds` 清单排除在可执行 jar 之外，只复制到 `dist/lib/`。
有两条路换 GPU 版：

**方式一：构建时切构件（推荐，和 java-ocr 一致）**

```bash
mvn clean package -Plib -Pgpu     # onnxruntime -> onnxruntime_gpu，lib/ 里自然就是对的那份
```

`gpu` profile 只改 `onnxruntime.artifactId`，不动代码。离线环境本地仓库没有 `onnxruntime_gpu` 时，用方式二。

**方式二：直接换 lib 里的 jar（最省事，不用重新打包）**

```bash
# 从官网取 GPU 版（Linux x64 + CUDA 示例；Windows 用 onnxruntime-win-x64-gpu-*.zip）
curl -LO https://github.com/microsoft/onnxruntime/releases/download/v1.31.0/onnxruntime-linux-x64-gpu-1.31.0.tgz
tar xzf onnxruntime-linux-x64-gpu-1.31.0.tgz

# 覆盖并删掉旧的 CPU 版：lib/ 里只能留一个 onnxruntime
rm dist/lib/onnxruntime-1.31.0.jar
cp onnxruntime-linux-x64-gpu-1.31.0/lib/onnxruntime.jar dist/lib/

# 启动，看第一行日志（自动探测到 CUDA 并启用）
cd dist && STRUCTURE_ORT_EXECUTION_PROVIDER=cuda java -jar pdf-structure.jar
# ONNX Runtime 1.31.0（lib/ 外部加载，可用 provider CPU,CUDA，使用 CUDA:0）
```

版本号必须和根 pom 的 `onnxruntime.version`（当前 1.31.0）一致：Java 绑定是按版本编译的，
混版本会在建会话时抛 `UnsatisfiedLinkError`。CUDA 版还需要匹配的 CUDA / cuDNN 运行时，
并且驱动要能被 `libonnxruntime_providers_cuda.so` 找到。

用哪个执行提供者由 `structure.ort.execution-provider` 决定：

| 值 | 行为 |
|---|---|
| `cpu`（默认） | 始终 CPU |
| `cuda` / `rocm` | 要 GPU；**不可用时回退 CPU 并在启动日志里记 WARN**，服务照常起来 |
| `auto` | 原生库里编进了哪个加速 provider 就用哪个 —— 换 lib/ 里的 jar 即换引擎，配置不用改 |

多卡用 `STRUCTURE_ORT_GPU_DEVICE_ID` 指定设备号。`GET /api/pdf/structure/status` 返回
`provider`（实际生效）、`requestedProvider`（配置要的）、`availableProviders`（原生库编进去的），
三者对不上时一眼能看出卡在哪。

回退是这套设计的关键取舍：**加速挂不上不应该让整个服务起不来**，但也不能静悄悄降级 ——
所以 `cuda` 请求失败时打 WARN，把"原生库没编进 provider"和"机器上驱动/cuDNN 不匹配"分开说清楚。
真有加速需求、又不想被静默回退坑到，看启动日志第一行或 status 的 `provider` 即可。

> ROCm 没有官方 Maven 构件：同版本的 ROCm 版原生库放进一个目录，用
> `-Donnxruntime.native.path=<dir>`（或 `STRUCTURE_ORT_NATIVE_LIBRARY_PATH`）指过去，
> 再把 `execution-provider` 设成 `rocm`。引擎会在 `OrtEnvironment` 初始化**之前**把这个
> 系统属性写好 —— ORT 只在这个时刻读一次，晚了无效。

> macOS 没有 CUDA 版。Apple 芯片上 ONNX Runtime 另带 `core_ml` / `webgpu` provider（状态接口里能看到），
> 本工程暂未启用：TATR 的部分算子会回退到 CPU，收益不稳定，而且量化/精度差异要重新验证。

## 性能（实测，M2 / 8 核 / 200 dpi）

| 文档 | 类型 | 耗时 | 说明 |
|---|---|---|---|
| 住院病历质量评定表（护理文书） | 扫描件，无文字层 | **4.0 s** | TATR 检测 0.3 s + 结构 0.35 s + OCR 检测 0.2 s + 识别 3.1 s（server 模型） |
| 同上，`rec-model=v5` | 扫描件 | **1.8 s** | 识别换 mobile 模型，代价是「手」可能认成「于」 |
| 增值税电子普通发票 | 电子文档，有文字层 | **0.4 s** | 文字层直接取词，只有表格裁剪走了模型 |
| 上一版 PP-StructureV3 | 扫描件 | 20 s | 同一份护理表，Paddle 在这台机器上没编 oneDNN |

再上传同一份 PDF 会命中结果缓存（`cachedDocuments`），毫秒级返回。缓存可用
`DELETE /api/pdf/structure/cache` 清空。

## 体积

| 项 | 上一版 | 现在 |
|---|---|---|
| jar | 1.6 GB（macOS）/ 2.0 GB（Linux）/ 1.4 GB（Windows），一个平台一个包 | **325 MB，三平台共用** |
| lib/onnxruntime-1.31.0.jar | — | 49 MB，可整体替换成 GPU 版 |
| 模型 | 615 MB Paddle（解压 757 MB） | 295 MB（TATR 225 MB + OCR 检测 4.5 MB + 识别 16/81 MB） |
| 运行时 | CPython 3.13 + Paddle 依赖 1.0~1.5 GB/平台 | 不需要（ONNX Runtime 原生库随 lib/ 一起给） |
| 运行端依赖 | JDK 21 | JDK 21 |

## 接口

### `POST /api/pdf/structure`

`multipart/form-data`：

| 参数 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `file` | file | 必填 | PDF（按 magic bytes 校验，扩展名随意） |
| `format` | string | `json` | `json` / `md`（也可写 `markdown`） |
| `includeBox` | bool | `true` | JSON 是否输出坐标框 |
| `maxLinesPerPage` | int | 配置值 | 每页行数上限，0 = 不截断 |
| `pretty` | bool | `true` | JSON 是否美化缩进 |
| `download` | bool | `false` | 以附件下载 `.json` / `.md` |

便捷接口：`POST /api/pdf/structure/json`、`POST /api/pdf/structure/md`。
状态：`GET /api/pdf/structure/status`；清缓存：`DELETE /api/pdf/structure/cache`。

```bash
curl -F file=@demo.pdf http://localhost:8080/api/pdf/structure/md
curl -F file=@demo.pdf 'http://localhost:8080/api/pdf/structure/md?download=true' -o demo.md
curl -F file=@demo.pdf 'http://localhost:8080/api/pdf/structure?format=json&includeBox=false'
```



JSON 结构：

```json
{
  "fileName": "demo.pdf",
  "pageCount": 1,
  "lineCount": 22,
  "charCount": 327,
  "costMs": 3952,
  "pages": [
    {
      "page": 1,
      "widthPt": 595.276,
      "heightPt": 841.89,
      "markdown": "### 标题\n\n| 项目 | 分值 |\n| --- | --- |\n...",
      "lines": [
        { "text": "姓名：张三", "box": { "x": 0.1, "y": 0.2, "w": 0.3, "h": 0.02 } },
        { "text": "体温单 15", "cells": ["体温单", "15"] }
      ]
    }
  ]
}
```

`box` 为归一化坐标（原点左上，`x/y/w/h` 相对页宽/页高）；`cells` 表示表格行；`markdown` 是这一页拼好的 Markdown。

## 配置

`app/src/main/resources/application.yml`，支持环境变量覆盖：

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `SERVER_PORT` | `8080` | 服务端口 |
| `PDF_MAX_FILE_SIZE` | `100MB` | 上传上限 |
| `STRUCTURE_DPI` | `200` | 渲染分辨率。小字号可以提到 300（耗时 +30%，内存翻倍） |
| `STRUCTURE_TEXT_SOURCE` | `auto` | `auto`：有文字层用文字层、扫描件走 OCR；`ocr`：一律 OCR；`layer`：只用文字层 |
| `STRUCTURE_TABLE_ENABLED` | `true` | 是否做表格检测与还原 |
| `STRUCTURE_TABLE_THRESHOLD` | `0.5` | TATR 检测阈值 |
| `STRUCTURE_OCR_DET_LIMIT` | `1600` | 检测输入长边上限（太小丢小字，太大拖慢） |
| `STRUCTURE_OCR_MIN_SCORE` | `0.3` | 识别结果平均置信度低于该值丢弃 |
| `STRUCTURE_OCR_REC_MODEL` | `v5-server` | `v5-server` 准 / `v5` 快 |
| `STRUCTURE_MODELS_DIR` | 空（用 jar 内置模型包） | 指向现成模型目录，跳过解压 |
| `STRUCTURE_MAX_LINES_PER_PAGE` | `0` | 每页行数上限 |
| `STRUCTURE_CACHE_SIZE` | `8` | 结果缓存条数 |
| `STRUCTURE_WARMUP` | `true` | 启动后异步预热 ONNX 会话 |
| `STRUCTURE_ORT_EXECUTION_PROVIDER` | `cpu` | `cpu` / `cuda` / `rocm` / `auto`，见「换成 GPU 版」 |
| `STRUCTURE_ORT_GPU_DEVICE_ID` | `0` | 加速设备号，多卡时用 |
| `STRUCTURE_ORT_NATIVE_LIBRARY_PATH` | 空（用 jar 自带） | 自备 ONNX Runtime 原生库的目录，等价 `-Donnxruntime.native.path` |

并发：ONNX 会话本身线程安全，服务层对整份文档的缓存做了同步；单进程可用满多核，
高并发场景仍建议多开实例（每个实例约 1.2 GB 内存）。

> JDK 21 会提示 `Restricted methods will be blocked in a future release`，
> 加 `--enable-native-access=ALL-UNNAMED` 可消掉（ONNX Runtime 要加载原生库）。

## 已知限制

1. **Markdown 表达不了合并单元格**。表里若有跨列行（如护理表底部的「病历标准分 / 考核得分 / 评定等级」），
   网格会按最多的列数展开，合并掉的列显示为空格。需要严格的合并语义可改用 JSON 的 `cells`。
2. **手写体识别差**。签名（如「赵晓蓬」）经常认错，这是 PP-OCR 的能力边界。
3. **无框线表格**可能漏检：TATR 在有边框、有浅底色的表格上最稳；完全没有线的表格阈值可降到 0.3 试试。
4. **竖排文字**（发票侧栏的「密码区」）会按视觉行拆成多行，阅读顺序不稳定。
5. **旋转页**（`/Rotate 90`）的文字层坐标与渲染结果不是简单翻转，这类页会自动退回 OCR。

## 测试

```bash
mvn test                          # 8 个用例，不加载模型：格式化、文字层取词、表格装订、行聚合
mvn package -Plib -DskipTests     # 出交付包：dist/pdf-structure.jar + dist/lib/
```

用例里有两条是端到端的：生成一份 PDF，走「渲染 -> 文字层取词 -> 排版」，
用 `text-source=layer` + `table.enabled=false` 确保不碰 ONNX 模型（模型包 295 MB，单元测试不该依赖它）。

## 姊妹项目：Rust 实现

**[harrywang29/pdf-structure-rs](https://github.com/harrywang29/pdf-structure-rs)** —— 同一套架构的 Rust 版，
思路一致，取舍不同：

| | 本仓库（Java / Kotlin） | pdf-structure-rs |
|---|---|---|
| 形态 | Spring Boot 服务，`java -jar` 起 HTTP 接口 | 单文件 CLI（`extract` / `info` / `models`），也可作 Agent Skill 安装 |
| 渲染 | PDFBox | PDFium |
| 推理 | DJL + ONNX Runtime，引擎外置到 `lib/` 可换 GPU 版 | `ort` crate，模型按需下载并逐个校验 |
| 模型 | 打进 jar，首次启动解压到 `~/.pdf-structure/models` | 首次使用拉到 `~/.cache/pdf-structure/models` |
| 运行端依赖 | JDK 21 | 无（静态链接，附安装脚本） |

模型、预处理和装订规则是同一套：TATR 出几何框、PP-OCR 出文字框、按坐标装订，
所以同一份 PDF 两边输出的表格结构一致。要嵌进命令行流水线、或不想在运行端装 JVM，用 Rust 版更合适；
要在 JVM 项目里当服务或库调用，用这里。

## 许可证

[MIT](LICENSE) © 2026 Harry Wang。

模型权重不随本仓库分发，由 `tools/prepare-onnx-assets.sh` 从上游下载，各自遵循上游许可：
Table Transformer（Microsoft，MIT）、PP-OCR 与识别字典（PaddleOCR，Apache-2.0）、
ONNX 导出件（GMFT、CnOCR 等，见脚本里每个文件的来源）。商用前请自行核对上游条款。
