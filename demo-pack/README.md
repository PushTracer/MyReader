# Built-in offline QA media

The five fixtures are synthetic and contain no personal, third-party, or network
content. They are embedded only by Android's myreaderPreview build and the
Windows --preview packager. Their total size is about 8.8 MiB before bundling.
Normally do not regenerate them. The single copy in assets/myreader-demo is the
source of truth for both platforms; manifest.json contains the size and SHA-256
of each asset. Use the tests in pc-companion/test_bundled_demo_pack.py and the
frozen EXE smoke test to check the pack. Neither substitutes for native
WebView2 and Android device acceptance.

To intentionally refresh all sample assets, run python demo-pack/generate.py
with Pillow, reportlab, python-docx, FFmpeg (libx264/AAC), and Noto Sans CJK SC
available. Set --font or --ffmpeg if the tools live in a different location.
Review changes to images, DOCX rendering, PDF page/image counts and MP4 decode;
the generator also rewrites the manifest. The app never invokes this tool.

