# MyReader — 安卓端原生高性能全能阅读器

一款面向手机、折叠屏与平板的 Android 原生高性能阅读与媒体应用（Android 8.0+ / API 26+，Kotlin + Jetpack Compose + Material 3 + Media3）。

## 核心功能一览

- **高审美皮肤与特效引擎 (`core/skin` & `core/effects`)**
  - 内置 6 款精选主题：**宣纸雅韵、深邃暗夜、林间雾绿、樱吹雪、极光流影、羊皮古卷**。
  - **可视化自制皮肤工坊**：自由定制底色、主题色、卡片透明度与圆角、自定义本地壁纸（含模糊与遮罩）、字体风格与动态特效；支持导出/导入便携 `.mrskin` 皮肤包。
  - **零分配氛围特效**：樱花花瓣、初雪、林间流萤、星尘、水墨云岚、宣纸纸纹以及 Android 13+ AGSL 流体极光着色器。
- **功能一阶段：PDF 阅读、多图合成与双端存储 (`feature/pdf`, `core/storage`, `core/cloud`)**
  - 高性能异步 `PdfRenderEngine`（内存自适应 LruCache + 相邻页预渲染 + 智能切白边）。
  - 针对多图/漫画 PDF 优化：点击右侧翻下一页、点击左侧上一页、点击中间呼出玻璃控制栏、日漫右翻模式、锁定跨页缩放、平板横屏双页对开与纵向连续滚动。
  - **流式多图合成 PDF**：支持相册多选与整文件夹导入，按修改时间 / EXIF 拍摄时间 / 自然文件名 / 大小排序与手动微调，逐张流式封装避免 OOM。
  - 本地 Room 书架管理 + 轻量 GitHub 云存储（进度同步与仓库文件存取）。
- **功能二阶段：全功能文字阅读与网文爬取 (`feature/reader`)**
  - 支持 TXT（UTF-8 / GB18030 / GBK 自动编码识别、超大文件字节偏移流式分章）与 EPUB。
  - 自定义字号/行距/页边距/衬线无衬线、多套护眼配色、目录跳转、全文检索、正则内容净化、书签、自动滚屏与系统 TTS 听书。
  - **网文抓取与书源**：支持直接输入任意小说网站 URL 智能探测搜书/解析目录，或配置自定义 CSS 选择器书源，一键整本下载到本地 TXT 并加入书架。
- **功能三阶段：Word (`.docx`) 轻量阅读与修改 (`feature/word`)**
  - 原生轻量 OOXML 解析与保真写回（保留原 `.docx` 样式与资源节点），支持重排阅读、段落与 H1–H3 标题、加粗/斜体/下划线/对齐/项目符号、表格单元格编辑、撤销重做、覆盖保存与另存为。
- **功能四阶段：高性能视频播放与加密隐私空间 (`feature/video`, `core/privacy`)**
  - Media3 (ExoPlayer) + SurfaceView 硬件解码，支持左滑调亮度、右滑调音量、横滑快进退、长按 2.0x 倍速、外挂字幕（SRT/VTT）、画面比例与画中画（PiP）。
  - **硬件级分块 AES-256-GCM 加密隐私空间**：支持指纹/面容与 PIN 解锁（含访客伪装密码）、强制防截屏（`FLAG_SECURE`），通过自定义 `EncryptedVaultDataSource` 实现大视频 **O(1) 随机定位、零明文临时文件落盘**直出硬解播放。

## 本地构建

```bash
# 运行核心引擎单元测试
./gradlew testDebugUnitTest

# 构建 Debug APK
./gradlew assembleDebug
```

详细架构与规划见 [DEVELOPMENT_GOALS.md](DEVELOPMENT_GOALS.md)。
