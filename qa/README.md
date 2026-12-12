# MyReader 4.0 验收

## 构建与回归

在仓库根目录执行。Android 使用 Gradle 8.9、JDK 17 和 SDK 35。Windows 界面脚本需要 Edge 和 Python Playwright。

```sh
gradle testDebugUnitTest --rerun assembleDebug assembleRelease lintDebug --continue
python -m unittest discover -s pc-companion -v
node --check pc-companion/static/app.js
node --check pc-companion/static/readers.js
python pc-companion/verify_desktop_ui.py
python pc-companion/build_windows_exe.py
pc-companion/dist/MyReaderDesktop.exe --smoke-test
```

- `ReviewRegressionTest` 检查段落删除和插入、重复保存、表格写回、普通改字和目录失效。
- `WordProtectionTest` 覆盖图片和超链接顺序、样式、草稿、文件版本冲突、原子写入故障及解压上限。
- `ExperienceTest` 覆盖嵌套返回、读取上限、续传隔离和取消阻塞下载。
- PC 端使用回环服务和临时库，核对 900×600 和 1280×720 下的书库、密度、搜索、多选、返回、皮肤及私密空间。截图写入 pc-companion/build/ui。

## 真机性能采样

在已安装新版的授权调试设备上运行。脚本启动应用、重置本轮帧统计并采样，不清除应用数据，不改动显示设置。设备连接数超过一台时用 `--serial` 指定。

```sh
python qa/android_session.py --self-test
python qa/android_session.py --label pdf-120-default --seconds 40
```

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
