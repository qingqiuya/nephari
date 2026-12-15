#!/bin/sh
# gen-license-notices.sh —— 把许可证清单与正文合成一份纯文本，供 App 内「关于 → 开源许可」直接阅读
#
# 为什么要这一步：清单（THIRD_PARTY_LICENSES.md）和正文（licenses/）是给人看/给法务看的，
# 而 App 运行期只方便读 assets 里的单文件纯文本。合成一份，就不会出现「文档改了、App 里还是旧的」。
#
# 用法：bash tools/gen-license-notices.sh [输出路径]
#   改动 THIRD_PARTY_LICENSES.md、NOTICE 或 licenses/ 下任何文件之后要重跑一次。
#   默认产物：app/src/main/assets/licenses/open-source-notices.txt
#   Gradle 的 :app:verifyLicenseNotices 会拿临时路径跑本脚本并与仓库里那份逐字节比对，
#   不同步就构建失败（所以不用背这条命令，改完忘了它会直接报）。
set -eu

cd "$(dirname "$0")/.."

OUT=${1:-app/src/main/assets/licenses/open-source-notices.txt}
mkdir -p "$(dirname "$OUT")"

{
  echo "Nephari 开源许可"
  echo "================"
  echo
  echo "本文件由 tools/gen-license-notices.sh 从仓库里的 THIRD_PARTY_LICENSES.md、NOTICE"
  echo "与 licenses/ 目录自动合成，请勿手工编辑。"
  echo

  echo "──────────────────────────────────────────────────────────────────────"
  echo "组件清单"
  echo "──────────────────────────────────────────────────────────────────────"
  echo
  cat THIRD_PARTY_LICENSES.md
  echo

  echo "──────────────────────────────────────────────────────────────────────"
  echo "NOTICE"
  echo "──────────────────────────────────────────────────────────────────────"
  echo
  cat NOTICE
  echo

  for f in licenses/*.txt; do
    echo "──────────────────────────────────────────────────────────────────────"
    echo "许可证正文：$(basename "$f")"
    echo "──────────────────────────────────────────────────────────────────────"
    echo
    cat "$f"
    echo
  done
} > "$OUT"

echo "已生成 $OUT（$(wc -c < "$OUT") 字节）"
