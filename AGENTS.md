---
description: MyReader 双端默认开发规范：默认与本地 Codex CLI 协同开发，以及防回归架构红线、构建发布清单与历史踩坑约束。
---

# MyReader 默认开发规范（Antigravity & Codex CLI 共享规则）

本文件位于项目根目录，由 **Antigravity (Gemini)** 与 **本地 Codex CLI** 自动共同加载。后续所有迭代默认遵循本规范。

---

## 1. 默认协同模式（Gemini + 本地 Codex CLI）

- **默认启用双代理协作**：涉及双端联动（Android + PC）、多模块新功能、UI 重构、或疑难崩溃/安全审计时，**默认主动与本地 Codex CLI 协同**，无需等待用户再次提醒。
- **严格零冲突文件所有权**：并行开发时禁止同时编辑同一文件，默认分工为：
  - **Antigravity (Gemini)**：负责 Android 端（`app/`）及远程 Linux Gradle 构建验证；
  - **Codex CLI**：负责 PC 桌面端（`pc-companion/`、静态前端、Python 引擎与 Windows EXE 打包），或在纯 Android 疑难排查时执行只读深度审计。
- **Codex CLI 调用方式与提速规范（SSHFS `Z:\` 环境）**：
  - 项目内 `.codex/config.toml` 已配置 `sandbox_mode = "danger-full-access"`（WinFsp SSHFS 映射权限会导致 `workspace-write` 沙箱只读，勿改回）、`model_reasoning_effort = "medium"`，并关闭了本代码仓库不需要的 10 个桌面/Office/Browser/CUA 重型插件（不影响用户全局 `~/.codex/config.toml`）。
  - 本目录为 SSHFS 映射的 Git 仓库（`origin` → `https://github.com/PushTracer/MyReader.git`），因 Windows SSHFS 存在 `dubious ownership` 校验，调用 Codex CLI 时仍保留 `--skip-git-repo-check`，并附加 `-c mcp_servers.node_repl.enabled=false` 避免冷启动拉起无用 `node_repl` MCP：
    ```powershell
    cmd /c "codex exec -C z:\workspace\myreader --skip-git-repo-check -c approval_policy=never -c mcp_servers.node_repl.enabled=false -o <report.md> - < <prompt.txt>"
    ```
  - **按需分级推理与控制轮次**：
    - 日常功能开发默认使用项目配置 `medium`；
    - 小改动 / 样式微调 / 快速只读审查附加 `-c model_reasoning_effort=low`；
    - 仅在极端疑难崩溃或大型架构重构时临时附加 `-c model_reasoning_effort=high`；
    - 单次委托尽量聚焦 1～2 个独立模块（避免单次塞入过大需求导致 50+ 轮串行等待），并在 Prompt 中要求合并只读探查命令、非必要不内部 `spawn_agent`。
  - 每次 Codex 完成后，主代理必须独立核验关键测试结果、跨端接口字段契约以及最终产物时间戳。

---

## 2. 版本号、构建与交付硬性规范

### Android 端（远程构建机 `pushme@10.21.6.111`）
- **构建与测试命令**：
  ```bash
  ssh -o BatchMode=yes pushme@10.21.6.111 "cd ~/workspace/myreader && export ANDROID_HOME=/home/pushme/Android/Sdk && /home/pushme/Android/gradle/gradle-8.9/bin/gradle testDebugUnitTest --rerun assembleDebug assembleRelease --console=plain --no-daemon"
  ```
- **严禁改动**：保留 `settings.gradle.kts` 阿里云镜像与 `gradle.properties` 中 `android.builder.sdkDownload=false`。
- **单调递增 `versionCode`**：每次修改 Android 代码必须同步递增 `app/build.gradle.kts` 中的 `versionCode`（按 `YYYYMMDDN` 递增，如 `202612070` → `202612071`）与 `versionName`，彻底杜绝覆盖安装时报「有更高的版本已安装」。
- **零警告交付**：Kotlin 编译 0 warning、`lintVitalRelease` 与 R8 混淆通过、全部 JVM 单测通过后，交付 `app-release.apk` 与 `app-debug.apk`。

### PC 桌面端（独立 Windows EXE）
- **必须重打包 EXE**：PC 端任何改动交付前都必须通过 `python z:\workspace\myreader\pc-companion\build_windows_exe.py` 重建 `pc-companion/dist/MyReaderDesktop.exe`（构建脚本会自动在本地 NTFS `%TEMP%` 构建以避开 SSHFS 文件锁）。
- **四步必检清单**：
  1. `python z:\workspace\myreader\pc-companion\test_pc_server.py` 全部通过；
  2. `node --check pc-companion/static/app.js` 与 `readers.js` 零语法错误；
  3. 校验 EXE 内嵌 `static/*` 与磁盘文件逐字节一致；
  4. `MyReaderDesktop.exe --smoke-test` 退出码为 `0` 且输出 `DESKTOP_EXE_SMOKE_OK`。

