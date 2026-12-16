# MyReader — 双端原生全能阅读器与个人知识库

面向手机、折叠屏、平板与 Windows/macOS/Linux 桌面的双端高性能阅读与个人知识库应用：
- **Android 端 (`app/`)**：Android 8.0+ (API 26+)，Kotlin + Jetpack Compose + Material 3 + Room (v5 + FTS4) + Media3。
- **PC 桌面端 (`pc-companion/`)**：Python 服务端（SQLite WAL + 模块化 `pc_companion` 内部包）+ Edge WebView2 单实例托盘壳 + 原生 ES Modules 前端。

---

## 5.5.4 双端正式版

[版本说明与测试记录](docs/releases/v5.5.4.md) · [隐私空间检查与恢复](docs/Android-4.1.1-vault.md) · [构建与设备验收](qa/README.md)

- [4.2 书库回收站与去重](docs/4.2.0-storage.md) · [4.3 平板布局与高刷](docs/4.3.0-display.md) · [4.4 局域网重连](docs/4.4.0-lan.md)
- [4.5 章内检索和双页预读](docs/4.5.0-reading.md) · [4.6 小说漫画离线缓存](docs/4.6.0-offline.md) · [4.7 私密文件口令备份](docs/4.7.0-vault.md)
- [4.8 视频和文档恢复](docs/4.8.0-media.md) · [4.9 自制皮肤和动效](docs/4.9.0-skins.md) · [5.0 画中画、隐私与设置保存](docs/5.0.0-release.md)

升级前单独备份重要原件和私密文件，再使用相同签名的 APK 覆盖安装。遇到签名冲突请保留旧应用和数据。清除数据、卸载或重置密钥可能使私密文件永久无法解密。

## 发现与离线阅读

- 发现页分小说和漫画。小说可从四大名著开始，漫画可打开《小辣椒与胡萝卜》的完整目录。输入书名后可按来源筛选，支持管理多个书源及导入 Legado 规则。
- Android 支持粘贴作品链接。没有匹配规则的页面按当前类型尝试解析。搜索逐源返回，点失败详情可查看原因。自动检测会试读章节，漫画还会请求首图，使用移动网络时请注意流量。
- 可按标题或序号查找章节，切换正倒序不改变章节编号。Android 每批最多保存小说 80 章或漫画 15 话，支持从当前章节、单章或指定范围下载。离线文件以 TXT 或 CBZ 加入书库。
- 目录与正文依赖站点开放情况。遇到 429 请等待，遇到登录、订阅或官方客户端限制请按站点说明处理。Windows 仅为指定内置 HTTPS 域名使用已配置的本机回环 HTTP 代理，遵守系统代理例外列表。
- 阅读记录按来源和作品地址区分。追更和最近阅读用于回到原进度，需要离线阅读请主动保存文件或缓存章节。

## 书库与局域网

- 长按书目进入多选。在「更多选项」切换密度、封面和阅读推荐。平板和 PC 按可用宽度调整布局。
- 局域网视频、音频与图片通过 URL 打开。PDF、Office、小说等先接收到应用临时缓存，进度条可取消，退出清理。只有主动保存的公开文件支持根据内容指纹恢复下载。
- Word 写回前检查原件版本并回读临时结果。无法安全处理的复杂结构或不支持原子替换的存储位置会报错并保留原件。
- [构建验证与真机性能采样](qa/README.md)

## 核心功能一览

- **高审美皮肤与动态氛围引擎 (`core/skin` & `core/effects`)**
  - Android 版内置 12 套主题，包括雨过天青、月落松雪、胭脂茶笺、琥珀书灯、息墨和留白。支持预览、性能分档和异常启动回退。
  - 可视化自制皮肤工坊：定制底色、主题色、透明度、圆角、本地壁纸与零分配氛围特效（樱花、初雪、流萤、星尘、水墨、AGSL 极光着色器），支持 `.mrskin` 便携皮肤包导入导出。
- **全格式阅读与平板生产力 (`feature/pdf`, `feature/reader`, `feature/comic`, `feature/word`, `feature/ppt`, `feature/tablet`)**
  - **PDF**：目录大纲、全文检索、文字选区、密码文档、智能切白边、高清瓦片与双页对开/条漫滚动；支持相册/文件夹流式合成 PDF 与高画质压缩瘦身。
  - **TXT / EPUB**：自动编码识别（UTF-8 / GB18030 / GBK）、CSS 排版与插图、繁简切换、自定义字体、划线批注与系统/自定义 TTS 听书。
  - **漫画与图片**：支持 CBZ / CBR / CB7 与文件夹直读、日漫 RTL 翻页、连续条漫竖滑、自动切白边与高刷新率请求。
  - **Office 文档**：原生 OOXML DOCX 轻量阅读与增量保真写回；PPTX 坐标级版式还原与演讲备注查看。
  - **音视频**：Media3 硬解与 PC 端 `ffmpeg` 无感转封装兜底、内嵌音轨/字幕（SRT/VTT/ASS）、AB 复读、画中画（PiP）与本地有声书（MP3/M4B）。
  - **平板外设**：触控笔（Stylus）批注与防掌触、外接键鼠快捷键。
