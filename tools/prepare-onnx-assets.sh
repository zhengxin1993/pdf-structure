#!/usr/bin/env bash
# 准备模型：缺什么下载什么 → 逐个校验 sha256 → 打包成 assets/onnx-models.zip
#
# 模型源文件在 assets/onnx/（326 MiB），共 12 个文件，来自三个公开仓库：
#   TATR 表格检测/结构   hf  welcomyou/gmft-tatr-onnx          （8 个文件，含 config.json）
#   PP-OCR 文本框检测    hf  deepghs/paddleocr                 det/ch_PP-OCRv4_det
#   PP-OCR 文字识别      hf  breezedeus/cnocr-ppocr-ch_PP-OCRv5{,_server}
#   识别字典             PaddleOCR 官方 ppocrv5_dict.txt
#
# 每个文件都带 sha256 与字节数，下载后逐个核对。哈希表就是本脚本里写死的那份，
# 也是这份代码唯一认可的模型版本：上游哪天改了文件，校验会直接失败，不会静默换模型。
#
# 用法：
#   tools/prepare-onnx-assets.sh                # 补缺失的模型 + 打包（幂等，已经齐了就只打包）
#   tools/prepare-onnx-assets.sh --check        # 只体检，不下载、不打包
#   tools/prepare-onnx-assets.sh --force        # 无视已有文件，全部重下
#   tools/prepare-onnx-assets.sh --no-download  # 离线：缺文件直接报错
#   HF_ENDPOINT=https://huggingface.co tools/prepare-onnx-assets.sh   # 换源（默认走 hf-mirror）
#
# 目录约定（与 ModelStore 里的路径常量一一对应）：
#   assets/onnx/
#   ├── tatr/detection/{model.onnx, model.onnx.data, config.json, preprocessor_config.json}
#   ├── tatr/structure/{model.onnx, model.onnx.data, config.json, preprocessor_config.json}
#   ├── ocr/det/model.onnx                         PP-OCR 文本框检测
#   ├── ocr/rec/{model.onnx, dict.txt}             PP-OCR 文字识别 + 字典（mobile）
#   └── ocr/rec-server/model.onnx                  server 版识别模型（structure.ocr.rec-model=v5-server 时用）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="${OFFLINE_ASSETS_DIR:-${ROOT}/assets}"
SRC="${ASSETS}/onnx"
OUT="${ASSETS}/onnx-models.zip"

# Hugging Face 端点。huggingface.co 在部分网络下不通，默认走镜像；
# 换回官方：HF_ENDPOINT=https://huggingface.co tools/prepare-onnx-assets.sh
HF_ENDPOINT="${HF_ENDPOINT:-https://hf-mirror.com}"
HF_ENDPOINT="${HF_ENDPOINT%/}"

DOWNLOAD=1
FORCE=0
CHECK_ONLY=0

say() { printf '%s\n' "$*"; }
die() { printf '\n错误：%s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'USAGE'
用法：
  tools/prepare-onnx-assets.sh                补缺失的模型 + 打包（已经齐了就只打包）
  tools/prepare-onnx-assets.sh --check        只体检，不下载、不打包
  tools/prepare-onnx-assets.sh --force        无视已有文件，全部重下
  tools/prepare-onnx-assets.sh --no-download  离线：缺文件直接报错
  HF_ENDPOINT=https://huggingface.co tools/prepare-onnx-assets.sh   换源（默认 hf-mirror.com）
USAGE
}

for arg in "$@"; do
  case "$arg" in
    --check) CHECK_ONLY=1 ;;
    --no-download|--offline) DOWNLOAD=0 ;;
    --force) FORCE=1 ;;
    -h|--help) usage; exit 0 ;;
    *) die "未知参数「$arg」（--check / --force / --no-download / -h）" ;;
  esac
done

need_cmd() { command -v "$1" >/dev/null 2>&1 || die "需要 $1，但没装"; }

sha256() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    sha256sum "$1" | cut -d' ' -f1
  fi
}

file_size() { wc -c < "$1" | tr -d ' '; }

