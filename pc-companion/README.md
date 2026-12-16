# MyReader PC Companion

MyReader PC Companion runs the desktop library and readers on Windows, macOS, and Linux. It also serves the library to MyReader Android over the local network.

## Run MyReader

### Windows

Double-click **`pc-companion/dist/MyReaderDesktop.exe`** to open MyReader in a native Edge WebView2 window. The executable bundles Python and the desktop interface. It uses the Microsoft Edge WebView2 Runtime installed in Windows and opens a browser window if WebView2 is unavailable. Closing the native window keeps MyReader in the Windows notification area. Use the tray menu to reopen it, copy the LAN address, pause sharing, or exit. A second launch activates the running desktop and forwards any file or folder arguments.

The default library is **`%USERPROFILE%\MyReaderStorage`**. MyReader keeps the WebView2 profile in **`%LOCALAPPDATA%\MyReader\WebView2`**. The default loopback port is **18923**. MyReader opens a running MyReader server on that port when available, or picks a free port if another application occupies it. Site data such as local storage is scoped to the loopback port.

Drag files or folders into the native window to add hard links or move them into the library on the same volume. Ctrl+O opens files, Ctrl+Shift+O picks a folder, Ctrl+W closes the active document, Ctrl+R refreshes the workspace, Ctrl+, opens settings, and F11 toggles fullscreen. The file menu also offers the Windows Recycle Bin.

### Rebuild the Windows executable

From the repository root on Windows, use Python 3.10 or later.

~~~powershell
python -m pip install -r pc-companion/requirements.txt PyInstaller "pywebview>=6.2,<7" Pillow
python pc-companion/build_windows_exe.py
~~~

The build writes **`pc-companion/dist/MyReaderDesktop.exe`** and generates **`pc-companion/assets/myreader.ico`**. Add **`--icon-only`** to regenerate the icon by itself.

Run the executable smoke test in PowerShell with redirected output so PowerShell waits for the GUI executable. A successful run prints **`DESKTOP_EXE_SMOKE_OK`** and exits with code **0**.