- **AI 伴读与统一剪藏笔记工作流 (`feature/knowledge`, `pc_companion/{assistant,notes}`) — Stage 6**
  - **自定义 / 本地 OpenAI 兼容 AI 伴读**：支持自行配置公网 HTTPS OpenAI 兼容 API 或本机 Ollama / LM Studio（零强绑云服务；Android 使用 `EncryptedSharedPreferences`，Windows 使用 DPAPI `CryptProtectData` 安全存密钥），提供**划词释义、对照翻译、基于已读进度防剧透的前情提要、章节/全书大纲、人物关系梳理与跨书库笔记问答**。
  - **统一笔记中心与 Obsidian / Notion 导出**：将 PDF 批注/手写笔迹、TXT/EPUB 划线摘录与视频时间戳截图笔记统一归集，支持按书籍与标签筛选及全文检索，并一键导出包含 YAML Frontmatter、`[[wikilinks]]` 双向链接与截图/SVG 附件的标准化 Markdown ZIP 文件夹。
- **零信任加密隐私空间与安全防线 (`core/privacy`, `pc_companion/vault`)**
  - 分块 AES-256-GCM（`MRV1` 文件头纳入 GCM AAD 认证）、生物识别 + 访客伪装密码、顶层统一 `FLAG_SECURE` 防截屏与切后台自动锁定、隐私索引加密与视频流式解密。部分文档使用应用私有临时缓存，退出后清理。
  - 局域网配对令牌鉴权（Bearer / HMAC）、收紧同源 CORS、公网抓取与代理重定向 SSRF 校验（同时兼容 Clash/Mihomo TUN `198.18.0.0/15` Fake-IP 公网域名解析）。
- **双端无缝协同与外部存储生态 (`core/lan`, `core/external`, `core/cloud`, `pc_companion/{lan,bridge}`) **
  - 二维码配对、UDP/mDNS 局域网发现、内容指纹增量双向同步（进度/书签/书源）、大文件分片断点续传、PC 3-Worker 反向桥接穿透防火墙。
  - 支持 WebDAV、OPDS 在线书库、GitHub 云同步与 Android SAF 零拷贝文件夹挂载。
- **在线发现与 Legado 3.0 兼容引擎 (`feature/reader/scraper`, `pc_companion/discovery`)**
  - 内置 6 套合规公开/官方源（纵横中文网、SF轻小说、晋江文学城、维基文库、MangaDex、小辣椒与胡萝卜），支持 XPath、CSS、JSONPath、受限沙箱 JS 转换、持久化 CookieJar 与网文/漫画自动追更缓存。

---

## 工程模块化架构

- **Android 端 (`app/src/main/java/com/myreader/`)**：
  - `MyReaderNavigation.kt` + `MyReaderApp.kt` + `ReaderDestination.kt`：基于 `ViewModel` + `StateFlow` 与 `navigation-compose` (`NavHost`) 管理顶层路由与跨屏状态。
  - 按域拆分界面与表现层：`feature/bookshelf/{BookshelfScreen,BookshelfDialogs,BookshelfPresentation}.kt`、`feature/reader/scraper/{WebNovelScreen,DiscoveryPresentation}.kt`、`core/lan/{LanSyncClient,LanDownloadTransfer,LanSyncServer,LanHttp,LanPortalPresentation}.kt`、`feature/knowledge/{ReadingAssistant,Notebook,KnowledgeScreens}.kt`、`feature/video/VideoClipping.kt`。
  - `app/proguard-rules.pro` 仅保留 `@kotlinx.serialization.Serializable` 序列化模型与 `ViewModel` 构造，支持 Release R8 混淆与资源压缩。
- **PC 端 (`pc-companion/`)**：
  - `pc_companion/` 模块化内部包：`{common, readers, thumbnails, tasks, storage, discovery, bridge, lan, vault, notes, assistant, server}.py`，`pc_engines.py` 与 `myreader_pc_server.py` 保持兼容入口契约。
  - 前端零构建原生模块化：`static/modules/{assistant,notes,icons,skins,utils,text_pagination,media_helpers}.mjs` 与 `static/css/{base,shell,library,readers,discovery,vault,notes,overlays,repositories,studio}.css`。

---

## 本地构建与自动化测试

### Android 端
```bash
# 运行全部 JVM 单元测试（含 Room 跨版本迁移、协议、全格式解析、AI/笔记与导航测试）
gradle testDebugUnitTest lintDebug

# 构建 Debug 与 Release（R8 + lintVitalRelease）
gradle assembleDebug assembleRelease
```

### PC 桌面端
```bash
# 运行 PC 服务端与 Stage 6 全量单元测试
python -m unittest discover -s pc-companion -p "test_*.py" -v

# 校验前端 JS / MJS 语法
node --check pc-companion/static/app.js
node --check pc-companion/static/readers.js

# 重打包 Windows 单文件桌面应用并校验内嵌静态资源一致 + 冒烟测试
python pc-companion/build_windows_exe.py
```

详细操作与 HTTP API 文档见 [pc-companion/README.md](pc-companion/README.md)。