# 旧版本曾把模型放 Git LFS，从那种工作区拷过来的文件是 130 字节的指针文本，不是模型。
# 这种文件「看起来存在」，直接拿去压包会得到一个能启动但跑不动的包，要单独认出来。
is_lfs_pointer() {
  [ -f "$1" ] && [ "$(file_size "$1")" -lt 200 ] && head -n 1 "$1" 2>/dev/null | grep -q "git-lfs.github.com/spec"
}

# 下载到 .part 再改名：中途断开不会留下一个「大小对但内容是半截」的文件骗过校验。
# 两个 115 MB 的 model.onnx.data 是这条链上最脆的一环：镜像偶尔会在传到一半时断开
# （curl 报 18 transfer closed），而 curl 的 --retry 默认不重试这种「已经收到一部分」的错，
# 所以要 --retry-all-errors，并且整体再兜一层重试。
fetch() { # url dest
  local url="$1" dest="$2" part="$2.part" q="-sS" attempt=1
  [ -t 2 ] && q="--progress-bar"
  mkdir -p "$(dirname "$dest")"
  rm -f "$part"
  while [ "${attempt}" -le 2 ]; do
    # shellcheck disable=SC2086
    if curl -fL $q ${CURL_RETRY} --connect-timeout 20 -o "$part" "$url"; then
      mv "$part" "$dest"
      return 0
    fi
    rm -f "$part"
    attempt=$((attempt + 1))
    [ "${attempt}" -le 2 ] && say "  连接中断，重试一次…"
  done
  return 1
}

# PaddleOCR 官方字典与模型同批导出的那份差两个字节：第 16154 行官方是 '，导出件是 ''；
# 末尾官方带换行，导出件不带。差别不影响可用性，但为了和模型导出时配套的那份字节一致，
# 这里还原成导出件的样子，再由 sha256 兜底 —— 万一上游改了，校验会直接失败而不是静默放过。
normalize_dict() { # in out
  local in="$1" out="$2" tmp="$2.tmp" n
  sed "s/^'\$/''/" "$in" > "$tmp"
  n="$(file_size "$tmp")"
  if [ "$(tail -c 1 "$tmp" | od -An -c | tr -d ' ')" = '\n' ]; then
    head -c $((n - 1)) "$tmp" > "$out"
    rm -f "$tmp"
  else
    mv "$tmp" "$out"
  fi
}

DICT_MIRRORS=(
  "https://cdn.jsdelivr.net/gh/PaddlePaddle/PaddleOCR@main/ppocr/utils/dict/ppocrv5_dict.txt"
  "https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/main/ppocr/utils/dict/ppocrv5_dict.txt"
)

fetch_dict() { # dest
  local dest="$1" tmp q="-sS" u
  [ -t 2 ] && q="--progress-bar"
  tmp="$(mktemp "${TMPDIR:-/tmp}/ppocrv5-dict.XXXXXX")"
  for u in "${DICT_MIRRORS[@]}"; do
    say "  下载 dict.txt（PaddleOCR 官方 ppocrv5_dict.txt）"
    # shellcheck disable=SC2086
    if curl -fL $q ${CURL_RETRY} --connect-timeout 20 -o "$tmp" "$u"; then
      normalize_dict "$tmp" "$dest"
      rm -f "$tmp"
      return 0
    fi
  done
  rm -f "$tmp"
  return 1
}

