# 构建说明（Nephari）

## 1. 构建产物

| 产物 | 怎么构建 | 说明 |
|---|---|---|
| App APK | `gradle :app:assembleDebug`（或 `assembleRelease`） | 主产物；签名口径见 §6 |
| shell runner dex | `./adb-shell/build.sh` | `adb` 档用的 shell 端 runner，见 §5 |

### 工具链（实测可用）

- **JDK 17+**：`sourceCompatibility/targetCompatibility = 17`、`jvmTarget = 17` 是字节码级别，不要求编译器必须是 17。
  本项目实测 JDK 17 / 21 / 25 都能编；★ **不同 JDK 产物 md5 不同**（实测 17 与 21 只差 `classes3.dex`），
  要逐位可复现就固定 JDK 版本。
- **Gradle 9.6+**（AGP 9.5.3 的最低要求，实测 9.9.0）。仓库**不带 wrapper**，用系统/工具链里的 gradle。
- **Android SDK**：`compileSdk 37`（platform `android-37.2`），`minSdk 26`，`targetSdk 37`；build-tools 35。
- 首次构建要联网拉依赖（`settings.gradle.kts` 里有 `jitpack.io`，`latex` 模块只发 JitPack）。

```bash
# 典型命令（在仓库根）
gradle --offline :app:testDebugUnitTest   # 全量单测
gradle --offline :app:assembleDebug       # 出包
```

### 构建期校验（自动挂在 `preBuild` 上，失败即停）

1. **`verifyProotArtifacts`** —— `src/main/jniLibs/arm64-v8a/` 里 proot 两个产物与脚本内记录的 md5 一致（见 §4.1）
2. **`verifyLicenseNotices`** —— `app/src/main/assets/licenses/open-source-notices.txt` 与
   `THIRD_PARTY_LICENSES.md` / `NOTICE` / `licenses/` 拼接结果**逐字节一致**
   · 改了许可证相关文件后要重跑：`bash tools/gen-license-notices.sh`

## 2. 不进 git 的大文件（沙盒 rootfs）

`app/src/main/assets/debian-rootfs.tar.xz`（**已被 .gitignore 排除，磁盘上仍在**）

- 大小：**158,009,948 B**（150.7 MiB）；解开约 **747 MiB**（**第二阶段已完成**形态）
- **md5 `24782368354dd8f06724e7e9b5316aa6`**（2026-11-27 版：Debian **13.8 trixie**，`/etc/debian_version` = `13.8`）
  · ★ **报版本前先实测**，别抄文档：`tar -xJOf app/src/main/assets/debian-rootfs.tar.xz ./etc/debian_version`
- ★ **资产版本标记**：`app/src/main/assets/nephari-asset-version` = `beta-0.1.2`（**进 git**；同样内容也打进了归档根部 `<rootfs>/nephari-asset-version`）
  · ⚠️ **文件名不能以 `.` 开头**：AAPT 打包 assets 时**会丢掉点开头的文件**（实测 `.nephari-asset-version` 根本不在 APK 里）⇒ 用无点前缀
  · App 侧 `EnvInstaller.rootfsReady()` 会**比对**两处 → 不一致（换过资产 / 老设备保留旧数据）⇒ **清旧 rootfs 重解**
- 内容：Debian 13.8 (trixie) aarch64 rootfs —— **第二阶段已完成**（`.stage2-done` 在、`python3 3.13` 可用、**233 个包**全 `install ok installed`）
  · 已装：`xz-utils` · `unzip` · `zip` · `file`（＋`libmagic1t64` ＋`libmagic-mgc`）· `diffutils` · `wget` · `curl` · `git` · `sqlite3` · `dig`（bind9-dnsutils）· `node`
- 打包口径（**两条都为非 root 解包者准备**，App 用自己的 uid 解进 `filesDir`）：
  · `--exclude=./dev` —— 设备节点非 root 建不了（App 解包后自建 dev/proc/sys/tmp，助手 chroot 时挂真的）
  · `--hard-dereference` —— 硬链接降级成独立副本（toybox tar 在 App 身份下建硬链接报 `Permission denied`；唯一一处是 `usr/bin/perl` ↔ `perl5.40.1`）
- **怎么生成的**：`cross-arch-rootfs` 流程 —— 在 x86 机器上 `debootstrap --foreign` 铺文件（不在 x86 上 chroot），打包为 tar.xz；
  目标机（手机）侧由 App 首启自解包，再跑第二阶段 `dpkg --configure -a`（约 10 分钟，`--force-depends` + 非交互 + 预设时区）
- ⚠️ **换它必须重编 APK**：App 首启会用 assets 里那份自解包（`EnvInstaller`），手动 push 会被 assets 版本覆盖回去

（对比：`app/src/main/assets/nephari-shell.dex` 只有约 16 KB，**进 git**，构建见 §5）

## 3. 仓库约定

- 内部开发仓与公开仓分开：对外发布用干净的单提交快照，不直接 push 开发历史
- commit message 不写人名与家庭内网地址
- 签名文件（`keys/`、`*.jks`、`*.keystore`）**绝不进 git**

## 4. proot（裸装档的底座）

**用哪版**：`jniLibs/arm64-v8a/libproot-exec.so` + `libproot_loader.so` = **自建 termux/proot fork（musl 静态）**
- 编法见 `tools/build-proot-termux.sh`（5 处 musl 适配 + 16KB 对齐补丁都写在脚本里）
- 产物指纹：proot **508,608 B** / loader **22,488 B**（★ 均带 **16KB 页对齐**，LOAD align `0x4000`）
  · ⚠️ loader 原为 71,640 B —— 把对齐从工具链默认 64KB 降到 16KB 后 padding 变少所致，**不是换版本**（2026-09-25）
