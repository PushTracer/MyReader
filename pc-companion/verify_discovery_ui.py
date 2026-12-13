"""Live discovery smoke test with real built-ins and an isolated library."""
import sys
import time
from zipfile import ZipFile
from unittest.mock import patch

from playwright.sync_api import sync_playwright

from verify_desktop_ui import main


def verify(base, index):
    errors = []
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="msedge", headless=True)
        page = browser.new_page(viewport={"width": 1280, "height": 720})
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(base, wait_until="domcontentloaded")
        click, find = page.click, page.locator
        click('[data-tab="novel"]')
        for kind, title in (("novel", "西游记"), ("comic", "小辣椒与胡萝卜")):
            if sys.argv[1:] and kind not in sys.argv[1:]:
                continue
            comic = kind == "comic"
            if comic:
                click('.discovery-segments [data-value="2"]')
            click(f'.discovery-picks [data-direct][data-keyword="{title}"]')
            for attempt in range(3):
                find('.discovery-chapter, .discovery-panes [role="alert"], .discovery-results .discovery-empty').first.wait_for()
                if find('.discovery-detail [data-chapter]').count() or attempt == 2:
                    break
                print(kind, "retry", find('.discovery-panes').inner_text()[-100:], flush=True)
                time.sleep(1)
                if find('[data-action="retry"]').count():
                    click('[data-action="retry"]')
                elif find('[data-action="search-again"]').count():
                    click('[data-action="search-again"]')
                else:
                    break
            count = find('.discovery-detail [data-chapter]').count()
            assert count > 1, find('.discovery-panes').inner_text()[:500]
            print(kind, count, "chapters", flush=True)
            click('[data-action="reverse"]')
            assert find('.discovery-detail [data-chapter]').first.get_attribute('data-chapter') == str(count - 1)
            click('[data-action="start"]')

            def content():
                find('.online-reader-body[aria-busy="false"]').wait_for()
                if find('[data-reader-retry]').count():
                    click('[data-reader-retry]')
                    find('.online-reader-body[aria-busy="false"]').wait_for()
                assert not find('.online-reader-body [role="alert"]').count(), find('.online-reader-body').inner_text()
                if comic:
                    page.wait_for_function("""() => {
                        const image = document.querySelector('.online-page-frame img');
                        return image && (image.naturalWidth > 0 || image.hidden);
                    }""")
                    retry = find('.online-page-frame').first.locator('.online-page-retry')
                    if retry.is_visible():
                        retry.click()
                    page.wait_for_function("document.querySelector('.online-page-frame img')?.naturalWidth > 0")
                else:
                    assert len(find('.online-novel-prose').inner_text()) > 100

            content()
            first = find('#online-reader-title').inner_text()
            print(kind, first, flush=True)
            click('[data-step="1"]')
            content()
            assert find('#online-reader-title').inner_text() != first
            click('[data-step="-1"]')
            content()
            assert find('#online-reader-title').inner_text() == first
            with page.expect_response(lambda r: r.ok and r.url.endswith('/reading-list') and
                                      r.request.method == 'POST' and r.request.post_data_json.get('lastOffset', 0) > 0):
                if comic:
                    click('.online-reading-modes [data-value="pages"]')
                    page.keyboard.press("ArrowLeft")
                else:
                    find('.online-reader-body').evaluate('el => el.scrollTop = el.scrollHeight / 2')
            click('.online-reader-close')
            click('[data-read-action="resume"]')
            content()
            if comic:
                assert find('.online-page-frame').get_attribute('data-image') == '1'
            else:
                assert find('.online-reader-body').evaluate('el => el.scrollTop') > 0
            click('.online-reader-close')
            print(kind, "progress restored", flush=True)
            click('.discovery-detail [data-action="save"]')
            click('[data-current]')
            assert find('.discovery-save-row input:checked').count() == 1
            click('.discovery-form button[type="submit"]')
            find('#modal-overlay').wait_for(state='hidden')
            if comic:
                deadline = time.monotonic() + 90
                while time.monotonic() < deadline:
                    task = next(t for t in index.tasks.list_tasks() if t['kind'] == 'COMIC_DOWNLOAD')
                    if task['status'] in ('COMPLETED', 'FAILED', 'CANCELLED'):
                        break
                    time.sleep(.3)
                assert task['status'] == 'COMPLETED', task
                with ZipFile(next(index.primary_dir.rglob('*.cbz'))) as archive:
                    assert len(archive.namelist()) > 1 and archive.testzip() is None
            else:
                assert any(title in path.name and path.stat().st_size > 100 for path in index.primary_dir.rglob('*.txt'))
            print(kind, "download OK", flush=True)
            # Read published files with the actual local reader endpoints. Never use the network as fallback.
            with patch("pc_engines._public_fetch", side_effect=AssertionError("Unexpected remote read")):
                if comic:
                    url = f"{base}/api/reader/comic/{task['resultId']}"
                    pages = page.request.get(url).json()["pageCount"]
                    assert pages > 1
                    for i in range(pages):
                        local = page.request.get(f"{url}/page/{i}")
                        assert local.ok and local.headers['content-type'].startswith("image/") and len(local.body()) > 100
                    print("local CBZ", pages, "pages OK", flush=True)
                else:
                    item = next(it for it in index.catalog_dtos() if title in it["title"])
                    local = page.request.get(f"{base}/api/reader/text/{item['id']}/chapter/0")
                    text = local.json()["content"]
                    assert len(text) > 100 and "�" not in text, len(text)
                    print("local TXT", len(text), "chars OK", flush=True)
        assert not errors, errors
        browser.close()
        print("DISCOVERY_UI_OK")


if __name__ == "__main__":
    main(verify)