### Git 版本控制与任务完成自动上传 GitHub
- **远端仓库**：`origin` → `https://github.com/PushTracer/MyReader.git`（私有仓库，默认分支 `main`）。
- **Windows SSHFS Git 命令规范**：在 `Z:\workspace\myreader` 运行 Git 命令须带 `-c safe.directory='*'`（例如 `git -c safe.directory='*' status -sb`），避免 `dubious ownership` 报错，且禁止篡改全局 git 身份配置。
- **任务完成上传 GitHub 双重保障**：
  1. 智能体完成开发与验证、准备交付进入 `in_review` 前，须检查安全与 `.gitignore` 边界（严禁提交密钥、临时评论文件或未忽略的大体积构建产物），使用带任务编号的 commit message 提交并推送 `origin/main`（禁止 `--force` 强推），在交付评论中注明 commit SHA；
  2. MyReader 专用工作流在 `in_review` 与 `done` 之间配置了「`待上传 GitHub`」自动交接列（交接给 Mika）：验收移入该列后会自动复核/补推最新改动到 `origin/main`，核验一致后自动流转至 `done`。

---

## 3. 数据存储、无损升级与冷启动防闪退红线

- **Room 数据库迁移（`app/.../LibraryDatabase.kt`，当前 `version = 3`）**：
  - **严禁写裸 `ALTER TABLE ... ADD COLUMN` 迁移！** 平板/手机可能留存早期任意残缺 `v1`/`v2` 表结构（缺表、缺旧列、重复列、旧 hash）。
  - 每次变更 Entity 表结构必须递增 `version`，并沿用 `PRAGMA table_info` 探测 + `*_new` 无损建表拷数据替换模式（参考 `repairAndMigrateToV3`），覆盖 `1→N`、`2→N` 等全部跨版本路径，确保 100% 保留书籍、进度、书签、私密库与书源，且用真实 SQLite 模拟多版本旧库验证通过。
- **冷启动零崩溃防御**：
  - 所有 `SharedPreferences`（`getString`/`getBoolean`）、`EncryptedSharedPreferences`/Keystore 读取（`PrivacyVaultManager`、`GitHubSyncManager`）、皮肤 `DataStore`（保持 `ReplaceFileCorruptionHandler`）与 Room `Flow` 订阅（加 `.catch { emit(emptyList()) }`）必须做异常兜底，防止旧键类型错配（`ClassCastException`）或平板系统升级后 Keystore 异常（`SecurityException`）导致开屏闪退。
  - 禁止在 Android 主线程执行同步套接字绑定或重 I/O（`LanSyncServer.start()` 放 `Dispatchers.IO`）。
  - 保留 `CrashGuard.install(this)` 作为 `MyReaderApplication.onCreate()` 第一行，任何极端 ROM 异常下次启动自动弹出可复制诊断堆栈。
  - 自定义壁纸 / 漫画大图解码必须先 `inJustDecodeBounds = true` 按分辨率动态采样（防止平板高分屏 OOM）。
- **PC 仓库迁移与配置持久化**：
  - 用户选择的仓库目录持久化到 `%APPDATA%\MyReader\config.json`（测试必须通过 `MYREADER_CONFIG_FILE` 或参数隔离，禁止污染真实用户配置）。
  - 搬运目录前必须拦截同目录、父子嵌套目录、以及已含另一套 MyReader 元数据/保险箱的目标目录；搬运需保留 `.myreader_pc_meta.json`（重映射 `pathIds`）与 `.myreader_vault`，校验无误并热切换后再清理旧文件。

---

## 4. 跨端协议、局域网互连与视频流红线

- **媒体类型线协议统一**：Android 使用 `MediaType.fromWireName()` 兼容 `WORD/DOCX`、`PPT/PPTX`、`COMIC/CBZ`、`TEXT/TXT`，新增格式时双端必须同步映射。
- **视频 Range 206 断流防闪退（极高危）**：
  - HTML5 `<video>` 与 ExoPlayer 探测 MP4 元数据或拖拽进度条时，必然频繁强断已打开的 `Range: bytes=0-` 连接并触发 `SocketException: Broken pipe` / `BrokenPipeError` / `ConnectionResetError`。
  - Android `LanSyncServer` 必须保留 `CoroutineExceptionHandler` + `SupervisorJob` 独立客户端协程隔离 + `try/catch(IOException)`，绝不允许单个客户端断流击穿 `acceptJob` 或闪退进程。
  - PC `_stream_peer` 遇到客户端取消流必须静默关闭上游连接，不得误将整个对端仓库标记为离线。