- 验收：`am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PROOT` → 期望 `rc=0` + `PROOT-OK / 13.8 / aarch64 / root`
- 实测（App 真身域 + Debian 13.x）：**rc=0 ×3**（换 proot 之前是 255 ×3）

**为什么换**：旧那份（`tools/build-proot-static.sh` 出的 proot-me 5.4.1 + 内嵌 loader）在 App 真身域里**跑不了动态客**（静态可以）。
**不要**再用旧 proot 覆盖 jniLibs；实际随包分发的 proot 是 termux fork，编法与来源见 `tools/build-proot-termux.sh`。

### 4.1 proot「四样」＋ 编译脚本

> 起因：D3 最后一步 —— 「**编成功 ≠ 进构建流程**」⇒ 把**版本/commit · 编译开关 · loader 落点与传法 · 产物指纹**四样，连同**编译脚本**一起写进仓库流程 ✓

**① 版本 / commit（上游）**
- 上游 **`termux/proot`**，tag **`v5.1.107.92`**（脚本里 `VER=${VER:-v5.1.107.92}`）
- 取源方式：`https://github.com/termux/proot/archive/refs/tags/${VER}.tar.gz`

**② 编译开关（5 处补丁 ＋ 工具链）**
- 工具链：**`aarch64-linux-musl-cross`**（静态 musl）＋ **`talloc-static`**（include/lib）
- 补丁共 **5 处**（脚本里的编号 ①~⑤）：
  1. `struct statx` 在 musl 的 `sys/stat.h` 里没有 ⇒ 用内核头
  2. `TEMP_FAILURE_RETRY` 是 glibc 专有 ⇒ 加到 `compat.h`
  3. GNUmakefile 无条件编 32 位 loader（musl 无 `-m32`）⇒ **跳过 m32 loader**
  4. （见脚本第 4 步）
  5. loader 的 `LOADER_LDFLAGS` 单独加 **`-z,max-page-size=16384`**
- ★ **16KB 页对齐**（Android 15+/新设备要求 ELF `LOAD align ≥ 16KB`）—— 命令行 `LDFLAGS` 与 `LOADER_LDFLAGS` **两处都要**，✗ 只加一处会漏

**③ loader 落点与传法（App 侧）**
- 落点：`loaderFile(ctx) = <applicationInfo.nativeLibraryDir>/libproot_loader.so`
  （`exec/Executors.kt` · ★ 必须从 **lib 目录**给 —— `PROOT_LOADER` 环境变量）
- 传法：`pb.environment()["PROOT_LOADER"] = loader.absolutePath`（`Executors.kt` 里设环境变量 ✓ ✗ 不是命令行参数）
- 验收钩子：`TEST_PROOT` ⇒ 期望 `rc=0` ＋ `PROOT-OK / 13.8 / aarch64 / root`

**④ 产物指纹（★ 以仓库实测为准）**
- 大小与 md5 同时本文件与 `app/build.gradle.kts` 的 `verifyProotArtifacts` 两处记录，改一处必须改另一处（构建期会拦）
- 实测（2026-09-28 · 仓库当前文件）：

  | 产物 | 大小 | md5（前 16 位）|
  |---|---|---|
  | `libproot-exec.so` | **508,608 B** | `5072aac2782b7759` |
  | `libproot_loader.so` | **22,488 B** | `bb26f2ce9cb37500` |

> 编译脚本：`tools/build-proot-termux.sh`（✗ 不要另写一份 —— 四样与脚本必须**同源**）

## 5. shell runner dex（`app/src/main/assets/nephari-shell.dex`）—— 源码与生成

- **它是什么**：`adb` 档（无 root，经 adb / Shizuku 授权）把 shell 侧 runner 推到目标机 `/data/local/tmp/` 拉起，
  那份 runner 就是 **dex 构建产物** `nephari-shell.dex`（约 16 KB，**进 git**，不随 `build/` 生成）。
  用途见 `app/src/main/java/top/nephari/net/AdbLauncher.kt`（`ASSET_DEX` / `DEX_REMOTE`）。
- **源码随仓库提供**（不是无源二进制）：
  - `adb-shell/src/top/nephari/shell/ShellMain.java` —— runner 主体
  - `app/src/main/java/top/nephari/priv/adb/BinderContainer.java` —— 跨进程 Parcelable，
    **两边必须同名同包**（按类名反序列化）
- **怎么生成**：`./adb-shell/build.sh`（javac + d8；需 JDK 17、`platforms/android-36`、`build-tools/35.0.0`）
  → 产物 `adb-shell/out/nephari-shell.dex` → **手工** `cp` 到 `app/src/main/assets/`（脚本不替你拷贝）
- ⚠️ 改了上面两个源文件后必须**重跑脚本 + 重编 APK**；assets 里那份 dex 不会自动更新。

## 6. 版本号与签名

- **versionCode 单调递增**（不能降，否则 `install -r` 装不上）；`versionName` 用 `beta 0.x.y` 口径，见 `app/build.gradle.kts`
- **签名**：`app/build.gradle.kts` 里「有 release keystore 用 release，否则退回 Android Debug 签名」——**回退是静默的**，不报错
  · release keystore 不进仓库；出包后必须核对：
    `apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk | head -3`
  · 与历史包签名不一致（debug 签名 vs release 签名）会导致 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能卸载重装、**丢 App 数据**
