#!/usr/bin/env python3
"""极简免费听书台本地后端服务（纯 Python 标准库，仅监听本机 127.0.0.1:8770）。"""

from __future__ import annotations

import argparse
import base64
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import mimetypes
import os
from pathlib import Path
import re
import subprocess
import sys
import threading
from typing import Any
from urllib.parse import parse_qs, quote, unquote, urlparse
import webbrowser

import book_engine as be


PROJECT_DIR = Path(__file__).resolve().parent
WEB_DIR = PROJECT_DIR / "web"

EXPORT_LOCK = threading.Lock()
EXPORT_CANCEL = threading.Event()
EXPORT_STATE: dict[str, Any] = {
    "running": False,
    "book_title": "",
    "current_chapter": 0,
    "total_chapters": 0,
    "current_para": 0,
    "total_paras": 0,
    "pct": 0,
    "label": "",
    "out_dir": "",
    "files": [],
    "error": "",
    "cancelled": False,
}

BOOK_TOC_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)$")
BOOK_CHAPTER_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/chapter/(\d+)$")
BOOK_SEARCH_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/search$")
BOOK_NOTES_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/notes$")
BOOK_NOTES_EXPORT_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/notes/export$")
BOOK_BM_TOGGLE_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/bookmarks/toggle$")
BOOK_BM_DELETE_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/bookmarks/delete$")
BOOK_HL_UPSERT_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/highlights/upsert$")
BOOK_HL_DELETE_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/highlights/delete$")
BOOK_PROGRESS_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/progress$")
BOOK_DELETE_RE = re.compile(r"^/api/books/([a-zA-Z0-9_-]+)/delete$")


def _set_export_state(**kwargs: Any) -> None:
    with EXPORT_LOCK:
        EXPORT_STATE.update(kwargs)


def _get_export_state() -> dict[str, Any]:
    with EXPORT_LOCK:
        return {**EXPORT_STATE, "files": list(EXPORT_STATE.get("files") or [])}


def safe_resolve_child(base_dir: Path, raw_name: str) -> Path:
    clean = raw_name.strip().lstrip("/\\")
    if not clean or ".." in Path(clean).parts:
        raise be.BookToolError("无效的文件路径。")
    base = base_dir.resolve()
    target = (base / clean).resolve()
    if target != base and base not in target.parents:
        raise be.BookToolError("不允许访问目录之外的文件。")
    return target


