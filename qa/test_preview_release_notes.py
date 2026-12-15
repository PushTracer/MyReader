import unittest

from qa.preview_release_notes import release_notes, signing_fingerprint


class PreviewNotesTest(unittest.TestCase):
    def test_uses_public_signer_certificate_not_the_apk_checksum(self):
        first, other = "a" * 64, "b" * 64
        log = f"Signer #1 certificate SHA-256 digest: {first.upper()}\n" + \
            f"Signer #2 certificate SHA-256 digest: {other}\n"
        self.assertEqual(first, signing_fingerprint(log))
        notes = release_notes("# Release\n", first)
        self.assertIn("com.myreader.preview", notes)
        self.assertIn(first, notes)
        self.assertNotIn(other, notes)
        self.assertIn("不能假定可覆盖升级", notes)
        self.assertIn("不要为安装新包而卸载或清除数据", notes)

    def test_fingerprint_format_change_still_publishes_caveat_without_guessing(self):
        invalid = "Signer #1 certificate SHA-256 digest: not-a-digest"
        self.assertEqual("", signing_fingerprint(invalid))
        self.assertIn("没有取得可报告", release_notes("# Release", "malformed"))
        self.assertIn("不能假定可覆盖升级", release_notes("# Release", ""))
