"""极简免费听书台离线自动化测试（不联网，覆盖解析、缓存、导出与本地接口）。"""

from __future__ import annotations

from array import array
import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import math
from pathlib import Path
import tempfile
import threading
import unittest
from unittest import mock
from urllib import error, request
import zipfile

import book_engine as be
import server


def make_tone_pcm(ms: int = 350) -> array:
    n = int(be.SAMPLE_RATE * ms / 1000)
    out = array("h")
    for i in range(n):
        out.append(int(10000 * math.sin(2.0 * math.pi * 440.0 * i / be.SAMPLE_RATE)))
    return out


def make_minimal_epub_bytes() -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("mimetype", "application/epub+zip")
        zf.writestr(
            "META-INF/container.xml",
            """<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>""",
        )
        zf.writestr(
            "OEBPS/content.opf",
            """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>山海测试录</dc:title>
    <dc:creator>测试作者</dc:creator>
  </metadata>
  <manifest>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine toc="ncx">
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
  </spine>
</package>""",
        )
        zf.writestr(
            "OEBPS/toc.ncx",
            """<?xml version="1.0" encoding="utf-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <navMap>
    <navPoint id="n1"><navLabel><text>第一回 启程</text></navLabel><content src="text/ch1.xhtml"/></navPoint>
    <navPoint id="n2"><navLabel><text>第二回 归途</text></navLabel><content src="text/ch2.xhtml"/></navPoint>
  </navMap>
</ncx>""",
        )
        zf.writestr(
            "OEBPS/text/ch1.xhtml",
            """<html><head><title>ignored</title><style>p{color:red}</style></head>
<body><h1>第一回 启程</h1><p>长孙先生踏雪而来，风声猎猎。</p><p>前方灯火未熄。</p></body></html>""",
        )
        zf.writestr(
            "OEBPS/text/ch2.xhtml",
            """<html><body><h2>第二回 归途</h2><p>山河已暮，归鸟入林。</p></body></html>""",
        )
    return buf.getvalue()


class BookParsingTests(unittest.TestCase):
    def test_txt_gbk_and_chapter_splitting(self) -> None:
        raw_txt = (
            "楔子\n很久以前，山中有一座古寺。\n\n"
            "第一章 风起\n第一段文字，包含逗号但不应被逗号切碎。第二句在这里。\n\n"
            "第二章 雨落\n夜雨敲窗，灯影摇曳。\n"
        )
        parsed = be.parse_txt_book(raw_txt.encode("gb18030"), fallback_title="测试小说")
        self.assertEqual(parsed["title"], "测试小说")
        self.assertEqual(len(parsed["chapters"]), 3)
        self.assertEqual(parsed["chapters"][0]["title"], "楔子")
        self.assertEqual(parsed["chapters"][1]["title"], "第一章 风起")
        # 逗号不应把同一短段切碎
        self.assertEqual(len(parsed["chapters"][1]["paragraphs"]), 1)
        self.assertIn("包含逗号", parsed["chapters"][1]["paragraphs"][0])

    def test_long_paragraph_splits_cleanly_at_sentence_boundaries(self) -> None:
        long_p = "这是第一句非常完整的话语用来测试分句效果。" * 10
        chunks = be.split_paragraph_for_narration(long_p, max_chars=90)
        self.assertGreater(len(chunks), 1)
        self.assertTrue(all(len(c) <= 90 for c in chunks))
        self.assertEqual("".join(chunks), long_p)

    def test_headingless_long_txt_auto_sections(self) -> None:
        para = "夜深人静，月光洒在青石板路上，远处传来阵阵更声。" * 4
        raw = "\n\n".join(para for _ in range(45))
        parsed = be.parse_txt_book(raw.encode("utf-8"), fallback_title="无章名长文")
        self.assertGreaterEqual(len(parsed["chapters"]), 2)
        self.assertEqual(parsed["chapters"][0]["title"], "第 1 节")

    def test_epub_parsing_toc_and_html_stripping(self) -> None:
        epub_bytes = make_minimal_epub_bytes()
        parsed = be.parse_book_bytes("demo.epub", epub_bytes)
        self.assertEqual(parsed["title"], "山海测试录")
        self.assertEqual(parsed["author"], "测试作者")
        self.assertEqual(parsed["format"], "epub")
        self.assertEqual(len(parsed["chapters"]), 2)
        self.assertEqual(parsed["chapters"][0]["title"], "第一回 启程")
        # 重复标题行被自动去除，style/title 标签内容不混入正文
        self.assertEqual(parsed["chapters"][0]["paragraphs"], ["长孙先生踏雪而来，风声猎猎。", "前方灯火未熄。"])
        self.assertEqual(parsed["chapters"][1]["title"], "第二回 归途")

    def test_narration_batch_packing_and_volume_config(self) -> None:
        paras = ["“不可！”", "“为何？”", "韩世忠冷笑一声，挥手示意众将退下。", "大帐内顿时安静下来。" * 13, "收尾短句。"]
        batches = be.group_paragraphs_into_batches(paras, target_chars=120)
        # 前 3 个短段合并为 1 批，长段独立成批，最后短句成批
        self.assertEqual(len(batches), 3)
        self.assertEqual(batches[0], paras[:3])
        self.assertEqual(batches[1], [paras[3]])
        self.assertEqual(batches[2], [paras[4]])
        # target_chars=0 时保持逐段不合并
        single_batches = be.group_paragraphs_into_batches(paras, target_chars=0)
        self.assertEqual(len(single_batches), len(paras))

        with tempfile.TemporaryDirectory() as td:
            cfg_p = Path(td) / "cfg.json"
            saved = be.save_config({"volume": 0.45, "tts_batch_chars": 450}, cfg_p)
            self.assertEqual(saved["volume"], 0.45)
            self.assertEqual(saved["tts_batch_chars"], 450)
            saved0 = be.save_config({"tts_batch_chars": 0}, cfg_p)
            self.assertEqual(saved0["tts_batch_chars"], 0)