- **不对称局域网、反向桥接与 Clash TUN**：
  - 局域网 IP 识别与自连拦截（`isSelfAddress`）必须持续过滤 `127/8`、`169.254/16` 与 Clash/Mihomo Fake-IP `198.18.0.0/15`。
  - 保持 `POST /api/handshake` 双向自动配对与 **PC 发起的 3-Worker 流式反向桥接**（`/api/bridge/poll|respond|proxy`）可用，解决 Windows 防火墙拦截「手机→电脑」入站问题。
  - 反向桥接下手机向电脑转存大文件走 `POST /api/lan/pull-item`（由 PC 直接从手机满速拉取，不受桥接 JSON 体积限制），且直传/拉取完成后均需递增 PC 内存 `libraryVersion`，让电脑书架 ~2.5s 内自动刷新提示。
- **PC 公网抓取 SSRF 与 Clash Fake-IP 兼容**：
  - 严格拦截回环、RFC 1918 私网、链路本地/云元数据（`169.254/16`）以及字面量 `198.18.x.x` 地址；**仅当目标为真实公网域名**经代理 TUN 解析出 `198.18.0.0/15` 时放行，保证代理环境下内置书源与 GitHub Legado 链接导入正常工作。

---

## 5. UI 架构、平板适配与防遮挡红线

- **位置状态提升与面包屑**：
  - 书架的当前仓库、文件夹、格式筛选、隐藏封面开关、远程目录缓存与滚动位置**禁止**只保存在会随打开阅读器而销毁的局部 `remember` 中；必须保留在顶层 `BookshelfViewState`（Android）与持久视图状态（PC）中，确保看完远程视频/文档返回时精准回到原位置。
  - 保持双端可见的 **「当前位置」可点击面包屑状态条**。
- **悬浮组件零遮挡**：
  - 后台任务悬浮条、Toast 与通知胶囊**严禁覆盖**平板左侧 `NavigationRail`、顶部标题栏与仓库切换器。平板与 PC 端统一锚定 **右下角紧凑可折叠卡片**；手机端锚定底部 Dock 上方。
- **封面生成与防窥模式**：
  - PC `PcThumbnailManager` 在 Windows 上通过原生 `IShellItemImageFactory`（必须确保 COM/GDI `HBITMAP` 零泄漏）+ `ffmpeg` 兜底生成视频与矢量 PDF 真实缩略图，且 `/api/thumb/{id}` 同时支持本机、直连局域网与反向桥接。
  - 双端必须全程尊重持久化的 **「隐藏封面」** 开关（覆盖本机书库、远程仓库、网格/列表与继续阅读条）；封面隐藏或 404 时必须显示居中类型图标，不得出现纯色空白块。
- **视觉与交互一致性**：
  - 双端统一 4 导航结构（`书库 / 发现 / 私密 / 工坊`）；**PC 端界面禁止使用 Emoji**，统一使用内联 SVG 图标；保持 120Hz 左右滑动翻页与日漫 RTL 模式完整可用。

---

## 6. 发现页（网文 & 日漫）与 Legado 3.0 书源约束

- **合规与内置源维护**：内置源仅收录合法公开/官方 API 源（当前 6 套：纵横中文网、SF轻小说、晋江文学城、维基文库、MangaDex 官方日漫源、小辣椒与胡萝卜）；新增内置源时递增种子版本号（Android `builtin_sources_seeded_vN` / PC `novelSourcesSeededVersion`），增量合并且不覆盖用户已导入的 Legado 书源。
- **规则解析易错点**：
  - Android 构造 `BookSourceEntity.tocSelector` 必须调用 `LegadoRuleEngine.encodeTocRule()`（内部分隔符为 `\u001F`，禁止手写 `|||`）。
  - 中文网文网页必须支持 HTTP 头与 `<meta charset>` 自动识别 `GB18030/GBK`，避免晋江及 `liufuyou/read` 大量中文站乱码。
  - 漫画规则需兼容末尾 `@src` 与协议相对路径 `//...`，支持 `tocSelector = "self"` 单话直读与静态目录源关键词过滤；MangaDex 适配器保持 `includeExternalUrl=0`、中文章节优先（`zh > zh-hk > en > ja`）、TLS 瞬断自动重试 1 次与日漫 RTL 翻页。