# rel|sha256|字节数|url（dict: 表示特殊来源）
manifest() {
  cat <<EOF
tatr/detection/model.onnx|5ff1ce079a5e213d96b8bcb1fc32edcca3f31f5ecf14b8bca0e872811f2a4003|2417482|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/detection/model.onnx
tatr/detection/model.onnx.data|f697d122334a94394f440fe3502db502cb06a42a3cc77bd349eb2fceadbef06e|115277824|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/detection/model.onnx.data
tatr/detection/config.json|36681fe7d60fe18ee72de10ee8e3ef27328db0f29b1da8a7d419764fab7c37c3|77176|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/detection/config.json
tatr/detection/preprocessor_config.json|0a2867f42266778bf001854b38710dae46244cf135e6cce55b084a6c4beb7df1|480|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/detection/preprocessor_config.json
tatr/structure/model.onnx|6d446a83cb32a928e02cf3d0875051e513e5fb8295b7c8763d1e28b52b31b631|2420368|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/structure/model.onnx
tatr/structure/model.onnx.data|68d8c03c7cbae9d216703103c9134f98030aef8bc417d2e54a358c6f838b2c7e|115408896|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/structure/model.onnx.data
tatr/structure/config.json|184496b7d3748d5080c2cff6e12da1b5d8e13f514167ff69bacef35d301eb7c3|77425|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/structure/config.json
tatr/structure/preprocessor_config.json|0a2867f42266778bf001854b38710dae46244cf135e6cce55b084a6c4beb7df1|480|${HF_ENDPOINT}/welcomyou/gmft-tatr-onnx/resolve/main/gmft_onnx/structure/preprocessor_config.json
ocr/det/model.onnx|30a86f5731181461d08021402766601e4302a9b9b9666be8aff402696339cdff|4745517|${HF_ENDPOINT}/deepghs/paddleocr/resolve/main/det/ch_PP-OCRv4_det/model.onnx
ocr/rec/model.onnx|5825fc7ebf84ae7a412be049820b4d86d77620f204a041697b0494669b1742c5|16631306|${HF_ENDPOINT}/breezedeus/cnocr-ppocr-ch_PP-OCRv5/resolve/main/ch_PP-OCRv5_rec_infer.onnx
ocr/rec-server/model.onnx|e09385400eaaaef34ceff54aeb7c4f0f1fe014c27fa8b9905d4709b65746562a|84577022|${HF_ENDPOINT}/breezedeus/cnocr-ppocr-ch_PP-OCRv5_server/resolve/main/ch_PP-OCRv5_server_rec_infer.onnx
ocr/rec/dict.txt|a38bf231f5fae410f8f1b35998ea2bf640747f029e81a30f5026dfd150f6a357|74012|dict:
EOF
}

verify() { # path sha size
  [ -f "$1" ] || return 1
  [ "$(file_size "$1")" = "$3" ] || return 1
  [ "$(sha256 "$1")" = "$2" ] || return 1
}

if [ "${CHECK_ONLY}" -eq 0 ] && [ "${DOWNLOAD}" -eq 1 ]; then need_cmd curl; fi

# curl 的 --retry 默认不重试「传了一半断开」(exit 18)，--retry-all-errors 才管；
# 老版本 curl 没这个选项，先探一下，没有就退化成普通重试。
CURL_RETRY="--retry 3 --retry-delay 2"
if curl --retry-all-errors --version >/dev/null 2>&1; then
  CURL_RETRY="--retry 5 --retry-delay 2 --retry-all-errors"
fi

# ---------- 1. 逐个核对，缺的补上 ----------
ok=0
downloaded=0
bad=0
problems=""   # 每行一个，不用数组：macOS 自带 bash 3.2，空数组在 set -u 下展开会报 unbound variable
total_bytes=0

say "模型目录：${SRC}"
say "下载源　：${HF_ENDPOINT}"
say ""

