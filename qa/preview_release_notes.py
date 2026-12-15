"""Publish Android preview certificate metadata without handling signing keys."""
import argparse
import re
from pathlib import Path


FINGERPRINT_RE = re.compile(r"[a-fA-F0-9]{64}")
UPGRADE_HEADING = "### Android 预览安装与签名"


def signing_fingerprint(apksigner_output):
    matches = {
        item.lower() for item in re.findall(
            r"^Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]{64})\s*$",
            apksigner_output, re.MULTILINE
        )
    }
    return next(iter(matches)) if len(matches) == 1 else ""


def release_notes(original, fingerprint):
    fingerprint = fingerprint.strip().lower()
    signed_by = (f"- 此 APK 的签名证书 SHA-256：`{fingerprint}`（不同于下载文件的 SHA-256）。"
                 if FINGERPRINT_RE.fullmatch(fingerprint)
                 else "- APK 已通过签名校验；本次没有取得可报告的证书指纹。")
    return "\n".join([
        original.rstrip(), "", UPGRADE_HEADING, "",
        "- 应用包名为 `com.myreader.preview`，与正式版隔离。",
        signed_by,
        "- 每次预览使用临时测试签名，证书可能与旧预览不同，不能假定可覆盖升级。",
        "- Android 拒绝覆盖时，请保留旧预览与现有资料，不要为安装新包而卸载或清除数据；"
        "若要试新包，请用另一台测试设备或独立的测试环境。不要修改正式版。",
        "",
    ])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    extract = actions.add_parser("cert")
    extract.add_argument("verification_log", type=Path)
    render = actions.add_parser("notes")
    render.add_argument("original", type=Path)
    render.add_argument("fingerprint")
    render.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.action == "cert":
        print(signing_fingerprint(args.verification_log.read_text(encoding="utf-8")))
    else:
        args.output.write_text(
            release_notes(args.original.read_text(encoding="utf-8"), args.fingerprint), encoding="utf-8"
        )


if __name__ == "__main__":
    main()