class CacheExportAndServerTests(unittest.TestCase):
    def test_cache_export_mp3_lrc_and_http_apis(self) -> None:
        ffmpeg = be._get_ffmpeg_exe()
        with tempfile.TemporaryDirectory() as tmp_str:
            tmp = Path(tmp_str)
            lib_dir = tmp / "library"
            out_dir = tmp / "output"
            cache_dir = tmp / ".tts_cache"
            cfg_path = tmp / "config.json"
            pron_path = tmp / "pronunciation.json"
            sec_path = tmp / "tts_secrets.json"

            # 用真实 FFmpeg 生成一份合法测试 MP3
            sample_wav = tmp / "tone.wav"
            sample_mp3 = tmp / "tone.mp3"
            be._write_wav_pcm16(sample_wav, make_tone_pcm(320))
            be._run_ffmpeg(
                ffmpeg,
                ["-y", "-i", str(sample_wav), "-codec:a", "libmp3lame", "-b:a", "128k", str(sample_mp3)],
                "生成测试 MP3",
            )
            fake_mp3_bytes = sample_mp3.read_bytes()

            synth_calls: list[str] = []

            async def fake_edge_tts(text: str, voice: str, rate: str, out_mp3: Path, retries: int = 2) -> None:
                synth_calls.append(text)
                out_mp3.write_bytes(fake_mp3_bytes)

            with mock.patch.object(be, "_edge_tts_to_file", side_effect=fake_edge_tts):
                # 1. 启动临时本地服务并测试完整 API
                handler_cls = server.make_handler(
                    web_dir=server.WEB_DIR,
                    library_dir=lib_dir,
                    output_dir=out_dir,
                    cache_dir=cache_dir,
                    config_path=cfg_path,
                    pron_path=pron_path,
                    samples_dir=be.SAMPLES_DIR,
                    secrets_path=sec_path,
                )
                httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
                port = httpd.server_address[1]
                t = threading.Thread(target=httpd.serve_forever, daemon=True)
                t.start()
                try:
                    base = f"http://127.0.0.1:{port}"
                    # 首次打开自动载入示例书
                    with request.urlopen(f"{base}/api/state") as resp:
                        st = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(len(st["books"]), 1)

                    # 导入 EPUB
                    epub_b64 = base64.b64encode(make_minimal_epub_bytes()).decode("ascii")
                    imp_req = request.Request(
                        f"{base}/api/books/import",
                        data=json.dumps({"filename": "山海测试录.epub", "data_base64": epub_b64}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(imp_req) as resp:
                        imp_res = json.loads(resp.read().decode("utf-8"))
                    book_id = imp_res["book"]["id"]
                    self.assertEqual(imp_res["book"]["chapter_count"], 2)

                    # 读取单章与保存进度
                    with request.urlopen(f"{base}/api/books/{book_id}/chapter/0") as resp:
                        ch0 = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(ch0["title"], "第一回 启程")

                    prog_req = request.Request(
                        f"{base}/api/books/{book_id}/progress",
                        data=json.dumps({"chapter_index": 1, "para_index": 0}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(prog_req) as resp:
                        prog_res = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(prog_res["book"]["last_chapter"], 1)

                    # 添加多音字规则（长孙 -> 掌孙）并测试 TTS 合成与缓存命中
                    pron_req = request.Request(
                        f"{base}/api/pronunciation",
                        data=json.dumps({"rules": {"长孙": "掌孙"}}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(pron_req) as resp:
                        self.assertEqual(resp.status, 200)

                    speak_req = request.Request(
                        f"{base}/api/tts/speak",
                        data=json.dumps({"text": "长孙先生踏雪而来。"}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(speak_req) as resp:
                        self.assertEqual(resp.headers.get("X-Cache-Hit"), "0")
                        self.assertEqual(resp.read(), fake_mp3_bytes)
                    self.assertEqual(synth_calls[-1], "掌孙先生踏雪而来。")

                    # 第二次请求同一句直接命中缓存
                    with request.urlopen(speak_req) as resp:
                        self.assertEqual(resp.headers.get("X-Cache-Hit"), "1")
                    self.assertEqual(len(synth_calls), 1)

                    # 目录穿越防护
                    with self.assertRaises(error.HTTPError) as ctx:
                        request.urlopen(f"{base}/..%2Fserver.py")
                    self.assertEqual(ctx.exception.code, 400)
                finally:
                    httpd.shutdown()
                    httpd.server_close()

                # 2. 导出单章 MP3 + .lrc 同步歌词
                exp_res = be.export_chapters_to_mp3(
                    book_id=book_id,
                    chapter_indices=[0],
                    config=be.DEFAULT_CONFIG,
                    pron_map={"长孙": "掌孙"},
                    library_dir=lib_dir,
                    output_dir=out_dir,
                    cache_dir=cache_dir,
                    include_lrc=True,
                )
                self.assertEqual(len(exp_res["files"]), 1)
                mp3_file = Path(exp_res["out_dir"]) / exp_res["files"][0]
                lrc_file = mp3_file.with_suffix(".lrc")
                self.assertTrue(mp3_file.exists() and mp3_file.stat().st_size > 1000)
                self.assertTrue(lrc_file.exists())
                lrc_txt = lrc_file.read_text(encoding="utf-8")
                self.assertIn("[00:00.00]第一回 启程", lrc_txt)
                # LRC 歌词保持原字，不被多音字替换
                self.assertIn("长孙先生踏雪而来", lrc_txt)


class MultiProviderTests(unittest.TestCase):
    def test_siliconflow_minimax_custom_secrets_and_test_endpoint(self) -> None:
        fake_mp3 = b"ID3" + b"\x00" * 256
        captured: list[dict[str, object]] = []

        class StubTTSHandler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: object) -> None:
                pass

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                captured.append(
                    {
                        "path": self.path,
                        "auth": self.headers.get("Authorization", ""),
                        "body": body,
                    }
                )
                if self.path.startswith("/sf/speech") or self.path.startswith("/custom/speech"):
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/mpeg")
                    self.send_header("Content-Length", str(len(fake_mp3)))
                    self.end_headers()
                    self.wfile.write(fake_mp3)
                    return
                if self.path.startswith("/mm/t2a_v2"):
                    if body.get("text") == "TRIGGER_MM_ERR":
                        err_payload = json.dumps(
                            {"base_resp": {"status_code": 1008, "status_msg": "insufficient balance"}}
                        ).encode("utf-8")
                        self.send_response(200)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(err_payload)))
                        self.end_headers()
                        self.wfile.write(err_payload)
                        return
                    ok_payload = json.dumps(
                        {
                            "base_resp": {"status_code": 0, "status_msg": "success"},
                            "data": {"audio": fake_mp3.hex(), "status": 2},
                        }
                    ).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(ok_payload)))
                    self.end_headers()
                    self.wfile.write(ok_payload)
                    return
                self.send_response(404)
                self.end_headers()

        stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubTTSHandler)
        stub_port = stub_srv.server_address[1]
        threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

        try:
            with tempfile.TemporaryDirectory() as tmp_str:
                tmp = Path(tmp_str)
                lib_dir = tmp / "library"
                out_dir = tmp / "output"
                cache_dir = tmp / ".tts_cache"
                cfg_path = tmp / "config.json"
                pron_path = tmp / "pronunciation.json"
                sec_path = tmp / "tts_secrets.json"

                handler_cls = server.make_handler(
                    web_dir=server.WEB_DIR,
                    library_dir=lib_dir,
                    output_dir=out_dir,
                    cache_dir=cache_dir,
                    config_path=cfg_path,
                    pron_path=pron_path,
                    samples_dir=be.SAMPLES_DIR,
                    secrets_path=sec_path,
                )
                app_srv = ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
                app_port = app_srv.server_address[1]
                threading.Thread(target=app_srv.serve_forever, daemon=True).start()
                base = f"http://127.0.0.1:{app_port}"

                try:
                    # 1. 保存硅基流动配置和 API Key，验证状态返回脱敏且不泄露明文密钥
                    cfg_req = request.Request(
                        f"{base}/api/config",
                        data=json.dumps(
                            {
                                "provider": "siliconflow",
                                "siliconflow_base_url": f"http://127.0.0.1:{stub_port}/sf/speech",
                                "siliconflow_voice": "FunAudioLLM/CosyVoice2-0.5B:anna",
                                "siliconflow_api_key": "sk-secret-sf-987654321",
                            }
                        ).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(cfg_req) as resp:
                        res = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(res["config"]["provider"], "siliconflow")
                    self.assertTrue(res["secret_status"]["siliconflow"]["has_key"])
                    self.assertNotIn("987654321", json.dumps(res))

                    # 2. 通过 /api/tts/speak 调硅基流动并验证二次请求命中磁盘缓存
                    speak_req = request.Request(
                        f"{base}/api/tts/speak",
                        data=json.dumps({"text": "硅基流动试听一句。"}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(speak_req) as resp:
                        self.assertEqual(resp.headers.get("X-Cache-Hit"), "0")
                        self.assertEqual(resp.headers.get("X-TTS-Provider"), "siliconflow")
                        self.assertEqual(resp.read(), fake_mp3)
                    with request.urlopen(speak_req) as resp:
                        self.assertEqual(resp.headers.get("X-Cache-Hit"), "1")
                    self.assertEqual(len(captured), 1)
                    self.assertEqual(captured[0]["auth"], "Bearer sk-secret-sf-987654321")
                    self.assertEqual(captured[0]["body"]["voice"], "FunAudioLLM/CosyVoice2-0.5B:anna")

                    # 3. 测试 MiniMax（含 GroupId + emotion + hex 解码）通过 /api/tts/test
                    mm_test_req = request.Request(
                        f"{base}/api/tts/test",
                        data=json.dumps(
                            {
                                "provider": "minimax",
                                "minimax_base_url": f"http://127.0.0.1:{stub_port}/mm/t2a_v2",
                                "minimax_model": "speech-2.8-hd",
                                "minimax_voice": "audiobook_female_1",
                                "minimax_emotion": "calm",
                                "minimax_group_id": "grp123",
                                "minimax_api_key": "mm-secret-key-556677",
                            }
                        ).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(mm_test_req) as resp:
                        self.assertEqual(resp.status, 200)
                        self.assertEqual(resp.read(), fake_mp3)
                    self.assertEqual(captured[-1]["path"], "/mm/t2a_v2?GroupId=grp123")
                    self.assertEqual(captured[-1]["body"]["voice_setting"]["voice_id"], "audiobook_female_1")
                    self.assertEqual(captured[-1]["body"]["voice_setting"]["emotion"], "calm")

                    # 4. MiniMax 业务错误码（如 1008 余额不足）应返回清晰中文提示
                    mm_err_req = request.Request(
                        f"{base}/api/tts/test",
                        data=json.dumps(
                            {
                                "provider": "minimax",
                                "minimax_base_url": f"http://127.0.0.1:{stub_port}/mm/t2a_v2",
                                "minimax_api_key": "mm-secret-key-556677",
                                "text": "TRIGGER_MM_ERR",
                            }
                        ).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with self.assertRaises(error.HTTPError) as ctx:
                        request.urlopen(mm_err_req)
                    self.assertEqual(ctx.exception.code, 400)
                    err_body = json.loads(ctx.exception.read().decode("utf-8"))
                    self.assertIn("余额不足", err_body["error"])

                    # 5. 自定义 OpenAI 兼容接口（免密钥本机服务）+ 非法协议拦截
                    cu_test_req = request.Request(
                        f"{base}/api/tts/test",
                        data=json.dumps(
                            {
                                "provider": "openai_compat",
                                "custom_base_url": f"http://127.0.0.1:{stub_port}/custom/speech",
                                "custom_model": "cosy-local",
                                "custom_voice": "narrator",
                            }
                        ).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(cu_test_req) as resp:
                        self.assertEqual(resp.read(), fake_mp3)
                    self.assertEqual(captured[-1]["auth"], "")
                    self.assertEqual(captured[-1]["body"]["model"], "cosy-local")

                    bad_url_req = request.Request(
                        f"{base}/api/tts/test",
                        data=json.dumps(
                            {
                                "provider": "openai_compat",
                                "custom_base_url": "file:///etc/passwd",
                            }
                        ).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with self.assertRaises(error.HTTPError) as ctx2:
                        request.urlopen(bad_url_req)
                    self.assertEqual(ctx2.exception.code, 400)

                    # 6. 清除密钥生效且 /api/state 不泄露密钥
                    clr_req = request.Request(
                        f"{base}/api/config",
                        data=json.dumps({"clear_siliconflow_key": True, "provider": "edge"}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                        method="POST",
                    )
                    with request.urlopen(clr_req) as resp:
                        clr_res = json.loads(resp.read().decode("utf-8"))
                    self.assertFalse(clr_res["secret_status"]["siliconflow"]["has_key"])
                finally:
                    app_srv.shutdown()
                    app_srv.server_close()
        finally:
            stub_srv.shutdown()
            stub_srv.server_close()


class DuokanReadingFeaturesTests(unittest.TestCase):
    def test_search_bookmarks_highlights_notes_export_and_theme_config(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_str:
            tmp = Path(tmp_str)
            lib_dir = tmp / "library"
            out_dir = tmp / "output"
            cache_dir = tmp / ".tts_cache"
            cfg_path = tmp / "config.json"
            pron_path = tmp / "pronunciation.json"
            sec_path = tmp / "tts_secrets.json"

            handler_cls = server.make_handler(
                web_dir=server.WEB_DIR,
                library_dir=lib_dir,
                output_dir=out_dir,
                cache_dir=cache_dir,
                config_path=cfg_path,
                pron_path=pron_path,
                samples_dir=be.SAMPLES_DIR,
                secrets_path=sec_path,
            )
            srv = ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
            port = srv.server_address[1]
            threading.Thread(target=srv.serve_forever, daemon=True).start()
            base = f"http://127.0.0.1:{port}"

            try:
                # 1. 自动载入示例书并获取 book_id
                with request.urlopen(f"{base}/api/state") as resp:
                    st = json.loads(resp.read().decode("utf-8"))
                book_id = st["books"][0]["id"]

                # 2. 保存多看主题与排版配置
                cfg_req = request.Request(
                    f"{base}/api/config",
                    data=json.dumps(
                        {
                            "theme": "parchment",
                            "font_family": "serif",
                            "line_height": 2.2,
                            "para_gap": 22,
                            "page_width": 920,
                            "click_to_speak": False,
                            "auto_scroll_speed": 3,
                        }
                    ).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with request.urlopen(cfg_req) as resp:
                    cfg_res = json.loads(resp.read().decode("utf-8"))
                self.assertEqual(cfg_res["config"]["theme"], "parchment")
                self.assertEqual(cfg_res["config"]["font_family"], "serif")
                self.assertFalse(cfg_res["config"]["click_to_speak"])

                # 3. 章节接口返回全书字数与前置字数统计
                with request.urlopen(f"{base}/api/books/{book_id}/chapter/1") as resp:
                    ch1 = json.loads(resp.read().decode("utf-8"))
                self.assertGreater(ch1["chapter_chars"], 0)
                self.assertGreater(ch1["chars_before"], 0)
                self.assertGreater(ch1["book_total_chars"], ch1["chapter_chars"])

                # 4. 全书搜索“桃花”
                with request.urlopen(
                    f"{base}/api/books/{book_id}/search?q={be.urllib_parse.quote('桃花')}"
                ) as resp:
                    s_res = json.loads(resp.read().decode("utf-8"))
                self.assertGreaterEqual(s_res["total_matches"], 1)
                hit0 = s_res["results"][0]
                self.assertEqual(hit0["snippet"][hit0["match_start"] : hit0["match_start"] + hit0["match_len"]], "桃花")

                # 5. 书签添加 + 再次切换取消
                bm_req = request.Request(
                    f"{base}/api/books/{book_id}/bookmarks/toggle",
                    data=json.dumps({"chapter_index": 0, "para_index": 0}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with request.urlopen(bm_req) as resp:
                    bm1 = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(bm1["added"])
                self.assertEqual(len(bm1["notes"]["bookmarks"]), 1)

                # 6. 划词高亮 + 编辑想法 + 导出 Markdown 笔记
                hl_req = request.Request(
                    f"{base}/api/books/{book_id}/highlights/upsert",
                    data=json.dumps(
                        {
                            "chapter_index": 0,
                            "para_index": 0,
                            "start": 0,
                            "end": 10,
                            "color": "jade",
                            "note": "开篇入题极妙",
                        }
                    ).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with request.urlopen(hl_req) as resp:
                    hl_res = json.loads(resp.read().decode("utf-8"))
                hl_id = hl_res["highlight"]["id"]
                self.assertEqual(hl_res["highlight"]["color"], "jade")
                self.assertEqual(hl_res["highlight"]["note"], "开篇入题极妙")

                # 编辑已有划线颜色与想法
                hl_edit = request.Request(
                    f"{base}/api/books/{book_id}/highlights/upsert",
                    data=json.dumps(
                        {
                            "id": hl_id,
                            "chapter_index": 0,
                            "para_index": 0,
                            "start": 0,
                            "end": 10,
                            "color": "crimson",
                            "note": "修订批注",
                        }
                    ).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with request.urlopen(hl_edit) as resp:
                    hl_res2 = json.loads(resp.read().decode("utf-8"))
                self.assertEqual(hl_res2["highlight"]["color"], "crimson")
                self.assertEqual(hl_res2["highlight"]["note"], "修订批注")

                # 导出 Markdown 读书笔记
                with request.urlopen(f"{base}/api/books/{book_id}/notes/export") as resp:
                    md_text = resp.read().decode("utf-8")
                self.assertIn("修订批注", md_text)
                self.assertIn("## 书签", md_text)

                # 删除划线 & 取消书签
                hl_del = request.Request(
                    f"{base}/api/books/{book_id}/highlights/delete",
                    data=json.dumps({"id": hl_id}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with request.urlopen(hl_del) as resp:
                    del_res = json.loads(resp.read().decode("utf-8"))
                self.assertEqual(len(del_res["notes"]["highlights"]), 0)

                with request.urlopen(bm_req) as resp:
                    bm2 = json.loads(resp.read().decode("utf-8"))
                self.assertFalse(bm2["added"])
                self.assertEqual(len(bm2["notes"]["bookmarks"]), 0)
            finally:
                srv.shutdown()
                srv.server_close()


if __name__ == "__main__":
    unittest.main()