def make_handler(
    web_dir: Path = WEB_DIR,
    library_dir: Path = be.LIBRARY_DIR,
    output_dir: Path = be.OUTPUT_DIR,
    cache_dir: Path = be.CACHE_DIR,
    config_path: Path = be.CONFIG_PATH,
    pron_path: Path = be.PRONUNCIATION_PATH,
    samples_dir: Path = be.SAMPLES_DIR,
    secrets_path: Path = be.SECRETS_PATH,
):
    class AudiobookHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            pass

        def _send_json(self, payload: Any, status: int = 200) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _send_bytes(
            self,
            raw: bytes,
            content_type: str,
            extra_headers: dict[str, str] | None = None,
        ) -> None:
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            for k, v in (extra_headers or {}).items():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def _read_json_body(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0:
                return {}
            if length > 45 * 1024 * 1024:
                raise be.BookToolError("导入文件过大（单本上限约 30 MB）。")
            raw = self.rfile.read(length)
            try:
                data = json.loads(raw.decode("utf-8"))
            except json.JSONDecodeError as exc:
                raise be.BookToolError(f"请求格式无效：{exc.msg}") from exc
            if not isinstance(data, dict):
                raise be.BookToolError("请求体必须是 JSON 对象。")
            return data

        def _serve_static(self, file_path: Path) -> None:
            if not file_path.exists() or not file_path.is_file():
                self._send_json({"error": "找不到请求的文件。"}, status=404)
                return
            ctype, _ = mimetypes.guess_type(str(file_path))
            if file_path.suffix.lower() in (".html", ".css", ".js"):
                ctype = f"{ctype or 'text/plain'}; charset=utf-8"
            else:
                ctype = ctype or "application/octet-stream"
            data = file_path.read_bytes()
            self._send_bytes(data, ctype)

        def do_GET(self) -> None:
            path = urlparse(self.path).path
            try:
                if path == "/api/state":
                    books = be.ensure_sample_book_seeded(library_dir, samples_dir)
                    cfg = be.load_config(config_path)
                    self._send_json(
                        {
                            "books": books,
                            "config": cfg,
                            "pronunciation": be.load_pronunciation_map(pron_path),
                            "voices": be.PROVIDER_VOICES.get(cfg["provider"], be.PROVIDER_VOICES["edge"]),
                            "providers": be.TTS_PROVIDERS,
                            "provider_voices": be.PROVIDER_VOICES,
                            "minimax_models": be.MINIMAX_MODELS,
                            "minimax_emotions": be.MINIMAX_EMOTIONS,
                            "secret_status": be.get_secret_status(secrets_path),
                            "cache_stats": be.get_tts_cache_stats(cache_dir),
                            "export_status": _get_export_state(),
                            "output_dir": str(output_dir),
                        }
                    )
                    return

                if path == "/api/export/status":
                    self._send_json(_get_export_state())
                    return

                if m := BOOK_CHAPTER_RE.match(path):
                    book_id, ch_idx = m.group(1), int(m.group(2))
                    self._send_json(be.get_book_chapter(book_id, ch_idx, library_dir))
                    return

                if m := BOOK_SEARCH_RE.match(path):
                    book_id = m.group(1)
                    qs = parse_qs(urlparse(self.path).query)
                    q = (qs.get("q") or [""])[0]
                    limit = int((qs.get("limit") or ["80"])[0])
                    self._send_json(be.search_book(book_id, q, limit=limit, library_dir=library_dir))
                    return

                if m := BOOK_NOTES_EXPORT_RE.match(path):
                    book_id = m.group(1)
                    fname, md_text = be.export_book_notes_markdown(book_id, library_dir)
                    self._send_bytes(
                        md_text.encode("utf-8"),
                        "text/markdown; charset=utf-8",
                        extra_headers={
                            "Content-Disposition": f"attachment; filename*=UTF-8''{quote(fname)}",
                        },
                    )
                    return

                if m := BOOK_NOTES_RE.match(path):
                    book_id = m.group(1)
                    self._send_json(be.load_book_notes(book_id, library_dir))
                    return

                if m := BOOK_TOC_RE.match(path):
                    book_id = m.group(1)
                    self._send_json(be.get_book_toc(book_id, library_dir))
                    return

                rel = "index.html" if path in ("", "/") else unquote(path.lstrip("/"))
                target = safe_resolve_child(web_dir, rel)
                self._serve_static(target)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                return
            except be.BookToolError as exc:
                self._send_json({"error": str(exc)}, status=400)
            except Exception as exc:
                self._send_json({"error": f"服务内部错误：{exc}"}, status=500)

        def do_POST(self) -> None:
            path = urlparse(self.path).path
            try:
                body = self._read_json_body()

                if path == "/api/books/import":
                    filename = str(body.get("filename", "")).strip()
                    b64 = str(body.get("data_base64", "")).strip()
                    if not filename or not b64:
                        raise be.BookToolError("请选择有效的 .txt 或 .epub 电子书文件。")
                    if "," in b64 and b64.lower().startswith("data:"):
                        b64 = b64.split(",", 1)[1]
                    try:
                        raw_bytes = base64.b64decode(b64, validate=True)
                    except Exception as exc:
                        raise be.BookToolError("文件传输数据损坏，请重新导入。") from exc
                    if not raw_bytes:
                        raise be.BookToolError("导入的文件是空的。")
                    meta = be.import_book_to_library(filename, raw_bytes, library_dir)
                    self._send_json({"ok": True, "book": meta, "books": be.list_books(library_dir)})
                    return

                if m := BOOK_BM_TOGGLE_RE.match(path):
                    book_id = m.group(1)
                    ch_idx = int(body.get("chapter_index", 0))
                    para_idx = int(body.get("para_index", 0))
                    res = be.toggle_bookmark(book_id, ch_idx, para_idx, library_dir)
                    self._send_json({"ok": True, **res})
                    return

                if m := BOOK_BM_DELETE_RE.match(path):
                    book_id = m.group(1)
                    bm_id = str(body.get("id", "")).strip()
                    notes = be.delete_bookmark(book_id, bm_id, library_dir)
                    self._send_json({"ok": True, "notes": notes})
                    return

                if m := BOOK_HL_UPSERT_RE.match(path):
                    book_id = m.group(1)
                    res = be.upsert_highlight(
                        book_id=book_id,
                        chapter_index=int(body.get("chapter_index", 0)),
                        para_index=int(body.get("para_index", 0)),
                        start=int(body.get("start", 0)),
                        end=int(body.get("end", 0)),
                        color=str(body.get("color", "gold")),
                        note=str(body.get("note", "")),
                        highlight_id=str(body.get("id") or "").strip() or None,
                        library_dir=library_dir,
                    )
                    self._send_json({"ok": True, **res})
                    return

                if m := BOOK_HL_DELETE_RE.match(path):
                    book_id = m.group(1)
                    hl_id = str(body.get("id", "")).strip()
                    notes = be.delete_highlight(book_id, hl_id, library_dir)
                    self._send_json({"ok": True, "notes": notes})
                    return

                if m := BOOK_PROGRESS_RE.match(path):
                    book_id = m.group(1)
                    ch_idx = int(body.get("chapter_index", 0))
                    para_idx = int(body.get("para_index", 0))
                    updated = be.save_book_progress(book_id, ch_idx, para_idx, library_dir)
                    self._send_json({"ok": True, "book": updated})
                    return

                if m := BOOK_DELETE_RE.match(path):
                    book_id = m.group(1)
                    books = be.delete_book(book_id, library_dir)
                    self._send_json({"ok": True, "books": books})
                    return

                if path == "/api/tts/speak":
                    text = str(body.get("text", "")).strip()
                    cfg = be.load_config(config_path)
                    if isinstance(body.get("provider"), str) and body["provider"].strip() in be.VALID_PROVIDERS:
                        cfg["provider"] = body["provider"].strip()
                    voice = str(body.get("voice") or be.get_active_voice(cfg)).strip()
                    speed = float(body.get("speed") if body.get("speed") is not None else cfg["speed"])
                    force_refresh = bool(body.get("force_refresh", False))
                    pmap = be.load_pronunciation_map(pron_path)
                    secs = be.load_secrets(secrets_path)
                    mp3_bytes, hit = be.synthesize_text_cached(
                        raw_text=text,
                        voice=voice,
                        speed=speed,
                        pron_map=pmap,
                        cache_dir=cache_dir,
                        force_refresh=force_refresh,
                        config=cfg,
                        secrets=secs,
                    )
                    self._send_bytes(
                        mp3_bytes,
                        "audio/mpeg",
                        extra_headers={
                            "X-Cache-Hit": "1" if hit else "0",
                            "X-TTS-Provider": cfg["provider"],
                        },
                    )
                    return

                if path == "/api/tts/test":
                    draft_cfg = be.load_config(config_path)
                    draft_patch = {k: v for k, v in body.items() if not k.endswith("_api_key")}
                    be._apply_config_fields(draft_cfg, draft_patch)
                    draft_secs = be.load_secrets(secrets_path)
                    for key_name, clear_flag in (
                        ("siliconflow_api_key", "clear_siliconflow_key"),
                        ("minimax_api_key", "clear_minimax_key"),
                        ("custom_api_key", "clear_custom_key"),
                    ):
                        if body.get(clear_flag):
                            draft_secs[key_name] = ""
                        elif isinstance(body.get(key_name), str) and body[key_name].strip():
                            draft_secs[key_name] = body[key_name].strip()
                    sample = str(body.get("text") or "").strip() or "清风徐来，水波不兴。当前音源连接成功，可以开始听书啦。"
                    mp3_bytes = be.synthesize_provider_test_audio(
                        draft_config=draft_cfg,
                        draft_secrets=draft_secs,
                        sample_text=sample,
                    )
                    self._send_bytes(
                        mp3_bytes,
                        "audio/mpeg",
                        extra_headers={"X-TTS-Provider": str(draft_cfg.get("provider") or "edge")},
                    )
                    return

                if path == "/api/config":
                    be.save_secrets(body, secrets_path)
                    saved = be.save_config(body, config_path)
                    self._send_json(
                        {
                            "ok": True,
                            "config": saved,
                            "secret_status": be.get_secret_status(secrets_path),
                        }
                    )
                    return

                if path == "/api/pronunciation":
                    rules = body.get("rules") if isinstance(body.get("rules"), dict) else body
                    saved = be.save_pronunciation_map(rules, pron_path)
                    self._send_json({"ok": True, "pronunciation": saved})
                    return

                if path == "/api/cache/clear":
                    cleared = be.clear_tts_cache(cache_dir)
                    self._send_json({"ok": True, **cleared, "cache_stats": {"count": 0, "bytes": 0}})
                    return

                if path == "/api/export/start":
                    book_id = str(body.get("book_id", "")).strip()
                    start_ch = int(body.get("start_chapter", 0))
                    end_ch = int(body.get("end_chapter", start_ch))
                    include_lrc = bool(body.get("include_lrc", True))
                    if end_ch < start_ch:
                        start_ch, end_ch = end_ch, start_ch
                    indices = list(range(start_ch, end_ch + 1))
                    if len(indices) > 200:
                        raise be.BookToolError("单次批量导出最多支持 200 章，请分批导出。")

                    with EXPORT_LOCK:
                        if EXPORT_STATE["running"]:
                            self._send_json({"error": "当前已有导出任务正在运行，请等待完成或先取消。"}, status=409)
                            return
                        EXPORT_CANCEL.clear()
                        EXPORT_STATE.update(
                            {
                                "running": True,
                                "book_title": "",
                                "current_chapter": 0,
                                "total_chapters": len(indices),
                                "current_para": 0,
                                "total_paras": 0,
                                "pct": 2,
                                "label": f"准备导出 {len(indices)} 章…",
                                "out_dir": "",
                                "files": [],
                                "error": "",
                                "cancelled": False,
                            }
                        )

                    cfg = be.load_config(config_path)
                    if isinstance(body.get("voice"), str) and body["voice"].strip():
                        v = body["voice"].strip()
                        cfg["voice"] = v
                        cfg[be._provider_voice_field(cfg["provider"])] = v
                    if body.get("speed") is not None:
                        cfg["speed"] = float(body["speed"])
                    pmap = be.load_pronunciation_map(pron_path)
                    secs = be.load_secrets(secrets_path)

                    def worker() -> None:
                        try:
                            res = be.export_chapters_to_mp3(
                                book_id=book_id,
                                chapter_indices=indices,
                                config=cfg,
                                pron_map=pmap,
                                library_dir=library_dir,
                                output_dir=output_dir,
                                cache_dir=cache_dir,
                                include_lrc=include_lrc,
                                progress_cb=lambda p: _set_export_state(**p),
                                cancel_event=EXPORT_CANCEL,
                                secrets=secs,
                            )
                            _set_export_state(
                                running=False,
                                book_title=res["book_title"],
                                pct=100 if not res["cancelled"] else EXPORT_STATE["pct"],
                                label="已取消导出" if res["cancelled"] else f"已导出 {len(res['files'])} 章 MP3",
                                out_dir=res["out_dir"],
                                files=res["files"],
                                cancelled=res["cancelled"],
                            )
                        except Exception as exc:
                            _set_export_state(
                                running=False,
                                error=str(exc),
                                label="导出失败",
                            )

                    threading.Thread(target=worker, daemon=True).start()
                    self._send_json({"ok": True, "export_status": _get_export_state()})
                    return

                if path == "/api/export/cancel":
                    EXPORT_CANCEL.set()
                    self._send_json({"ok": True})
                    return

                if path == "/api/open-output":
                    output_dir.mkdir(parents=True, exist_ok=True)
                    sub = str(body.get("folder", "")).strip()
                    target = safe_resolve_child(output_dir, sub) if sub else output_dir
                    if not target.exists():
                        target = output_dir
                    if os.name == "nt":
                        subprocess.Popen(["explorer.exe", str(target)])
                    self._send_json({"ok": True, "output_dir": str(target)})
                    return

                self._send_json({"error": f"未知接口：{path}"}, status=404)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                return
            except be.BookToolError as exc:
                self._send_json({"error": str(exc)}, status=400)
            except Exception as exc:
                self._send_json({"error": f"服务处理失败：{exc}"}, status=500)

    return AudiobookHandler


def _is_already_running(host: str, port: int) -> bool:
    from urllib import request as urllib_request

    try:
        with urllib_request.urlopen(f"http://{host}:{port}/api/state", timeout=1.2) as resp:
            return resp.status == 200
    except Exception:
        return False


def run_server(host: str = "127.0.0.1", port: int = 8770, open_browser: bool = False) -> None:
    be.configure_console_utf8()
    url = f"http://{host}:{port}"

    if _is_already_running(host, port):
        print("=" * 56)
        print(f"  极简免费听书台已经在运行中：{url}")
        print("  无需重复启动，已直接为你打开浏览器页面。")
        print("=" * 56)
        if open_browser:
            webbrowser.open(url)
        return

    handler_cls = make_handler()
    httpd: ThreadingHTTPServer | None = None
    bound_port = port
    for candidate in range(port, port + 10):
        try:
            httpd = ThreadingHTTPServer((host, candidate), handler_cls)
            bound_port = candidate
            break
        except OSError:
            continue

    if httpd is None:
        print(f"[出错提示] 端口 {port}～{port + 9} 均被占用，请关闭占用程序后再试。", file=sys.stderr)
        return

    url = f"http://{host}:{bound_port}"
    print("=" * 56)
    print("  极简免费听书台已启动")
    print(f"  请在浏览器打开：{url}")
    print("  使用期间请不要关闭本窗口；听完直接点右上角 × 关闭即可。")
    print("=" * 56)
    sys.stdout.flush()

    if open_browser:
        threading.Timer(0.6, lambda: webbrowser.open(url)).start()

    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n已关闭听书台。")
    finally:
        httpd.server_close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="极简免费听书台本地服务")
    parser.add_argument("--host", default="127.0.0.1", help="监听地址（默认仅本机 127.0.0.1）")
    parser.add_argument("--port", type=int, default=8770, help="监听端口（默认 8770）")
    parser.add_argument("--open-browser", action="store_true", help="启动后自动打开系统默认浏览器")
    args = parser.parse_args(argv)
    run_server(host=args.host, port=args.port, open_browser=args.open_browser)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