~~~powershell
$smokeLog = New-TemporaryFile
try {
    $smoke = Start-Process .\pc-companion\dist\MyReaderDesktop.exe -ArgumentList '--smoke-test' `
        -RedirectStandardOutput $smokeLog.FullName -Wait -PassThru
    Get-Content $smokeLog.FullName
    if ($smoke.ExitCode -ne 0) { throw "MyReader smoke test exited with code $($smoke.ExitCode)" }
} finally {
    Remove-Item -LiteralPath $smokeLog.FullName
}
~~~

### Run from Python

Install **Python 3.10 or later**. On macOS or Linux, run the desktop launcher from the repository root. Windows also provides **start_pc_app.bat** for running from Python.

~~~sh
sh pc-companion/start_pc_app.sh
~~~

App mode opens Edge, Chrome, or Chromium in a standalone window. It opens the default browser when one of those executables is unavailable. To run only the server, use **start_pc_server.bat** or **start_pc_server.sh**, then visit [http://127.0.0.1:18923](http://127.0.0.1:18923).

Run the server directly to select storage folders or an HTTP port.

~~~sh
python pc-companion/myreader_pc_server.py --app --dir "/path/to/MyReader" --dir "/path/to/Movies" --port 18923
~~~

The default library is **~/MyReaderStorage**. The first storage folder receives imports and generated files. Additional folders join the library on rescan. With no **--dir** argument, the desktop and server load the saved storage location from **%APPDATA%\MyReader\config.json** on Windows or **~/.config/myreader/config.json** on macOS and Linux. Set **MYREADER_CONFIG_FILE** to use another config file. Use **--name** to set the device name and **--no-beacon** to disable UDP announcements. Android can still connect by the IP address and HTTP port printed at startup.

## Desktop features

- **Library and readers** support file rename, folder tags, bookmarks, progress, reader settings, searchable TXT and EPUB chapters, PPTX slides and notes, editable DOCX text, image details, and PDF page counts. DOCX editing retains the document package and formatting. Files in hidden directories are excluded from the library.
- **Comics and covers** stream naturally sorted CBZ and ZIP image pages directly from the archive. The library indexes archives with at least one safe, unencrypted stored or deflated image entry up to 40 MiB. Thumbnails use image files, the first comic page, EPUB cover metadata or images, and embedded PDF JPEGs. Windows Shell supplies video and document thumbnails when a matching provider is installed. MyReader uses the built-in Windows PDF renderer for vector PDFs when the Shell provides no thumbnail, and tries **`ffmpeg`** on `PATH` when it needs a video frame. The **`.myreader_thumbs`** disk cache can be reclaimed in Storage Sense.
- **Bookshelf privacy and navigation** let you hide cover images in the local shelf, remote shelves, and Continue Reading with **隐藏封面** beside the view switch. The preference is saved on the PC and mirrored in the browser for startup. **当前位置** shows the repository, folder, and format filter. Closing a reader restores the shelf and its scroll position.
- **AI reading assistant & unified notes workflow** configure custom OpenAI-compatible endpoints (HTTPS public APIs or loopback Ollama / LM Studio, stored via Windows DPAPI on Windows). Readers provide non-intrusive word definition, translation, spoiler-safe progress recaps, chapter/book outlines, character relationships, and cross-library Q&A grounded in personal notes. PDF annotations, TXT/EPUB clippings, and video timestamp screenshots converge in the unified Notes Center with tag/text filtering and one-click Obsidian/Notion-friendly ZIP export (`index.md`, `books/*.md`, `notes/*.md`, `assets/*.jpg` with YAML frontmatter and `[[wikilinks]]`).
- **Modular architecture** splits the backend into the `pc_companion` package (`common`, `readers`, `thumbnails`, `tasks`, `storage`, `discovery`, `bridge`, `lan`, `vault`, `notes`, `assistant`, `server`) while keeping `pc_engines.py` and `myreader_pc_server.py` backwards-compatible, and organizes the browser frontend into native ES Modules (`static/modules/*.mjs`) and domain CSS (`static/css/*.css`) with zero mandatory build chain.
- **Vault** stores browser-encrypted blobs and thumbnails under **.myreader_vault** in the primary storage folder. Real and decoy lists use separate metadata flags. The browser derives keys locally, and the server stores ciphertext, salts, verifiers, and file metadata. Use the loopback URL or app mode for the browser's Web Crypto secure context.
- **Background tools** can stitch images into a PDF, recompress supported JPEG streams in scanned PDFs, and pull files from peers. The task center keeps status and results across browser sessions and server restarts. Interrupted jobs appear as failed after restart.
- **Storage Sense** reports media usage, largest files, size-based duplicate candidates, and reclaimable temporary files. Cleanup skips indexed files, active staging files, links, and the vault.
- **Discovery (发现)** searches Legado 3.0 novel and comic sources. It shows results beside the editorial detail and chapter list on wide screens. On narrow windows and portrait tablets, open a result and use **返回结果** to return to the list. Read novels with the chapter buttons or arrow keys. Read comics in vertical strip mode or swipe through pages horizontally with optional right-to-left navigation.
- **LAN repositories** support UDP discovery on port **18924**, saved peer addresses, remote catalogs, and live previews with progress saved on the source device. Downloads can import files with bookmarks and progress. Handoff checks known peer catalogs in parallel within a 1.5-second window and offers the newest item when it is more recent than the indexed PC library. Run on a trusted local network.

Pillow is optional. Installing it enables EXIF fields, conversion from supported raster formats, JPEG recompression, and Windows Shell thumbnails. The standard-library fallback serves embedded cover images and standalone images up to 250 KiB in their original format. It also reads PNG/JPEG dimensions and creates PDFs from JPEGs directly. PDF info estimates page counts. Compression preserves the source bytes when it cannot safely rewrite the layout, including encrypted PDFs, incremental revisions, and xref streams.

### Change the storage location

From the local desktop, use the folder button under **本机书库** or choose **工坊与洞察 → 存储与仓库位置 → 修改仓库位置**. Enter a path or use the Windows folder picker. With automatic migration selected, MyReader copies and verifies the primary library and encrypted vault in the background, retains item IDs and reading metadata, and removes the verified originals after switching. Select a separate destination without an existing MyReader library or vault for migration. Clear the checkbox to leave the original library in place and switch to the new path. A fresh destination also inherits settings, paired devices, and book sources.

### Legado sources and offline reading

Discovery comes with six built-in sources.

- **小说** includes 纵横中文网, SF轻小说, 晋江文学城, and 中文维基文库. Try **剑来**, **异世界**, or **穿书**. Zongheng VIP chapters direct readers to the publisher. JJWXC lists free chapter links and supports legacy GB18030 pages.
- **漫画** includes the MangaDex API and the official Chinese Pepper&Carrot catalog. Try **一拳超人**, **孤独摇滚**, or **飞行魔药**. MangaDex prefers Simplified Chinese, Traditional Chinese, English, then Japanese for the same chapter number. The reader opens MangaDex in right-to-left page mode. Use **日漫右向左翻页** to switch direction and **条漫竖滑** for vertical scrolling.

The v2 source migration merges the four new sources into libraries seeded by v2.7.0, including libraries with imported Legado sources. Open **发现 → 书源仓库 → 恢复内置推荐源 (6)** to add or re-enable all six current sources.

Open **发现 → 导入 Legado 书源** to import an HTTP or HTTPS link, paste JSON, or choose a local **.json** file. The importer accepts a single source or an array up to 15 MiB. It supports novels (`bookSourceType: 0`) and comics (`bookSourceType: 2`), merges duplicate URL and name pairs, and preserves local enable or disable choices on repeat imports.

The `liufuyou/read` repository currently publishes two **novel-only** collections. Paste either raw file URL into the network importer, or download the file and use the local import tab. Import a separate Legado JSON export with type 2 entries for comics.

- [YCK novel sources](https://raw.githubusercontent.com/liufuyou/read/main/sources/yck-novel.json)
- [Yiove novel sources](https://raw.githubusercontent.com/liufuyou/read/main/sources/yiove-novel.json)

Use **书源仓库** to search by name or group, filter by type, enable, disable, or delete sources and clear a whole type. In Discovery, choose a search source to narrow large collections, and use the source chips to filter multi-source results. The **原生兼容** badge indicates that the importer detected no JavaScript. Sources marked **含 JS 脚本（受限执行）** can use small `@js:` or `<js>…</js>` transforms. The JavaScript context receives structured rule data. It has no browser, HTTP, filesystem, or Java APIs. Script-driven sign-in and bundled `jsLib` code are unsupported. The HTTP client persists received cookies per source and exact origin.

The rule evaluator handles XPath (including `@XPath:`), **{{key}}**, **{key}**, **{query}**, and **{{page}}** (the first search page), HTTP POST request options with charset and headers, common JSONPath, chained Legado HTML selectors, basic CSS, fallback **||**, combination **&&**, and **##regex##replacement**. A **self** chapter list opens the work as one chapter. Custom regex sources use **{query}** and named **url**, **title**, and **content** groups.

Choose **加入追更** to add a title to **追更书架**. MyReader checks the catalog about every six hours while the PC service runs. Use **检查更新** to check immediately or **缓存未下载章节** to cache missing chapters. Text chapters become individual TXT files and comic chapters become individual CBZ files in the library’s **Subscriptions** folder. A failed or cancelled task keeps completed chapters available for the next attempt.

Choose chapters under **缓存 TXT 到书库** or **打包 .cbz 到书库**. Comic packaging runs in the background and registers the completed archive in the library under **漫画订阅/**. Images retain chapter and page order. Online sources, image proxy requests, and network imports validate resolved addresses on every redirect. Public domain names can resolve to Clash/Mihomo TUN Fake-IP addresses in `198.18.0.0/15`. Direct URLs using those addresses and private, loopback, or link-local destinations remain blocked. The image proxy sends the source referrer and limits each raster image to 15 MiB.

## HTTP API

All paths below are under **/api**. JSON responses from the desktop list routes wrap their results using the keys consumed by the desktop UI.

| Area | Routes |
| --- | --- |
| Android LAN compatibility | GET **/info**, **/catalog**, **/bookmarks/{id}**, and **/file/{id}**. HEAD **/file/{id}**. POST **/handshake**, **/progress**, and **/upload**. DELETE **/file/{id}**. |
| Library | GET **/library/version** reads the in-memory version, item count, root, and last event. POST **/library/rescan**, **/library/rename/{id}**, **/library/folder/{id}**, and **/library/reveal/{id}**. GET/POST **/library/folders**. POST **/bookmarks/{id}** and DELETE **/bookmarks/{id}/{bookmarkId}**. |
| Readers | GET **/reader/text/{id}/chapters**, **/chapter/{index}**, and **/search** under the same text reader prefix. GET **/reader/pptx/{id}** and **/reader/pptx/{id}/media/{mediaName}**. GET/POST **/reader/docx/{id}**. GET **/reader/image/{id}/exif** and **/reader/pdf/{id}/info**. |
| Comics and thumbnails | GET **/reader/comic/{id}** for page metadata and **/reader/comic/{id}/page/{index}** for a zero-based image page. GET **/thumb/{id}** for a cached thumbnail or `404` when unavailable. |
| Reading insights and notes | GET **/stats** for totals and heatmap data. POST **/stats/session** with `itemId`, `title`, `mediaType`, `seconds`, and `units`. GET **/notes/all** (`?book=...&tag=...&text=...`), POST **/notes/{id}** (`annotation`, `clipping`, `screenshot`), GET **/notes/{id}/{noteId}/image**, DELETE **/notes/{id}/{noteId}**, GET **/notes/export.md**, and GET **/notes/archive.zip** (Markdown ZIP with stable paths, topic links, YAML and a manifest) or same-origin POST **/notes/incremental.zip** with the previous `manifest.json` and the same book/tag/text scope (does not delete local files). POST **/bookmarks/{id}** accepts an optional `note`. |
| AI reading assistant | GET/POST **/assistant/settings** (loopback-only same-origin; protects API keys via Windows DPAPI) and POST **/assistant/ask** (`definition`, `translation`, `recap`, `chapter-outline`, `book-outline`, `relationships`, `library-qa` with explicit `send: true`). For `library-qa`, first POST the question and optional scope to **/assistant/preview**; pass the resulting digest as `evidenceDigest` when explicitly sending. Preview is local and never calls the model. |
| Vault | GET/POST **/vault/config**. GET **/vault/items?decoy=0** or **?decoy=1**. POST **/vault/upload**. GET/POST **/vault/thumb/{id}**. GET/HEAD **/vault/blob/{id}** with byte ranges. DELETE **/vault/item/{id}**. |
| Tasks, storage, and PDF | GET **/tasks**, **/storage/analyze**, and **/storage/location**. POST **/storage/pick-folder** and **/storage/relocate** are loopback-only. Relocation accepts `targetDir` and `migrateFiles` and returns a `taskId`. POST **/tasks/{id}/cancel**, **/tasks/clear**, **/storage/clean-cache**, **/tools/pdf-compress**, and **/tools/images-to-pdf**. |
| Discovery | GET/POST **/novel/sources**. DELETE **/novel/sources/{id}**. POST **/novel/import-legado**, **/novel/restore-builtins**, **/novel/sources/toggle**, **/novel/sources/clear**, **/novel/search**, **/novel/chapters**, **/novel/chapter-content**, **/novel/save-book**, and **/novel/save-comic**. GET **/novel/image-proxy**. |
| Peers and settings | GET **/lan/diagnostics**, **/lan/peers**, **/lan/peer-catalog**, and **/lan/handoff**. POST **/lan/peers/add**, **/lan/peers/remove**, **/lan/handshake-peer**, **/lan/fix-firewall**, **/lan/pull**, and **/lan/sync-progress**. DELETE **/lan/peers**. GET/POST **/settings**. |

### Discovery requests

| Route | Request and response |
| --- | --- |
| POST **/novel/import-legado** | Pass `url` or `jsonText`. Returns `imported` (added or updated records), `novelCount`, `comicCount`, `jsScriptedCount`, and `sources`. The three type and script counts describe the deduplicated input. |
| POST **/novel/restore-builtins** | Send an empty body. Returns `ok`, `restored` (number added or reset), and the merged `sources`. |
| POST **/novel/sources/toggle** | Pass `id` and boolean `enabled`. Returns the updated source. |
| POST **/novel/sources/clear** | Pass `sourceType` as 0, 2, or null. Returns `clearedCount` and remaining `sources`. Omit the type to clear all sources. |
| POST **/novel/search** | Pass `query`, optional `sourceType` (0, 2, or null), and optional `sourceId`. Results include `bookUrl`, `author`, `intro`, `coverUrl`, `referer`, `sourceType`, `sourceName`, and `sourceId`. |
| POST **/novel/chapters** | Pass `bookUrl` and `sourceId`. Returns `chapters` and available Legado book details. |
| POST **/novel/chapter-content** | Pass `chapterUrl` and `sourceId`. Returns `content`, `images`, `referer`, and `sourceType`. |
| GET **/novel/image-proxy** | URL-encode `url` and optional `referer` and `sourceId` in the query string. Returns the verified raster image bytes. |
| POST **/novel/save-comic** | Pass `title`, `sourceId`, and an ordered `chapters` array of `{title, url}` entries. Returns a `taskId` for **/tasks**. |

### Paired repositories

Open **连接同步仓库** or **局域网互联** to copy a PC address from **本机局域网访问地址**. MyReader lists private LAN IPv4 addresses first and filters out loopback, link-local APIPA, and `198.18.0.0/15` TUN addresses. Discovery uses `255.255.255.255` and each detected subnet's broadcast address. For example, `10.234.92.131/16` broadcasts to `10.234.255.255`.

If the phone cannot open the PC address, connect to the phone from the PC. MyReader verifies both directions and shows **双向直连** when the phone can reach the PC. If the phone supports the reverse bridge, the PC opens three outbound long polls and the phone can browse the PC library over the connection marked **反向桥接直通 · 免防火墙**. Older peers can still appear as **仅单向**. Use **重新双向握手** after your network changes. A running bridge retries phone outages and stops when you remove the paired repository or exit the server.

On Windows the address card shows network profiles and whether the MyReader rules are enabled. Click **放行防火墙端口** in the PC desktop window to allow the local subnet on the active HTTP port (default TCP `18923`) and UDP discovery port `18924`. Windows requests administrator authorization when needed. On a network that blocks phone-to-PC connections, use the PC-initiated bridge if the PC can reach the phone.

POST **/api/lan/peers/add** with JSON `{"host":"192.168.1.20","port":18923}` to probe the peer, save it under `pairedPeers` in **.myreader_pc_meta.json**, and handshake. The response is the peer object. POST **/api/lan/handshake-peer** with the same fields to recheck a saved peer. The server also handshakes with saved peers in the background on startup. An incoming POST **/api/handshake** checks the request source IP first, then unique LAN IP candidates, and saves the peer if its **/api/info** is reachable.

GET **/api/lan/peers** returns `{"peers":[...]}` with saved and discovered peers combined by host and port. Entries report `paired`, `online`, `lastSeenAt` in Unix milliseconds, `linkMode` (`direct`, `bridge`, or `unknown`), and `bridgeActive`. GET **/api/lan/diagnostics** reports the bound port, candidate addresses, reverse bridge states, and firewall status. Bridge responses preserve the local HTTP status, content type, and range headers and relay the body in chunks of up to 64 KiB.

Phone transfers refresh the visible PC bookshelf within about 2.5 seconds. For large files, POST transfer metadata to **/api/lan/pull-item** with `peerBaseUrl`, `itemId`, `fileName`, `fileSizeBytes`, and optional title, folder, progress, and bookmarks. The PC retrieves the file directly from the validated LAN peer in 64 KiB chunks and saves it under **移动端转存**. The reverse bridge can supply the phone address and continues to accept small **/api/upload** bodies up to 12 MiB.

DELETE **/api/lan/peers?host=192.168.1.20&port=18923** or POST **/api/lan/peers/remove** with the same fields as pairing. Both return `{"ok":true,"removed":true}` when a saved peer was removed. A peer that is still broadcasting remains visible as a discovered peer. GET **/api/lan/peer-catalog** takes `host` and `port` and returns `{"items":[...]}`.

### Live preview and progress

The read routes below use the prefix **/api/lan/proxy** and require `host`, `port`, and `itemId` as query parameters. Unpaired previews accept private, loopback, and link-local IPv4 addresses. Saved or currently discovered peers may use a name or address that resolves to a local address. The proxy rejects public destinations with `403` and connects to the validated address directly.

| Method and path | Response |
| --- | --- |
| GET/HEAD **/file** | Streams the peer's file in chunks of up to 64 KiB, forwards `Range`, and preserves the upstream `200`, `206`, or `416` status and range headers. Cancelled video seeks close the upstream connection. Use **重试** in playback or **重新连接** if the peer catalog is unreachable. |
| GET **/thumb** | Streams the peer's thumbnail, or returns `404` when the peer has no thumbnail endpoint or cover. |
| GET **/reader/docx** | DOCX paragraphs and tables with `readOnly: true`. |
| GET **/reader/text/chapters** | TXT or EPUB chapter index and detected charset. The optional `charset` defaults to `auto`. |
| GET **/reader/text/chapter/{index}** | Zero-based chapter content. Accepts `charset`. |
| GET **/reader/text/search** | Chapter search matches. Accepts `q` and `charset`. |
| GET **/reader/pptx** | Slides, notes, and media names. |
| GET **/reader/pptx/media/{mediaName}** | Slide media bytes. URL-encode the media name from the slide response. |
| GET **/reader/comic** | Naturally sorted CBZ page metadata. |
| GET **/reader/comic/page/{index}** | Zero-based comic page image. |

File and thumbnail streams write no local files. Document readers keep up to four files outside the library in a per-server system temp directory. The cache reuses recent downloads for five minutes, evicts the least recently used files as space is needed, and is removed on server shutdown. Each cached file can be up to 64 MiB. Larger files return `413` from the document reader routes.

POST **/api/lan/proxy/progress** with JSON fields `host`, `port`, `itemId`, `lastPosition`, `totalUnits`, `progress`, and `lastOpenedAt` to save progress on the source repository. The proxy returns the peer's JSON result. It can supply the catalog metadata required by older Android peers.

## Run tests

~~~sh
python -m unittest discover -s pc-companion -p "test_*.py" -v
~~~

The suite uses temporary libraries, synthetic documents, and loopback HTTP and UDP fixtures.
