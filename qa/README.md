# MyReader 5.0 验收

## 发现页真实书源测试

常规 JVM 回归和桌面界面测试无需访问外部书源。以下两条命令主动访问公开书源，在临时目录验证后删除测试内容，不使用个人书库。联网波动、请求限流与站点修改可能导致测试失败，应按失败阶段排查。

```sh
gradle -PliveDiscovery=true testDebugUnitTest --rerun --tests '*LiveDiscoveryTest'
python pc-companion/verify_discovery_ui.py
```

- Android 的 LiveDiscoveryTest 运行在构建机 JVM，使用与应用相同的引擎搜索 SF 轻小说和《小辣椒与胡萝卜》、解析目录、下载选中的公开章节并回读 TXT 和 CBZ。APK 不包含测试样本。
- Windows 测试通过 Edge 操作发现页，使用维基文库和漫画站点，检查上下章、恢复阅读、下载及本地阅读接口。可传入 novel 或 comic 单独执行。
- 真机还应测试快速切换两次搜索后立即进入章节、网络中断时返回、恢复横竖屏、条漫和 RTL 翻页、离线打开、低存储及升级后保留已导入源。测试账号和私人内容不要写入日志。

## 构建与回归

在仓库根目录执行。Android 使用 Gradle 8.9、JDK 17 和 SDK 35。Windows 界面脚本需要 Edge 和 Python Playwright。

```sh
gradle testDebugUnitTest --rerun assembleDebug assembleRelease lintDebug --continue
python -m unittest discover -s pc-companion -v
node --check pc-companion/static/app.js
node --check pc-companion/static/readers.js
python pc-companion/verify_desktop_ui.py
python pc-companion/benchmark_desktop.py
python pc-companion/build_windows_exe.py
pc-companion/dist/MyReaderDesktop.exe --smoke-test
```

- `ReviewRegressionTest` 检查段落删除和插入、重复保存、表格写回、普通改字和目录失效。
- `WordProtectionTest` 覆盖图片和超链接顺序、样式、草稿、文件版本冲突、原子写入故障及解压上限。
- `ExperienceTest` 覆盖嵌套返回、读取上限、续传隔离和取消阻塞下载。
- PC 端使用回环服务和临时库，核对 900×600 和 1280×720 下的书库、密度、搜索、多选、返回、皮肤及私密空间。截图写入 pc-companion/build/ui。

## Windows 基准与跨端备份

- benchmark_desktop.py 在临时目录生成 1,000 本 TXT，记录索引初始化、重扫、目录快照及其中一本 96 章中文小说的检索耗时。测试检查书目数、章节数和命中数。对比时请使用同一设备、相同存储介质、相同 Python 环境，多次运行。首次检索指本轮首次调用，不保证清空系统文件缓存。
- JVM 测试生成合成备份后，在仓库根目录运行 `node pc-companion/test_portable_vault.mjs app/build/portable-test/android.mrb app/build/portable-test/windows.mrb`。脚本核对 Android 输出与预期字节，生成桌面样本。反向用例使用已知的桌面样本。请只用合成数据。
- 桌面界面测试连续触发 41 次缩放输入，检查保存次数、最后一次设置与重新加载后的值。

## 真机性能采样

在已安装新版的授权调试设备上运行。脚本启动应用、重置本轮帧统计并采样，不清除应用数据，不改动显示设置。设备连接数超过一台时用 `--serial` 指定。

```sh
python qa/android_session.py --self-test
python qa/android_session.py --label pdf-120-default --seconds 40 --refresh-hz 120
```

可选参数 `--refresh-hz` 用于指定参考刷新率。120 Hz 对应约 8.33 毫秒一帧。脚本统计有效样本中超过参考时长的帧数和占比，保留系统的卡顿统计。该参数不会设置或检测面板刷新率。自动变频时请分段记录系统实际值，避免把超预算占比直接当成掉帧率。

每次选同一份测试文件并按同一路线连续翻页、快速滚动和退出。各场景重复三次。另测默认皮肤与特效皮肤、60 Hz 和设备支持的高刷模式。用系统显示刷新率指示确认实际刷新率。标签只用于区分记录。仅将进程原先不存在且系统报告冷启动的记录计入冷启动对比。帧分位数来自 gfxinfo 可用的最近样本，内存峰值为定时采样最大值。视频硬解表面需要单独观察。

## 设备验收清单

| 场景 | 通过条件 |
|---|---|
| 360 dp 和大字号 | 书库、LAN、Word 工具栏可触达，搜索和多选先于应用退出 |
| 平板横竖屏与分屏 | 书库列数适应可用空间，宽屏 PDF 侧栏可显示缩略图和批注，网文可对照搜索结果与目录 |
| Word | 含图表原件改字、插段、插表并连续保存，重开结果与编辑器一致。离开有确认，冲突时保留原件 |
| 预览 | 两台设备配对，下载大 PDF 到一半取消，随后打开另一项，旧任务不抢前台。退出恢复设备、筛选和位置 |
| 中断与续传 | 保存带内容指纹的公开文件，断网或中止进程后重连同一设备。仅原版本可继续，进度与书签可恢复 |
| 皮肤与视频 | 导入用户皮肤并预览，确认后再应用。视频开启设置转画中画，检查无遮挡、后台暂停和私密返回 |
| 升级 | 使用相同签名覆盖安装，检查现有书库、书签、书源、私密库与自制皮肤 |
| 私密大文件 | 使用有副本的文件中断导入，检查残留。已登记文件受保护，可能完整的密文可先验证，清理前复核文件变化 |
| 视频隐私 | 公共视频切入画中画，拒绝权限时可继续操作。私密和远程加密视频回到桌面不自动浮窗，后台听音通知隐藏标题 |
| 跨端备份 | 用独立口令在另一设备恢复测试文件，核对内容和进度，错误口令及取消不覆盖原件 |
