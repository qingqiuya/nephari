# 第三方开源组件与许可证清单（Third-Party Licenses）

Nephari 随包分发或集成了以下第三方开源组件、模型与数据。在此感谢开源社区的贡献。

- **许可证正文**：全部放在 `licenses/` 目录（App 内「设置 → 关于 → 开源许可」读的是同一份内容的打包副本 `app/src/main/assets/licenses/open-source-notices.txt`）。
- **本项目的许可证**：Apache License 2.0，正文见 `LICENSE`；署名与 NOTICE 义务汇总在 `NOTICE`。
- **清单怎么核**：见文末「五、核对方法」，每条都能用命令复现，不靠记忆。

---

## 一、打进 APK 的原生库与模型

这些是真正会进入安装包、随分发的二进制/权重。

| 组件 | 版本 | 许可证 | 归属 | 位置 |
|---|---|---|---|---|
| onnxruntime-android | 1.22.0 | MIT | Microsoft Corporation | `app/libs/onnxruntime-android-1.22.0.aar` |
| QuickJS | 随 quickjs-kt 1.0.18 打包 | MIT | Fabrice Bellard 等 | 构建期由 AAR 合入 `jniLibs/*/libquickjs.so` |
| sherpa-onnx（JNI） | — | Apache-2.0 | Next-gen Kaldi Project | `app/src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so` |
| PRoot（termux fork） | v5.1.107.92 | GPL-2.0-or-later；因静态链接 talloc，**产物按 GPL-3.0-or-later 分发** | Termux Team / PRoot Project | `jniLibs/arm64-v8a/libproot-exec.so`、`libproot_loader.so` |
| libtalloc | 2.4.2 | LGPL-3.0-or-later | Samba Team | 静态链接进上面两个 proot 产物 |
| BGE-small-zh-v1.5 向量模型 | int8 ONNX | MIT | BAAI（北京智源） | `app/src/main/assets/bge-small-zh-v1.5-int8.onnx` |
| BGE 词表 | — | MIT | BAAI | `app/src/main/assets/nephari-vocab.txt` |
| sherpa 离线语音唤醒模型 | kws | Apache-2.0 | Next-gen Kaldi Project | `app/src/main/assets/kws-model/` |

### PRoot 的 GPL 对应源码

| 项 | 值 |
|---|---|
| 上游源码 | `https://github.com/termux/proot/archive/refs/tags/v5.1.107.92.tar.gz` |
| 附加依赖源码 | `https://www.samba.org/ftp/talloc/talloc-2.4.2.tar.gz` |
| 本仓库对上游的全部修改 | `tools/build-proot-termux.sh`（5 处 musl 适配 + 16KB 页对齐，脚本内逐条写明） |
| 产物指纹（md5） | exec `5072aac2782b77591ed15f52ed57fc38`（508,608 B）· loader `bb26f2ce9cb375006c6b90baee95084a`（22,488 B） |
| 构建期校验 | `:app:verifyProotArtifacts` 挂 `preBuild`，指纹不符直接编译失败 |
| 口径与验收 | `BUILD.md` §4.1 |
| 产物许可证正文 | `licenses/GPL-3.0.txt`（上游 proot 为 `licenses/GPL-2.0.txt`，talloc 为 `licenses/LGPL-3.0.txt`） |

> 换 proot 产物必须同步改脚本里的尺寸、`BUILD.md` §4.1 与本表——否则等于悄悄换了个二进制。

---

## 二、assets 内的前端库与数据

| 组件 | 版本 | 许可证 | 归属 | 位置 |
|---|---|---|---|---|
| Apache ECharts | 6.1.0 | Apache-2.0（**自带 NOTICE，已逐字收进根 `NOTICE`**） | The Apache Software Foundation | `app/src/main/assets/chart/echarts.min.js` |
| Mermaid | 12.3.0 | MIT | Knut Sveidqvist | `app/src/main/assets/chart/mermaid.min.js` |
| CMU 发音词典 | — | BSD-2-Clause | Carnegie Mellon University（1993-2015） | `app/src/main/assets/kws/cmudict.tsv.gz` |
| pypinyin 拼音数据表 | — | MIT | mozillazg, 闲耘（2016） | `app/src/main/assets/kws/pinyin.tsv.gz` |

---

## 三、Gradle 依赖（代码随 APK，按各自许可证分发）

| 组件 | 版本 | 许可证 |
|---|---|---|
| AndroidX（Compose BOM、material3、material-icons-core、activity-compose、lifecycle-runtime-compose、graphics-path） | 见 `app/build.gradle.kts` | Apache-2.0 |
| Navigation3（runtime / ui） | 1.2.0-rc01 | Apache-2.0 |
| Kotlin 标准库 / kotlinx-serialization-json | 2.4.x / 1.11.0 | Apache-2.0 |
| OkHttp | 5.5.1 | Apache-2.0 |
| Apache PDFBox Android | 2.0.27.0 | Apache-2.0 |
| Vosk Android | 0.3.75 | Apache-2.0 |
| quickjs-kt | 1.0.18 | Apache-2.0（内嵌 QuickJS 本身为 MIT） |
| bettertext（LaTeX 渲染） | v0.1.6 | MIT |
| XZ Utils（liblzma） | 1.10 | 0BSD |

全部依赖的许可证可由 Gradle 缓存里的 POM 直接读出（命令见文末）。

---

## 四、源码级桥接（非二进制）

| 组件 | 许可证 | 位置 / 说明 |
|---|---|---|
| Shizuku 特权助手桥接（pairing） | Apache-2.0 | `tools/pairing-java/`、`tools/pairing-native/`；上游 NOTICE 与正文保留在 `tools/pairing-native/` |
| `nephari-shell.dex` | 本项目自研 | 由 `adb-shell/build.sh` 生成，非第三方二进制（见 `BUILD.md` §7） |

---

## 五、核对方法

```bash
# 1) 原生库与模型是否都在清单里（有则必须能对上表）
find app/src/main/jniLibs app/src/main/assets -type f | sort

# 2) Gradle 依赖的真实许可证（读缓存里的 POM，不靠记）
./gradlew :app:dependencies --configuration debugRuntimeClasspath

# 3) proot 产物指纹是否与文档一致（构建也会自动校验）
md5sum app/src/main/jniLibs/arm64-v8a/libproot*.so

# 4) App 内展示的那份内容是否与 licenses/ 同步（构建也会自动校验）
bash tools/gen-license-notices.sh   # 重新生成
# :app:verifyLicenseNotices 已挂到 preBuild：产物与清单/正文不同步 ⇒ 编译直接失败
```

> 版权年份与持有人以上游许可证原文为准；`licenses/MIT.txt` 里的版权行是汇总列表，增删组件时一并更新。
