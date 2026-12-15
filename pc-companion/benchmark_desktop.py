import json
import os
import platform
import statistics
import sys
import tempfile
import time
from pathlib import Path

BOOK_COUNT, CHAPTER_COUNT, REPEAT_RUNS, WARM_SEARCH_RUNS = 1000, 96, 5, 7
UNIQUE_TOKEN = "星渊独印9F4C"
CN_DIGITS = "零一二三四五六七八九"
PARA = "春风拂过山谷，书页在桌案上轻轻翻动，远处的灯火映照着静谧的夜色，行人在石板路上缓缓前行。\n"

def _cn_num(n: int) -> str:
    tens, ones = divmod(n, 10)
    head = "" if tens == 0 else ("十" if tens == 1 else f"{CN_DIGITS[tens]}十")
    return head + ("" if ones == 0 else CN_DIGITS[ones])

def _ms(start: float) -> float:
    return round((time.perf_counter() - start) * 1000.0, 3)

def _require(actual: int, expected: int, label: str) -> int:
    if actual != expected:
        raise RuntimeError(f"{label} count mismatch: expected {expected}, got {actual}")
    return actual

def _bench(runs: int, fn, count_fn, expected: int, label: str) -> dict:
    samples = []
    for _ in range(runs):
        t0 = time.perf_counter()
        result = fn()
        samples.append(_ms(t0))
        _require(count_fn(result), expected, label)
    return {"single_ms": samples[0], "median_ms": round(statistics.median(samples), 3), "runs": runs, "count": expected}

def _build_dataset(lib_dir: Path) -> Path:
    body = PARA * 82
    chapters = [
        f"第{_cn_num(ch)}章 纪事\n{body}" + (f"线索：{UNIQUE_TOKEN}。\n" if ch == 72 else "")
        for ch in range(1, CHAPTER_COUNT + 1)
    ]
    large_book = lib_dir / "book_0000_large.txt"
    large_book.write_text("".join(chapters), encoding="utf-8")
    for idx in range(1, BOOK_COUNT):
        (lib_dir / f"book_{idx:04d}.txt").write_text(f"第一章 概览\n合成书目编号 {idx:04d}。\n", encoding="utf-8")
    return large_book

def run_benchmark() -> dict:
    script_dir = str(Path(__file__).resolve().parent)
    if script_dir not in sys.path:
        sys.path.insert(0, script_dir)
    prev_cfg = os.environ.get("MYREADER_CONFIG_FILE")
    clear_cache = None
    try:
        with tempfile.TemporaryDirectory(prefix="myreader_bench_") as tmp_name:
            tmp_dir = Path(tmp_name)
            lib_dir, cfg_file = tmp_dir / "library", tmp_dir / "config.json"
            lib_dir.mkdir()
            large_book = _build_dataset(lib_dir)
            os.environ["MYREADER_CONFIG_FILE"] = str(cfg_file)
            import myreader_pc_server
            from pc_companion.readers import TextBookParser

            clear_cache = getattr(TextBookParser._cached, "cache_clear", None)
            if callable(clear_cache):
                clear_cache()
            index = None
            try:
                t0 = time.perf_counter()
                index = myreader_pc_server.PcLibraryIndex(lib_dir, [], "bench-device", config_file=cfg_file)
                init_ms = _ms(t0)
                init_count = _require(len(index.catalog_dtos()), BOOK_COUNT, "init")
                count_items = len
                first_rescan = _bench(1, index.rescan, count_items, BOOK_COUNT, "first_rescan")
                repeat_rescan = _bench(REPEAT_RUNS, index.rescan, count_items, BOOK_COUNT, "repeat_rescan")
                catalog_dtos = _bench(REPEAT_RUNS, index.catalog_dtos, len, BOOK_COUNT, "catalog_dtos")
                def do_search():
                    return TextBookParser.search(large_book, UNIQUE_TOKEN, limit=10)

                cold_search = _bench(1, do_search, len, 1, "text_search_cold")
                warm_search = _bench(WARM_SEARCH_RUNS, do_search, len, 1, "text_search_warm")
                chapter_count = _require(len(TextBookParser.chapters(large_book)["chapters"]), CHAPTER_COUNT, "chapters")
                large_bytes = large_book.stat().st_size
            finally:
                if index is not None:
                    index.close()
            return {
                "platform": sys.platform,
                "python_version": platform.python_version(),
                "dataset": {"book_count": BOOK_COUNT, "large_book_bytes": large_bytes, "large_book_chapters": chapter_count},
                "metrics": {
                    "init": {"ms": init_ms, "count": init_count},
                    "first_rescan": {"ms": first_rescan["single_ms"], "count": first_rescan["count"]},
                    "repeat_rescan": repeat_rescan,
                    "catalog_dtos": catalog_dtos,
                    "text_search": {"single_ms": cold_search["single_ms"], "warm_median_ms": warm_search["median_ms"], "warm_runs": WARM_SEARCH_RUNS, "hits": warm_search["count"]},
                },
            }
    finally:
        if callable(clear_cache):
            clear_cache()
        if prev_cfg is None:
            os.environ.pop("MYREADER_CONFIG_FILE", None)
        else:
            os.environ["MYREADER_CONFIG_FILE"] = prev_cfg

if __name__ == "__main__":
    print(json.dumps(run_benchmark(), indent=2, ensure_ascii=True))
