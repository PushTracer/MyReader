"""Playwright checks of the preview's real library, PDF and player entries."""

import base64
from io import BytesIO
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from playwright.sync_api import expect, sync_playwright

import myreader_pc_server


def check(base, index):
    shots = Path(__file__).parent / "build" / "flow-evidence"
    shots.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as engine:
        browser = engine.chromium.launch(channel="msedge", headless=True)
        page = browser.new_page(viewport={"width": 1280, "height": 820})
        errors = []
        page.set_default_timeout(20000)
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        page.route("**/*", lambda request: request.continue_() if request.request.url.startswith(base + "/") else request.abort())
        page.add_init_script("""window.pywebview = {api: {
          set_presentation(...args) {window.lastNativePresentation = args; return Promise.resolve(true);}
        }};""")
        page.goto(base, wait_until="domcontentloaded")
        find = page.locator
        page.get_by_role("button", name="载入测试样例", exact=True).click()
        expect(find("#folder-filter")).to_have_value("测试样例")
        expect(find('#tab-bookshelf [data-item-id]')).to_have_count(5)

        def open_book(name):
            page.get_by_role("button", name="打开：" + name, exact=False).first.click()

        def library():
            find('#document-tabs [data-reader-action="library"]').click()
            expect(find('#reader-overlay')).to_be_hidden()

        def check_chrome():
            expect(find('#reader-overlay #document-tabs')).to_be_visible()
            expect(find('#document-tabs [aria-current="page"]')).to_have_count(1)
            assert find('#reader-overlay [data-reader-return]:visible').count() == 0
            assert find('#reader-overlay [data-reader-title]:visible').count() == 0
            assert page.evaluate("getComputedStyle(document.querySelector('#document-tabs')).backgroundColor.startsWith('rgb(')")

        open_book("沿着河流去散步")
        check_chrome()
        expect(find("#txt-slider")).to_be_enabled()
        page.wait_for_function("Number(document.querySelector('#txt-slider')?.max) >= 5")
        find("#txt-slider").evaluate("el=>{el.value='1';el.dispatchEvent(new Event('change'));}")
        expect(find("#txt-stage")).to_contain_text("天刚亮")
        assert find("#txt-toc-toggle").is_visible()
        page.screenshot(path=shots / "01-小说阅读.png")
        library()

        open_book("沿河图记")
        check_chrome()
        expect(find("#pdf-page-lbl")).to_have_text("1 / 48")
        find("#pdf-mode").select_option("continuous")
        find("#pdf-slider").evaluate("(el) => { el.value = 31; el.dispatchEvent(new Event('change')); }")
        expect(find("#pdf-page-lbl")).to_have_text("31 / 48")
        page.wait_for_function("""() => {
          const page = document.querySelector('.pdfViewer [data-page-number="31"] canvas');
          return page !== null && page.width > 100;
        }""")
        find("#pdf-zoom-in").click()
        expect(find("#pdf-sub")).to_contain_text("125%")
        page.screenshot(path=shots / "02-图片PDF.png")
        library()
        open_book("沿河图记")
        expect(find("#pdf-page-lbl")).to_have_text("31 / 48")
        library()

        open_book("河面航标")
        check_chrome()
        video = find("#vid-el")
        page.wait_for_function("document.querySelector('#vid-el')?.readyState >= 2")
        assert video.evaluate("v=>!v.controls && v.duration >= 17.9")
        if video.evaluate("v=>v.paused"):
            find("#video-play-pause").click()
        page.wait_for_function("document.querySelector('#vid-el').currentTime > .15")
        video.evaluate("v=>v.pause()")
        seek = find("#video-timeline")
        seek.evaluate("el => { el.value='11'; el.dispatchEvent(new Event('input')); el.dispatchEvent(new Event('change')); }")
        page.wait_for_function("""() => {
          const v=document.querySelector('#vid-el'); return !v.seeking && v.currentTime>=10.9;
        }""")
        expect(find("#video-current")).to_have_text("0:11")
        find("#video-mute").click()
        assert video.evaluate("v=>v.muted")
        find("#video-mute").click()
        assert not video.evaluate("v=>v.muted")
        find("#video-fullscreen").click()
        page.wait_for_function("document.fullscreenElement?.id === 'vid-shell'")
        page.screenshot(path=shots / "03-视频全屏.png")
        # Exit fullscreen without exiting playback.
        find("#video-fullscreen").click()
        page.wait_for_function("!document.fullscreenElement")
        expect(video).to_be_visible()
        library()
        open_book("河面航标")
        page.wait_for_function("""() => {
          const v=document.querySelector('#vid-el'); return v.readyState>=2 && v.currentTime>=10;
        }""")
        video.evaluate("v=>v.pause()")
        page.screenshot(path=shots / "04-视频播放.png")
        library()

        page.get_by_role("button", name="设置", exact=True).click()
        find("#ui-language").select_option("en")
        expect(find("html")).to_have_attribute("lang","en")
        expect(find("#modal-title")).to_have_text("Settings")
        expect(find("#global-search")).to_have_attribute("placeholder","Search library")
        page.wait_for_function("window.lastNativePresentation?.[0] === 'en'")
        page.wait_for_function("async () => (await (await fetch('/api/settings')).json()).uiLanguage === 'en'")
        page.reload(wait_until="domcontentloaded")
        expect(find("html")).to_have_attribute("lang","en")
        link = page.get_by_role("button", name="Open: 沿着河流去散步（小说）", exact=True).first
        link.click()
        expect(find('#document-tabs [aria-current="page"]')).to_have_text("沿着河流去散步（小说）")
        expect(find("#txt-toc-toggle")).to_contain_text("Contents")
        page.screenshot(path=shots / "05-English.png")
        library()
        page.get_by_role("button", name="Settings", exact=True).click()
        find("#ui-language").select_option("zh-CN")
        expect(find("#modal-title")).to_have_text("设置")
        page.wait_for_function("async () => (await (await fetch('/api/settings')).json()).uiLanguage === 'zh-CN'")
        assert index.settings()["uiLanguage"] == "zh-CN"
        assert not errors, errors
        browser.close()

    print("DESKTOP_FLOW_UI_OK: samples, single chrome, novel, image PDF, seek, fullscreen, resume, language persistence")
    if os.environ.get("GITHUB_ACTIONS") == "true":
        # Share compact, synthetic browser views without changing the asset publishing recipe.
        # No user's library or Windows session is present in this fixture.
        from PIL import Image

        for name in ("01-小说阅读.png", "02-图片PDF.png", "04-视频播放.png", "05-English.png"):
            with Image.open(shots / name) as image:
                image.thumbnail((1040, 740))
                output = BytesIO()
                image.convert("RGB").save(output, "JPEG", quality=77, optimize=True)
                blob = base64.b64encode(output.getvalue()).decode("ascii")
            chunks = [blob[i:i+4000] for i in range(0,len(blob),4000)]
            for i, chunk in enumerate(chunks):
                print(f"DESKTOP_FLOW_PROOF {name[:2]} {i+1}/{len(chunks)} {chunk}")


def main():
    with TemporaryDirectory(prefix="myreader-desktop-flow-") as tmp:
        root = Path(tmp).resolve()
        with patch.dict(os.environ, LOCALAPPDATA=str(root)), patch.object(myreader_pc_server, "PREVIEW_BUILD", True):
            server = myreader_pc_server.start_embedded_server(
                [root / "MyReaderPreview" / "Library"], port=0, enable_beacon=False,
                local_only=True, config_file=root / "config.json",
            )
            try:
                check(server.url, server.index)
            finally:
                server.stop()


if __name__ == "__main__":
    main()

