"""Compatibility facade re-exporting modular engines from pc_companion."""

import shutil
import subprocess
import time
from concurrent.futures import Future
from http.client import HTTPSConnection

from pc_companion.bridge import (
    LAN_IPV4_NETWORKS,
    PcRemotePreviewCache,
    PcReverseBridge,
    PcReverseBridgeManager,
    PeerAddressForbidden,
    RemotePreviewTooLarge,
)
from pc_companion.common import (
    _ACTIVE_FILES,
    _COVER_ERRORS,
    _IMAGE_ARCHIVE_ERRORS,
    _IMAGE_LIMIT,
    _IMAGE_TYPES,
    _STAGE_LOCK,
    CHUNK_SIZE,
    ExifTags,
    Image,
    ImageOps,
    THUMB_DIR_NAME,
    VAULT_NAME,
    XML_LIMIT,
    _attribute,
    _cache_key,
    _children,
    _descendants,
    _first,
    _local,
    _member_bytes,
    _rel_id,
    _xml,
    _xml_bytes,
    _zip_target,
    atomic_json,
    copy_chunks,
    is_in_vault,
    safe_filename,
    safe_path,
    staged_path,
)
from pc_companion.discovery import (
    BUILTIN_LEGADO_SOURCES,
    LEGADO_DOWNLOAD_LIMIT,
    PcWebNovelScraper,
    WebDownloadTooLarge,
    _REGEX_WORKER,
    _RegexWorker,
    _legado_request,
    _legado_rule,
    _public_addresses,
    _public_fetch,
    _rule_document,
    download_comic_to_cbz,
    fetch_legado_json,
    fetch_online_image,
    online_image_user_agent,
    parse_legado_sources,
    source_identity,
    source_type,
)
from pc_companion.lan import PcLanPeerManager
from pc_companion.readers import (
    _COMIC_ZIP_POOL,
    _EPUB_ASSET_TYPES,
    ComicArchiveParser,
    DocxParser,
    ImageExifReader,
    PcPdfToolkit,
    PcReadingStats,
    PcVideoTranscoder,
    PptxParser,
    TextBookParser,
    _ComicHandlePool,
    _EpubChapterHtml,
    _ReadableHtml,
    _open_image_zip,
    _readable_html,
)
from pc_companion.storage import PcStorageAnalyzer, _walk_files
from pc_companion.tasks import PcBackgroundTaskManager, TaskCancelled
from pc_companion.thumbnails import PcThumbnailManager, _image_type