# 清单挂在 fd 3 上，不用 `done < <(manifest)`：那样循环体的 stdin 就是清单本身，
# 里面任何会读 stdin 的命令（awk、以及某些平台上的工具包装）都会把尚未处理的行吃掉。
# 这个坑实际踩到过——空目录首次下载时只处理了第一行就结束，压出 104 KB 的空包。
# 读 fd 3 则与循环体的 stdin 无关，随便谁读 stdin 都不影响。
exec 3< <(manifest)
while IFS='|' read -r rel sha size url <&3; do
  [ -n "${rel}" ] || continue
  total_bytes=$((total_bytes + size))
  dest="${SRC}/${rel}"

  if [ "${FORCE}" -eq 0 ] && verify "${dest}" "${sha}" "${size}"; then
    ok=$((ok + 1))
    continue
  fi

  # 到这里：文件缺失、大小/哈希不对，或被 --force 强制重下
  if [ -f "${dest}" ]; then
    if is_lfs_pointer "${dest}"; then
      say "· ${rel}　是 Git LFS 指针文件（旧版工作区留下的，不是模型）"
    elif [ "${FORCE}" -eq 0 ]; then
      say "· ${rel}　内容不符（现有 $(file_size "${dest}") 字节 / 期望 ${size}）"
    fi
  else
    say "· ${rel}　缺失"
  fi

  if [ "${CHECK_ONLY}" -eq 1 ] || [ "${DOWNLOAD}" -eq 0 ]; then
    bad=$((bad + 1)); problems="${problems}${rel}"$'\n'
    continue
  fi

  if [ "${url}" = "dict:" ]; then
    fetch_dict "${dest}" || {
      bad=$((bad + 1)); problems="${problems}${rel}"$'\n'
      say "  两处字典镜像都没下下来，稍后再试或手动放置 ${dest}"
      continue
    }
  else
    # 纯 shell 算体积，不调 awk：awk 的 BEGIN 块在多数实现里不读 stdin，
    # 但「不读 stdin」这件事不该是正确性的前提（见上面 fd 3 的注释）。
    if [ "${size}" -ge 1048576 ]; then
      say "  下载 $((size / 1048576)).$((size % 1048576 * 10 / 1048576)) MiB"
    elif [ "${size}" -ge 1024 ]; then
      say "  下载 $((size / 1024)) KiB"
    else
      say "  下载 ${size} B"
    fi
    fetch "${url}" "${dest}" || {
      bad=$((bad + 1)); problems="${problems}${rel}"$'\n'
      say "  下载失败，换个端点再试：HF_ENDPOINT=https://huggingface.co $0"
      continue
    }
  fi

  if verify "${dest}" "${sha}" "${size}"; then
    downloaded=$((downloaded + 1))
    ok=$((ok + 1))
    say "  已校验"
  else
    rm -f "${dest}"
    bad=$((bad + 1)); problems="${problems}${rel}"$'\n'
    say "  校验失败：sha256 或大小与预期不符（镜像不同步？上游换模型了？文件已删除）"
  fi
done
exec 3<&-

say ""
say "模型文件：$((bad + ok)) 个，共 $((total_bytes / 1024 / 1024)) MiB —— 通过 ${ok}，新下载 ${downloaded}"

if [ "${bad}" -gt 0 ]; then
  say "有 ${bad} 个文件不合格：" >&2
  printf '%s' "${problems}" | sed 's/^/  /' >&2
  if [ "${CHECK_ONLY}" -eq 1 ]; then
    say "(--check 只体检不动手；去掉参数就会自动下载)" >&2
  fi
  exit 1
fi

if [ "${CHECK_ONLY}" -eq 1 ]; then
  say "OK：模型齐全且哈希一致"
  exit 0
fi

# ---------- 2. 打包 ----------
if [ -f "${OUT}" ] && [ -z "$(find "${SRC}" -type f -newer "${OUT}" -print -quit)" ]; then
  say ""
  say "包已是最新，跳过：${OUT}"
  exit 0
fi

if ! command -v zip >/dev/null 2>&1; then
  say ""
  say "提示：没装 zip，跳过打包。mvn package 会用 Ant 自己压一份，不影响构建。"
  exit 0
fi

say ""
say "打包：${SRC} -> ${OUT}"
rm -f "${OUT}"
# -X 去掉额外属性，-D 不写目录项：解压时不必处理目录，少一半 entry，
# 同时让不同机器压出来的包更可能一致（ModelStore 不依赖时间戳）。
(cd "${SRC}" && zip -q -r -X -D "${OUT}" . -x '.*' -x '*/.*')

say "完成：${OUT}（$(du -h "${OUT}" | cut -f1)）"
say "接下来：mvn clean package -Plib     # 带 lib profile 才会把 ONNX Runtime 复制到 dist/lib"
