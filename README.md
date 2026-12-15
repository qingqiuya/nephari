# Nephari

面向 Android 的本地优先 AI Agent 客户端（Kotlin / Jetpack Compose）。

Nephari 把「多模型对话 + 工具调用 + 本地沙盒 + 长期记忆」装进一台手机：模型可以读写工作区、在
Debian 沙盒里跑命令、调用联网/本地工具、维护长期记忆与世界书，而配置、密钥和会话数据默认只留在本机。

> 非官方项目，与任何第三方应用/服务无隶属关系。参考与致谢见 [`CREDITS.md`](CREDITS.md)。

## 特性

- **模型接入**：OpenAI 兼容接口为主，支持多连接/多密钥、按角色分配模型（对话 / 快速 / 视觉 / 生图 / 视频等）、
  流式输出、推理过程展示与折叠、请求失败重试与断流续传。
- **Agent 与工具**：多轮工具调用、异步子任务、会话检索、MCP 客户端；内置联网搜索、天气、
  PDF 文本、本地 JS（QuickJS）等工具，工具可按权限显式开关。
- **本地沙盒**：内置 Debian aarch64 rootfs（首启解包），通过 PRoot 在 App 内运行独立 rootfs；
  分档权限（普通 / 盒中 root / 真 root）并按能力裁剪，工作区文件与宿主隔离。
- **记忆与世界书**：向量 + 关键词混合检索、长期记忆整理、人格与角色卡、世界书条目的注入管理。
- **技能**：从 GitHub 仓库（zip 直链 / Contents API 兜底）或本地导入 `SKILL.md`，支持按名称/描述/正文搜索。
- **多媒体**：图片/动图/音频/视频块渲染与发送；ASR 语音输入、系统 TTS、离线语音唤醒；
  图像与视频生成（多供应商协议，可配置）。
- **酒馆（角色扮演桌面）**：纯桌面式多人角色场景 —— 座位、公开记录、密谈、频道、下一拍，规则交给用户与模型。
- **数据与迁移**：本地加密备份（PBKDF2 + AES-256-GCM）、WebDAV 自动备份、导入外部备份包。
- **体验**：统一设计 token 的浅色/深色主题、桌面小组件、无障碍与权限声明管理页。

## 构建

依赖与完整步骤见 [`BUILD.md`](BUILD.md)。摘要：

- JDK 17+、Gradle 9.6+（实测 9.9.0）、Android SDK `compileSdk 37`（platform `android-37.2`）
- 首次构建需联网拉取依赖（含 JitPack 上的 `bettertext`）
- 仓库**不包含**沙盒 rootfs 镜像（`app/src/main/assets/debian-rootfs.tar.xz`，由 `.gitignore` 排除，按 `BUILD.md` §2 自行生成）

```bash
gradle --offline :app:assembleDebug       # 出包
```

（公开快照不含单测目录 `app/src/test`。）

构建期会在 `preBuild` 自动校验：

1. `verifyProotArtifacts` —— PRoot 产物指纹与文档/脚本一致；
2. `verifyLicenseNotices` —— `app/src/main/assets/licenses/open-source-notices.txt` 与
   `THIRD_PARTY_LICENSES.md` / `NOTICE` / `licenses/` 逐字节一致（改动后运行 `bash tools/gen-license-notices.sh`）。

## 许可证

- 本项目代码以 **Apache License 2.0** 发布，见 [`LICENSE`](LICENSE)。
- 第三方组件、模型与数据的署名、许可证正文与 NOTICE 见 [`NOTICE`](NOTICE)、
  [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md) 与 [`licenses/`](licenses/)；App 内「设置 → 关于 → 开源许可」可读同一份内容。
- 随分发的 PRoot 产物（`libproot-exec.so` / `libproot_loader.so`，独立进程）按 **GPL-3.0-or-later** 分发，
  对应源码与构建脚本见 `tools/build-proot-termux.sh` 与 [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)。

## 目录

| 路径 | 说明 |
|---|---|
| `app/` | Android 应用主模块（Kotlin / Compose） |
| `adb-shell/` | shell 侧 runner dex 源码与构建脚本 |
| `device/` | root 侧开机/看门狗/adb 公钥脚本（可选） |
| `tools/` | 许可证合成、PRoot 构建、UI 守卫等开发脚本 |
| `licenses/` | 第三方许可证正文 |

## 说明

- 仓库为单提交公开快照：不包含内部设计文档、开发截图与个人配置。
- 本项目为个人维护，Issue / PR 不保证及时响应。
