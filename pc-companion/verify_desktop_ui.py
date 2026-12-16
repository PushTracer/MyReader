"""Optional Edge/Playwright desktop regression check with an isolated loopback library."""

import os
import tempfile
import threading
from pathlib import Path
from unittest.mock import patch

from playwright.sync_api import sync_playwright

from myreader_pc_server import PcLibraryIndex, ThreadingHTTPServer, make_handler


def check_ui(base, index):
    errors = []
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="msedge", headless=True)
        page = browser.new_page(viewport={"width": 1280, "height": 720})
        page.set_default_timeout(5000)
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.route("**/*", lambda r: r.continue_() if r.request.url.startswith(base + "/") else r.abort())
        page.goto(base, wait_until="domcontentloaded")
        find = page.locator
        click = page.click

        def back():
            page.keyboard.press("Escape")

        shots = Path(os.environ.get("MYREADER_UI_SHOTS", Path(__file__).parent / "build" / "ui"))
        shots.mkdir(parents=True, exist_ok=True)

        def capture(name):
            page.screenshot(path=shots / (name + ".png"))
            assert page.evaluate("""() => [...document.querySelectorAll(
                'html, .tab-panel.active, #topbar, #nav-rail'
            )].every(el => el.scrollWidth <= el.clientWidth + 1)"""), name
            assert not errors, errors

        find(".type-title").first.wait_for()
        assert find(".gallery-card .type-title").count() >= 6
        assert find("#shelf-location").is_hidden()
        capture("bookshelf-1280")
        click("#btn-repo-connect")
        calls = []
        failures = [(404, "private-detail"), (401, "pairing_required"), (504, "private-detail")]

        def simulate_peer(route):
            calls.append(route.request.post_data_json)
            status, name = failures.pop(0)
            route.fulfill(status=status, json={"error": name})

        page.route("**/api/lan/peers/add", simulate_peer)
        submit = "#repo-connect-form button"
        for address in ("http://me@router:89/", "http://router:89/file", "10.0.0.256", "router:65536"):
            page.fill("#connect-repo-addr", address)
            click(submit)
            assert find("[data-lan-connect-error]").is_visible()
        page.fill("#connect-repo-addr", "http://192.168.1.5:12345/")
        page.fill("#connect-repo-pairing", "12")
        click(submit)
        assert find('[data-error-kind="pairing"]').is_visible() and not calls
        for address, kind in (("http://192.168.1.5:12345/", "not_found"), ("reader.local", "pairing"), ("192.168.1.5", "timeout")):
            page.fill("#connect-repo-addr", address)
            page.fill("#connect-repo-pairing", "012345")
            click(submit)
            find(f'[data-error-kind="{kind}"]').wait_for()
            assert "private-detail" not in find("[data-lan-connect-error]").inner_text()
        assert calls[0] == {"host": "192.168.1.5", "port": 12345, "pairingCode": "012345"}
        assert calls[1]["port"] == calls[2]["port"] == 18923
        assert len(calls) == 3
        capture("lan-diagnostics")
        page.unroute("**/api/lan/peers/add", simulate_peer)
        back()
        find('[data-item-action="more"]').first.click()
        find("#recycle-item-btn").wait_for()
        click("#delete-item-btn")
        find("#perm-delete-input").wait_for()
        assert find("#perm-delete-confirm").is_disabled()
        page.fill("#perm-delete-input", "wrong")
        assert find("#perm-delete-confirm").is_disabled()
        click("#perm-delete-cancel")
        find("#recycle-item-btn").wait_for()
        back()
        click('[data-tab="tools"]')
        click("#st-details")
        click("#verify-files")
        find("text=已通过 SHA-256").first.wait_for()
        capture("verified-files")
        back()
        click('[data-tab="bookshelf"]')
        page.set_viewport_size({"width": 900, "height": 600})
        rows = find(".shelf-row[data-index]")
        rows.first.wait_for()
        first_y = rows.first.bounding_box()["y"]
        visible = rows.evaluate_all("rows => rows.filter(r => r.getBoundingClientRect().bottom <= innerHeight).length")
        print("900x600", first_y, visible, flush=True)
        capture("bookshelf-900")
        assert first_y <= 150 and visible >= 3
        for narrow in (760, 600, 520):
            page.set_viewport_size({"width": narrow, "height": 650})
            rows.first.wait_for()
            btn = rows.first.locator(".item-more").bounding_box()
            assert btn and btn["x"] + btn["width"] <= narrow, btn
            assert rows.first.locator(".row-progress .progress-bar").bounding_box()["width"] > 10
            capture(f"bookshelf-{narrow}")
        page.set_viewport_size({"width": 900, "height": 600})
        click('[data-cat="NOVEL"]')
        find("#shelf-location").wait_for()
        page.fill("#global-search", "阅读")
        click("#btn-workspace-more")
        click("#btn-batch-select")
        rows.first.locator(".row-book").click()
        assert find('[data-selected="true"]').count() == 1
        back()
        assert find(".shelf-batch").is_hidden()
        back()
        assert not find("#global-search").input_value()
        click("#workspace-back")
        assert find("#shelf-location").is_hidden()

        for i, item in enumerate(index.catalog_dtos()[:2]):
            index.update_progress(dict(itemId=item["id"], progress=.5, lastPosition=5,
                                       totalUnits=10, lastOpenedAt=item["createdAt"] + i + 100))
        page.reload(wait_until="domcontentloaded")
        click('[data-shelf-action="history"]')
        assert find("[data-recent]").count() == 2
        back()
        click("#btn-workspace-more")
        click("#btn-cover-visibility")
        assert not find(".cover-art img, .type-title").count()
        assert find(".resume-cover .cover-symbol").is_visible()
        click("#btn-workspace-more")
        click('[data-view="grid"]')
        find(".gallery-card .cover-symbol").first.wait_for()
        capture("hidden")
        click("#btn-workspace-more")
        click("#btn-cover-visibility")
        find(".poster-open").first.click()
        find("#reader-overlay").wait_for()
        click("#txt-search-btn")
        page.fill("#book-search-q", "审查用例")
        page.keyboard.press("Enter")
        find("#book-search-res .list-row").first.wait_for()
        assert find("#book-search-res .list-row").count() > 1
        page.fill("#book-search-q", "测试末段")
        page.keyboard.press("Enter")
        find("#book-search-res button").first.click()
        page.wait_for_function("""() => {
            const view = document.querySelector('.novel-page-content');
            const scroll = document.querySelector('.novel-scroll-shell');
            return view?.textContent.includes('测试末段') || scroll?.scrollTop > 0;
        }""")
        capture("novel-hit")
        click("#txt-typo-btn")
        find("#modal-overlay").wait_for()
        back()
        assert find("#reader-overlay").is_visible()
        back()
        find("#reader-overlay").wait_for(state="hidden")
        click('[data-tab="novel"]')
        find(".discovery-picks").first.wait_for()
        assert not find(".discovery-detail").is_visible()
        capture("novel")
        page.fill("#novel-query", "西游记")
        click('.discovery-segments [data-value="2"]')
        assert find("#novel-query").input_value() == ""
        find('[data-direct][data-keyword="小辣椒与胡萝卜"]').first.wait_for()
        page.fill("#novel-query", "漫画")
        capture("comic-900")
        click('.discovery-segments [data-value="0"]')
        assert find("#novel-query").input_value() == "西游记"
        assert find('.discovery-picks [data-direct]').count() == 4
        back()
        page.set_viewport_size({"width": 1280, "height": 720})
        capture("novel-1280")
        page.set_viewport_size({"width": 900, "height": 600})
        click('[data-tab="tools"]')
        find("#st-clean:enabled").wait_for()
        capture("tools")
        click("#btn-open-skin-studio")
        scale_writes = []

        def record_scale(request):
            if request.url.endswith("/api/settings") and request.method == "POST":
                patch = request.post_data_json
                if "fontScale" in patch:
                    scale_writes.append(patch["fontScale"])

        page.on("request", record_scale)
        with page.expect_response(lambda response: response.url.endswith("/api/settings")
                                  and response.request.method == "POST"
                                  and response.request.post_data_json.get("fontScale") == 1.05) as saved_scale:
            find("#skin-fs").evaluate("""slider => {
                for (const value of [...Array(20).fill([0.9, 1.15]).flat(), 1.05]) {
                    slider.value = value;
                    slider.dispatchEvent(new Event('input'));
                }
            }""")
        assert saved_scale.value.ok
        page.remove_listener("request", record_scale)
        assert 1 <= len(scale_writes) <= 2 and scale_writes[-1] == 1.05, scale_writes
        print("SETTINGS_BURST_OK", len(scale_writes))
        assert find("#skin-fs-lbl").inner_text() == "105%"
        click('[data-skin-pick="obsidian_dark"]')
        click('[data-fx="particles"]')
        with page.expect_download() as exported:
            click("#skin-export")
        import json
        preset = json.loads(exported.value.path().read_text(encoding="utf-8"))
        assert set(preset) == {"format", "skinId", "accentOverride", "fontScale", "fxMode", "readingSurface", "uiShape"}
        assert preset["fxMode"] == "particles"
        click("#skin-default")
        assert find("html").get_attribute("data-skin") == "paper_light"
        find("#skin-file").set_input_files({"name":"bad.json","mimeType":"application/json",
            "buffer":json.dumps(dict(preset, fontScale=5000)).encode()})
        find("#skin-status").filter(has_text="无法识别").wait_for()
        assert find("html").get_attribute("data-skin") == "paper_light"
        page.once("dialog", lambda dialog: dialog.accept())
        find("#skin-file").set_input_files({"name":"good.json","mimeType":"application/json",
            "buffer":json.dumps({**{k:v for k,v in preset.items() if k not in ("uiShape","readingSurface")},
                                  "format":"myreader-desktop-skin-v1"}).encode()})
        find('html[data-skin="obsidian_dark"]').wait_for()
        page.emulate_media(reduced_motion="reduce")
        capture("skin-studio")
        click('[data-fx="none"]')
        page.emulate_media(reduced_motion="no-preference")
        back()
        assert find("html").get_attribute("data-skin") == "obsidian_dark"
        click('[data-tab="vault"]')
        page.fill("#vault-pin", "1234")
        page.fill("#vault-confirm", "5678")
        assert find("#vault-decoy").is_hidden()
        click(".vault-form button")
        page.get_by_text("两次输入的主密码不一致").wait_for()
        assert find("#vault-confirm").is_visible()
        capture("vault")
        page.fill("#vault-confirm", "1234")
        click(".vault-extra summary")
        page.fill("#vault-decoy", "1234")
        click(".vault-form button")
        page.get_by_text("诱饵密码至少 4 位，且不能与主密码相同").wait_for()
        page.fill("#vault-decoy", "")
        click(".vault-form button")
        # Exercise both transfer paths using synthetic content and a temporary vault.
        find("#vault-file-input").set_input_files({
            "name": "备份样本.txt", "mimeType": "text/plain", "buffer": b"test sample" * 8000
        })
        click('#tab-vault [data-item-action="more"]')
        click("#vault-portable")
        fields = find('#portable-vault-form [type=password]')
        fields.first.fill("跨端测试-123456")
        fields.last.fill("跨端测试-123456")
        with page.expect_download(timeout=15000) as pending:
            click('#portable-vault-form button')
        sample = pending.value.path().read_bytes()
        assert sample[:4] == b"MRB1" and b"test sample" not in sample
        click("#vault-restore")
        find('#portable-vault-form [type=file]').set_input_files({
            "name": "test.mrb", "mimeType": "application/octet-stream", "buffer": sample
        })
        fields.first.fill("wrong")
        click('#portable-vault-form button')
        find('#portable-vault-form [role=status]').filter(has_text="恢复失败").wait_for()
        fields.first.fill("跨端测试-123456")
        click('#portable-vault-form button')
        find('#tab-vault [data-item-action="more"]').nth(1).wait_for()
        capture("vault-restored")
        click("#vault-lock-btn")
        assert not find("#vault-confirm").count()
        page.fill("#vault-pin", "1234")
        click(".vault-form button")
        click("#vault-lock-btn")
        back()
        find("#tab-bookshelf").wait_for()
        page.reload(wait_until="domcontentloaded")
        find(".gallery-card .type-title").first.wait_for()
        assert find("html").get_attribute("data-skin") == "obsidian_dark"
        assert find("html").evaluate("el => el.style.getPropertyValue('--font-scale')") == "1.05"
        capture("recent-900")
        image_attempts = []

        def image_route(route):
            image_attempts.append(1)
            if len(image_attempts) == 1:
                route.fulfill(status=404, body="gone")
            else:
                route.fulfill(status=200, content_type="image/svg+xml",
                              body='<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32"><circle r="12" cx="16" cy="16" /></svg>')

        page.route("**/api/file/retry-sample", image_route)
        page.evaluate("""() => {
          window.MyReaderReaders.openImageReader({id:'retry-sample',title:'加载重试'}, [],
            { overlay: document.querySelector('#reader-overlay'), icon: () => '', onClose: () => {} });
        }""")
        find("#img-retry").wait_for()
        capture("image-retry")
        click("#img-retry")
        page.wait_for_function("document.querySelector('#img-el').naturalWidth === 32")
        assert len(image_attempts) == 2 and find("#img-retry").is_hidden()
        click("#img-back")

        # A cached read must enter the real reader without a book-source request,
        # retain the full-catalog position and stop before the first missing chapter.
        source = "builtin_novel_wikisource_zh"
        base_book = "https://example.com/offline-fixture"
        urls = [f"{base_book}/{i}" for i in range(15)]
        record = index.save_online_read({
            "sourceId": source, "bookUrl": base_book, "title": "离线演练",
            "lastChapterUrl": urls[11], "lastChapterTitle": "第十二章", "lastChapterIndex": 11,
            "lastOffset": 0.55, "totalChapters": 15, "isFavorite": True,
        })
        path = index.primary_dir / "离线演练样本.txt"
        path.write_text("第十二章\n\n" + ("这是离线正文。 " * 1200), encoding="utf-8")
        item = next(item for item in index.rescan() if item["title"] == "离线演练样本")
        index._store.set_settings({record["key"]: {
            "chapterOrder": {url: i for i, url in enumerate(urls)},
            "cached": {urls[11]: item["id"]},
            "cachedSizes": {urls[11]: path.stat().st_size},
        }}, scope="subscriptions")
        network_attempts = []
        for endpoint in ("chapters", "chapter-content"):
            page.route(f"**/api/novel/{endpoint}", lambda route: (network_attempts.append(route.request.url), route.abort()))
        page.reload(wait_until="domcontentloaded")
        click('[data-tab="novel"]')
        card = find(".online-reads-card").filter(has_text="离线演练")
        card.wait_for(state="attached")
        if not find(".online-reads").evaluate("el => el.open"):
            click(".online-reads summary")
        card.locator('[data-read-action="offline"]').click()
        page.wait_for_function("document.querySelector('[data-offline-plan]')?.textContent.includes('第 13 章 未缓存')")
        find("[data-offline-controls]").get_by_text("离线续读", exact=True).click()
        find(".online-novel-prose").wait_for()
        assert "这是离线正文。" in find(".online-novel-prose").text_content()
        assert find(".online-position").inner_text() == "离线 · 12 / 15"
        assert find('[data-step="1"]').is_disabled()
        assert find(".online-reader-body").evaluate("el => el.scrollTop / (el.scrollHeight - el.clientHeight)") > 0.45
        assert not network_attempts, network_attempts
        click(".online-reader-close")
        print("OFFLINE_RESUME_UI_OK")

        click('[data-tab="bookshelf"]')
        find(".online-resume-strip").get_by_text("离线演练", exact=False).wait_for()
        click(".online-resume-strip button")
        find(".online-novel-prose").wait_for()
        click(".online-reader-close")

        index.save_online_read({
            "sourceId": source, "bookUrl": base_book, "title": "离线演练",
            "lastChapterUrl": urls[12], "lastChapterTitle": "第十三章",
            "lastChapterIndex": 12, "lastOffset": 0.2, "totalChapters": 15,
        })
        page.reload(wait_until="domcontentloaded")
        click('[data-tab="novel"]')
        card.wait_for(state="attached")
        if not find(".online-reads").evaluate("el => el.open"):
            click(".online-reads summary")
        card.locator('[data-read-action="positions"]').click()
        find("[data-online-anchors]").get_by_text("第十二章", exact=True).click()
        find(".online-novel-prose").wait_for()
        assert find(".online-position").inner_text() == "离线 · 12 / 15"
        assert not network_attempts, network_attempts
        click(".online-reader-close")
        print("POSITION_HISTORY_UI_OK")

        # A virtual series respects the folder and format filters; originals
        # stay in place and an incidental title number does not define a series.
        for title in ("Atlas Vol. 10", "Atlas Vol. 2", "Atlas 2026"):
            (index.primary_dir / (title + ".txt")).write_text("Virtual shelf fixture", encoding="utf-8")
        index.rescan()
        page.reload(wait_until="domcontentloaded")
        click('[data-cat="NOVEL"]')
        page.select_option("#smart-shelf", "series")
        expected_titles = ["Atlas Vol. 2", "Atlas Vol. 10"]
        page.wait_for_function("""titles =>
            JSON.stringify([...document.querySelectorAll('.gallery-card .type-title')].map(el => el.textContent.trim()))
            === JSON.stringify(titles)
        """, arg=expected_titles)
        assert all((index.primary_dir / (title + ".txt")).exists() for title in (*expected_titles, "Atlas 2026"))
        assert find("#location-path [data-level=smart]").inner_text() == "按系列筛选"
        click('#location-path [data-level="smart"]')
        assert find("#smart-shelf").input_value() == "all"
        assert find('[data-cat="NOVEL"]').get_attribute("aria-pressed") == "true"
        print("SMART_SHELF_UI_OK")

        path = index.primary_dir / "测试同步位置.txt"
        path.write_text("Synthetic progress fixture", encoding="utf-8")
        progress_item = next(item for item in index.rescan() if item["title"] == "测试同步位置")
        timestamp = max(progress_item["createdAt"], progress_item["lastOpenedAt"]) + 1
        index.update_progress({"itemId": progress_item["id"], "lastPosition": 20, "totalUnits": 100,
                               "progress": 0.2, "lastOpenedAt": timestamp})
        index.update_progress({"itemId": progress_item["id"], "lastPosition": 55, "totalUnits": 100,
                               "progress": 0.55, "lastOpenedAt": timestamp + 1}, peer="fixture-peer")
        click("#btn-repo-connect")
        click("[data-sync-settings]")
        row = find("[data-position-undo] .list-row").filter(has_text="测试同步位置")
        row.get_by_text("同步前 20%", exact=False).wait_for()
        row.get_by_role("button", name="还原同步前位置").click()
        page.get_by_text("已恢复本机位置。下次同步仍按当前规则处理。", exact=True).wait_for()
        assert index._items_by_id[progress_item["id"]]["lastPosition"] == 20
        click("#modal-close-btn")
        print("SYNC_POSITION_UNDO_UI_OK")

        # Open a real note on another chapter without changing durable progress.
        note_path = index.primary_dir / "笔记原文素材.txt"
        note_path.write_text("第一章\n原文定位的第一章。" + "甲。" * 100 +
                             "\n第二章\n书库的当前章节。" + "乙。" * 100, encoding="utf-8")
        source_item = next(item for item in index.rescan() if item["title"] == "笔记原文素材")
        index.update_progress({"itemId": source_item["id"], "lastPosition": 1, "totalUnits": 2,
                               "progress": 0.5, "lastOpenedAt": source_item["createdAt"] + 1})
        index.add_desktop_note(source_item["id"], {"kind": "clipping", "position": 0,
            "label": "旧摘录", "excerpt": "原文定位的第一章。", "tags": ["书评"]})
        page.reload(wait_until="domcontentloaded")
        click('[data-tab="tools"]')
        page.get_by_text("书签笔记与 Markdown 导出", exact=True).click()
        find(".note-row").filter(has_text="旧摘录").get_by_role("button", name="回到原文").click()
        find("#reader-overlay").get_by_text("原文定位的第一章。", exact=False).last.wait_for()
        click("#txt-back")
        find(".note-row").filter(has_text="旧摘录").wait_for()
        assert index._items_by_id[source_item["id"]]["lastPosition"] == 1
        find(".note-row").get_by_role("button", name="书评", exact=True).click()
        assert find('select[name="tag"]').input_value() == "书评"
        from io import BytesIO
        from zipfile import ZipFile
        with page.expect_download() as snapshot_download:
            click("[data-archive]")
        with ZipFile(snapshot_download.value.path()) as snapshot_zip:
            manifest = snapshot_zip.read("manifest.json")
            assert any(name.startswith("topics/") for name in snapshot_zip.namelist())
        with page.expect_download() as delta_download:
            find("input[data-manifest]").set_input_files({
                "name": "manifest.json", "mimeType": "application/json", "buffer": manifest,
            })
        with ZipFile(delta_download.value.path()) as delta_zip:
            assert delta_zip.namelist() == ["manifest.json"]
        print("NOTE_INCREMENTAL_UI_OK")
        # Same-origin local preview is real. Stop the mock at the outbound model
        # boundary and verify that only reviewed publicly scoped excerpts leave it.
        index.assistant.settings({"baseUrl": "http://127.0.0.1:11434/v1", "model": "local-test"})
        from json import loads
        with patch("pc_companion.assistant._completion", return_value="依据 [1]，不采信 [999]。") as provider:
            click("[data-ask]")
            assert find('input[name="onlyFiltered"]').is_checked()
            page.fill('input[name="question"]', "原文定位的第一章")
            page.get_by_role("button", name="预览相关笔记（仅本机）", exact=True).click()
            find("[data-qa-evidence]").get_by_text("原文定位的第一章。", exact=False).wait_for()
            assert not provider.called
            page.get_by_role("button", name="发送问题和预览中的笔记", exact=True).click()
            find("[data-qa-sources] button").first.wait_for()
            assert find("[data-qa-sources] button").count() == 1
            sent = loads(provider.call_args.args[3][-1]["content"])
            assert len(sent["notes"]) == 1 and sent["notes"][0]["excerpt"] == "原文定位的第一章。"
            find("[data-qa-sources] button").click()
            find("#reader-overlay").get_by_text("原文定位的第一章。", exact=False).last.wait_for()
            click("#txt-back")
            find(".note-row").filter(has_text="旧摘录").wait_for()
            assert index._items_by_id[source_item["id"]]["lastPosition"] == 1
        print("NOTES_QA_SCOPE_UI_OK")
        click("#modal-close-btn")
        print("NOTE_SOURCE_UI_OK")

        # Reference only marked text before/by the current location. The provider
        # is a local test response and invents one invalid citation.
        click('[data-tab="bookshelf"]')
        find(".gallery-card").filter(has_text="笔记原文素材").locator('button.poster-open').click()

        def mark_visible(phrase):
            assert page.evaluate("""phrase => {
                const stage = document.querySelector('#txt-stage');
                const walker = document.createTreeWalker(stage, NodeFilter.SHOW_TEXT);
                let node = walker.nextNode();
                while (node && !node.data.includes(phrase)) node = walker.nextNode();
                if (!node) return false;
                // Supply the user's selection from a real rendered text node;
                // programmatic Selection is unreliable on headless Edge.
                const originalSelection = document.getSelection;
                document.getSelection = () => ({
                    rangeCount: 1, isCollapsed: false, anchorNode: node, focusNode: node,
                    toString: () => phrase
                });
                try { document.querySelector('#txt-assistant').click(); }
                finally { document.getSelection = originalSelection; }
                return true;
            }""", phrase)
            click("[data-mark]")
            click("#modal-close-btn")

        find("#txt-stage").get_by_text("书库的当前章节。", exact=False).first.wait_for()
        mark_visible("书库的当前章节。")
        page.locator("#txt-slider").evaluate("el => { el.value = '0'; el.dispatchEvent(new Event('change')); }")
        find("#txt-stage").get_by_text("原文定位的第一章。", exact=False).first.wait_for()
        mark_visible("原文定位的第一章。")
        click("#txt-assistant")
        page.select_option('select[name="operation"]', "recap")
        assert "原文定位的第一章。" in find("[data-preview]").inner_text()
        assert "书库的当前章节。" not in find("[data-preview]").inner_text()
        assistant_requests = []

        def fake_assistant(route):
            assistant_requests.append(route.request.post_data_json)
            route.fulfill(json={"answer": "依据 [1]，不是 [999]。", "sources": []})

        page.route("**/api/assistant/ask", fake_assistant)
        assert not assistant_requests
        page.get_by_role("button", name="发送预览中的文字", exact=True).click()
        find("[data-citations] button").get_by_text("[1] 章节 1", exact=True).wait_for()
        assert find("[data-citations] button").count() == 1
        assert assistant_requests[0]["text"] == find("[data-preview]").inner_text()
        find("[data-citations] button").click()
        assert find("#modal-overlay").is_hidden()
        click("#txt-back")
        page.unroute("**/api/assistant/ask", fake_assistant)
        print("ASSISTANT_SCOPE_UI_OK")

        # Simulate the native window interface, not the app logic. The real
        # desktop UI must store only local IDs and restore on explicit request.
        page.add_init_script("""window.pywebview = {api: { toggle_fullscreen() {
            window.workspaceTestFullscreen = (window.workspaceTestFullscreen || 0) + 1;
        } }};""")
        page.reload(wait_until="domcontentloaded")
        find(".gallery-card .type-title").first.wait_for()
        page.keyboard.press("Control+,")
        click('[data-desktop-setting="workspace"]')
        page.check('input[name="workspace"]')
        page.select_option('select[name="fullscreen"]', "Ctrl+Alt+F")
        find("#modal-overlay").get_by_role("button", name="保存设置", exact=True).click()
        page.keyboard.press("Control+Alt+f")
        page.wait_for_function("window.workspaceTestFullscreen === 1")
        title = "测试同步位置"
        tile = find(".gallery-card").filter(has_text=title)
        tile.locator('button.poster-open[data-item-action="open"]').click()
        find("#document-tabs.document-tabs-active [data-reader-index]").get_by_text(title, exact=True).wait_for()
        stored = page.evaluate("JSON.parse(localStorage.getItem('myreader.readerWorkspace.v1'))")
        assert stored == {"ids": [progress_item["id"]], "active": progress_item["id"]}
        page.reload(wait_until="domcontentloaded")
        find(".gallery-card .type-title").first.wait_for()
        assert find("#reader-overlay").is_hidden()
        click("#btn-workspace-more")
        click("#workspace-resume-tabs")
        find("#document-tabs.document-tabs-active [data-reader-index]").get_by_text(title, exact=True).wait_for()
        print("READER_WORKSPACE_UI_OK")
        assert not errors, errors
        browser.close()
        print("DESKTOP_UI_OK")


def main(check=check_ui):
    with tempfile.TemporaryDirectory() as tmp:
        config = Path(tmp) / "review.json"
        library = Path(tmp) / "library"
        library.mkdir()
        for name in ("一座城市的记忆", "阅读计划与写作练习 第三卷 校订增补版", "The Art of Reading",
                     "临窗笔记", "读书手记", "周末计划"):
            (library / (name + ".txt")).write_text("序言\n" + "审查用例。" * 500 + "测试末段", encoding="utf-8")
        with patch.dict(os.environ, MYREADER_CONFIG_FILE=str(config)):
            index = PcLibraryIndex(library, [], "MyReader", config_file=config)
            handler = make_handler(index, 0, static_dir=Path(__file__).resolve().parent / "static")
            with ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
                threading.Thread(target=server.serve_forever, daemon=True).start()
                try:
                    check(f"http://127.0.0.1:{server.server_port}", index)
                finally:
                    server.shutdown()
                    index.close()


if __name__ == "__main__":
    main()
    from verify_desktop_flow import main as verify_desktop_flow
    verify_desktop_flow()
