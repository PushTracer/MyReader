"""Background worker pools and task receipt persistence."""

import atexit
import base64
import codecs
import copy
import ctypes
import errno
import html
import hmac
import io
import ipaddress
import json
import math
import mmap
import os
import posixpath
import re
import secrets
import shutil
import socket
import ssl
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unicodedata
import uuid
import warnings
import xml.etree.ElementTree as ET
import zlib
from collections import OrderedDict, defaultdict
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import ExitStack, contextmanager, suppress
from datetime import datetime, timedelta
from decimal import Decimal
from functools import lru_cache
from hashlib import sha1
from html.parser import HTMLParser
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from pathlib import Path
from queue import Empty, Queue
from urllib.error import HTTPError, URLError
from urllib.parse import quote, quote_plus, unquote, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from xml.dom import Node, minidom
from zipfile import ZIP_DEFLATED, ZIP_STORED, BadZipFile, ZipFile, is_zipfile
from pc_companion.common import atomic_json

class TaskCancelled(Exception):
    pass


class _TaskReporter:
    def __init__(self, manager, task_id, cancelled):
        self.manager = manager
        self.task_id = task_id
        self.cancelled = cancelled

    def update(self, progress, detail=""):
        progress = min(float(progress), 1) if math.isfinite(progress) and progress >= 0 else -1
        detail = str(detail)
        with self.manager._lock:
            state = self.manager._tasks[self.task_id]
            if (state["progress"], state["detail"]) == (progress, detail):
                return
            state.update(progress=progress, detail=detail)
        self.manager._notify_change()

    def is_cancelled(self):
        return self.cancelled.is_set()

    def check_cancelled(self):
        if self.is_cancelled():
            raise TaskCancelled("Cancelled")


class PcBackgroundTaskManager:
    def __init__(self, receipt_file=None, *, on_change=None):
        self._lock = threading.RLock()
        self._pool = ThreadPoolExecutor(max_workers=3, thread_name_prefix="MyReader work")
        self._pools = {
            "network": ThreadPoolExecutor(max_workers=2, thread_name_prefix="MyReader network"),
            "subscriptions": ThreadPoolExecutor(max_workers=1, thread_name_prefix="MyReader subscriptions"),
            "storage": ThreadPoolExecutor(max_workers=1, thread_name_prefix="MyReader storage"),
        }
        self._tasks = {}
        self._events = {}
        self._receipt_file = receipt_file
        self._on_change = on_change
        if receipt_file and receipt_file.is_file():
            try:
                for task in json.loads(receipt_file.read_text(encoding="utf-8")):
                    if task["status"] == "RUNNING":
                        task.update(status="FAILED", detail="Interrupted by server shutdown",
                                    resultMessage="Interrupted by server shutdown", finishedAt=int(time.time() * 1000))
                    self._tasks[task["id"]] = task
            except (OSError, TypeError, ValueError, KeyError):
                self._tasks.clear()

    def _save(self):
        if self._receipt_file:
            atomic_json(self._receipt_file, list(self._tasks.values()))

    def _notify_change(self):
        if self._on_change is not None:
            self._on_change()

    def enqueue(self, kind, title, subtitle, runner, *, on_done=None, persist_start=True, lane=None):
        task_id = uuid.uuid4().hex
        event = threading.Event()
        with self._lock:
            self._tasks[task_id] = {
                "id": task_id, "kind": kind, "title": title, "subtitle": subtitle,
                "status": "RUNNING", "detail": "", "progress": 0, "createdAt": int(time.time() * 1000),
                "finishedAt": None, "resultId": None, "resultMessage": "",
            }
            self._events[task_id] = event
            try:
                if persist_start:
                    self._save()
                self._pools.get(lane, self._pool).submit(self._run, task_id, event, runner, on_done)
            except Exception:
                self._tasks.pop(task_id)
                self._events.pop(task_id)
                raise
        self._notify_change()
        return task_id

    def _run(self, task_id, event, runner, on_done):
        reporter = _TaskReporter(self, task_id, event)
        try:
            reporter.check_cancelled()
            result = runner(reporter)
            if isinstance(result, dict):
                result_id = result.get("resultId")
                message = result.get("resultMessage", "")
            elif isinstance(result, tuple) and len(result) == 2:
                result_id, message = result
            else:
                result_id, message = None, str(result) if result is not None else ""
            fields = {"status": "COMPLETED", "progress": 1, "resultId": result_id, "resultMessage": message}
        except TaskCancelled as exc:
            fields = {"status": "CANCELLED", "detail": str(exc), "resultMessage": str(exc)}
        except Exception as exc:
            message = str(exc) or type(exc).__name__
            fields = {"status": "FAILED", "detail": message, "resultMessage": message}
        if on_done:
            try:
                on_done()
            except Exception as exc:
                message = str(exc) or type(exc).__name__
                fields = {"status": "FAILED", "detail": message, "resultMessage": message}
        try:
            with self._lock:
                self._tasks[task_id].update(fields, finishedAt=int(time.time() * 1000))
                self._events.pop(task_id, None)
                self._save()
        finally:
            self._notify_change()

    def list_tasks(self):
        with self._lock:
            return [dict(task) for task in reversed(self._tasks.values())]

    def relocate_receipts(self, path):
        with self._lock:
            self._receipt_file = path

    def cancel(self, task_id):
        with self._lock:
            event = self._events.get(task_id)
            changed = event is not None and not event.is_set()
            if changed:
                event.set()
        if changed:
            self._notify_change()
        return event is not None

    def clear_finished(self):
        with self._lock:
            finished = [key for key, task in self._tasks.items() if task["status"] != "RUNNING"]
            for key in finished:
                del self._tasks[key]
            self._save()
        if finished:
            self._notify_change()
        return len(finished)

    def close(self):
        with self._lock:
            for event in self._events.values():
                event.set()
        self._pool.shutdown(wait=True)
        for pool in self._pools.values():
            pool.shutdown(wait=True)

