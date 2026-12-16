import tempfile
import unittest
from pathlib import Path

from myreader_pc_server import PcLibraryIndex
from pc_companion.native_presentation import (
    DEFAULT, DWMWA_CAPTION_COLOR, DWMWA_TEXT_COLOR, DWMWA_USE_IMMERSIVE_DARK_MODE,
    caption_attributes, initial_palette, tray_state,
)


class NativePresentationTests(unittest.TestCase):
    def test_windows_11_colors_and_high_contrast_fallback(self):
        self.assertEqual({}, caption_attributes(20348, False, True, "#12151d", "#edf1fc"))
        values = caption_attributes(22631, False, True, "#12151d", "#edf1fc")
        self.assertEqual(1, values[DWMWA_USE_IMMERSIVE_DARK_MODE])
        self.assertEqual(0x1d1512, values[DWMWA_CAPTION_COLOR])
        self.assertEqual(0xfcf1ed, values[DWMWA_TEXT_COLOR])
        values = caption_attributes(22631, True, True, "#12151d", "#edf1fc")
        self.assertEqual(DEFAULT, values[DWMWA_CAPTION_COLOR])
        self.assertEqual(DEFAULT, values[DWMWA_TEXT_COLOR])
        self.assertEqual(0, values[DWMWA_USE_IMMERSIVE_DARK_MODE])
        self.assertEqual(0, caption_attributes(22631, False, False, "#ffffff", "#ffffff")[DWMWA_TEXT_COLOR])

    def test_reads_actual_light_and_dark_palettes(self):
        css = Path(__file__).parent / "static" / "css" / "base.css"
        self.assertEqual((False,"#f7f0e4","#2d221a"), initial_palette(css,"warm_xuan"))
        self.assertEqual((True,"#12151d","#edf1fc"), initial_palette(css,"obsidian_dark"))

    def test_copy_address_only_for_active_lan(self):
        both = {"managed":True,"supported":True}
        self.assertEqual(("lan_on",True,True),tray_state(**both,paused=False,address="http://192.168.0.1:1"))
        self.assertEqual(("lan_on",True,False),tray_state(**both,paused=False,address=None))
        self.assertEqual(("lan_off",True,False),tray_state(**both,paused=True,address="http://192.168.0.1:1"))
        self.assertEqual(("lan_local",False,False),tray_state(managed=True,supported=False,paused=False,address="unused"))
        self.assertEqual(("lan_attached",False,False),tray_state(managed=False,supported=True,paused=False,address="unused"))

    def test_language_persists_across_instances_and_library_roots(self):
        with tempfile.TemporaryDirectory(prefix="myreader-lang-") as td:
            tmp = Path(td).resolve()
            cfg = tmp / "profile" / "pc.json"
            first = PcLibraryIndex(tmp/"first",[],"First",config_file=cfg)
            try:
                self.assertEqual("en",first.settings({"uiLanguage":"en"})["uiLanguage"])
                with self.assertRaises(ValueError):
                    first.settings({"uiLanguage":"unknown"})
            finally:
                first.close()
            second = PcLibraryIndex(tmp/"other",[],"Second",config_file=cfg)
            try:
                self.assertEqual("en",second.settings()["uiLanguage"])
                second.settings({"uiLanguage":"zh-CN"})
                self.assertEqual("zh-CN",second.settings()["uiLanguage"])
            finally:
                second.close()


if __name__ == "__main__":
    unittest.main()

