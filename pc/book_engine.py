#!/usr/bin/env python3
"""极简免费听书台核心引擎：支持 .txt / .epub 智能分章、自然分句、Edge-TTS 边播边缓存、多音字纠音与批量 MP3/LRC 导出。"""

from __future__ import annotations

from array import array
import asyncio
import hashlib
from html.parser import HTMLParser
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tempfile
import threading
import time
from typing import Any, Callable
from urllib import error as urllib_error
from urllib import parse as urllib_parse
from urllib import request as urllib_request
import wave
import xml.etree.ElementTree as ET
import zipfile


PROJECT_DIR = Path(__file__).resolve().parent
LIBRARY_DIR = PROJECT_DIR / "library"
OUTPUT_DIR = PROJECT_DIR / "output"
CACHE_DIR = PROJECT_DIR / ".tts_cache"
CONFIG_PATH = PROJECT_DIR / "config.json"
SECRETS_PATH = PROJECT_DIR / "tts_secrets.json"
PRONUNCIATION_PATH = PROJECT_DIR / "pronunciation.json"
SAMPLES_DIR = PROJECT_DIR / "samples"

SAMPLE_RATE = 24000

TTS_PROVIDERS: list[dict[str, str]] = [
    {"id": "edge", "name": "微软免费", "badge": "免费", "desc": "零成本无需密钥，支持 10 款中文与方言音色"},
    {"id": "siliconflow", "name": "硅基流动", "badge": "在线", "desc": "内置 CosyVoice2 高清音色，新人通常有体验额度"},
    {"id": "minimax", "name": "MiniMax 海螺", "badge": "在线", "desc": "中文有声书情感天花板，支持多情绪与复刻音色"},
    {"id": "openai_compat", "name": "自定义接口", "badge": "通用", "desc": "兼容 OpenAI /v1/audio/speech，支持第三方或本地整合包"},
]

PROVIDER_VOICES: dict[str, list[dict[str, str]]] = {
    "edge": [
        {"id": "zh-CN-YunxiNeural", "label": "云希 · 温润叙事男声"},
        {"id": "zh-CN-YunjianNeural", "label": "云健 · 沉稳有声男声"},
        {"id": "zh-CN-YunyangNeural", "label": "云扬 · 清晰播音男声"},
        {"id": "zh-CN-XiaoxiaoNeural", "label": "晓晓 · 自然故事女声"},
        {"id": "zh-CN-XiaoyiNeural", "label": "晓伊 · 清雅轻柔女声"},
        {"id": "zh-CN-liaoning-XiaobeiNeural", "label": "晓北 · 爽朗东北女声"},
        {"id": "zh-CN-shaanxi-XiaoniNeural", "label": "晓妮 · 明朗陕西女声"},
        {"id": "zh-TW-HsiaoChenNeural", "label": "晓臻 · 柔和台腔女声"},
        {"id": "zh-TW-YunJheNeural", "label": "云哲 · 温和台腔男声"},
        {"id": "zh-HK-WanLungNeural", "label": "云龙 · 沉稳粤语男声"},
    ],
    "siliconflow": [
        {"id": "FunAudioLLM/CosyVoice2-0.5B:anna", "label": "Anna · 沉稳叙事女声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:bella", "label": "Bella · 温润知性女声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:claire", "label": "Claire · 温柔治愈女声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:diana", "label": "Diana · 明朗活力女声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:alex", "label": "Alex · 沉稳质感男声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:benjamin", "label": "Benjamin · 低沉叙事男声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:charles", "label": "Charles · 磁性播音男声"},
        {"id": "FunAudioLLM/CosyVoice2-0.5B:david", "label": "David · 清爽青年男声"},
    ],
    "minimax": [
        {"id": "audiobook_male_1", "label": "有声书男声 1 · 故事叙事"},
        {"id": "audiobook_male_2", "label": "有声书男声 2 · 沉稳讲书"},
        {"id": "audiobook_female_1", "label": "有声书女声 1 · 温润文学"},
        {"id": "audiobook_female_2", "label": "有声书女声 2 · 细腻叙事"},
        {"id": "presenter_male", "label": "男主播 · 清晰播音"},
        {"id": "presenter_female", "label": "女主播 · 专业播音"},
        {"id": "male-qn-jingying", "label": "精英青年 · 成熟磁性"},
        {"id": "male-qn-qingse", "label": "青涩青年 · 自然对话"},
        {"id": "female-yujie", "label": "知性御姐 · 大气温柔"},
        {"id": "female-chengshu", "label": "成熟女声 · 沉稳柔和"},
        {"id": "female-shaonv", "label": "清纯少女 · 轻快灵动"},
    ],
    "openai_compat": [
        {"id": "alloy", "label": "默认音色（可在音源弹窗自填）"},
    ],
}

MINIMAX_MODELS: list[dict[str, str]] = [
    {"id": "speech-2.8-hd", "label": "Speech 2.8 HD · 旗舰有声书"},
    {"id": "speech-2.8-turbo", "label": "Speech 2.8 Turbo · 极速省额度"},
    {"id": "speech-02-hd", "label": "Speech 02 HD · 经典高清"},
    {"id": "speech-02-turbo", "label": "Speech 02 Turbo · 经典极速"},
]

MINIMAX_EMOTIONS: list[dict[str, str]] = [
    {"id": "", "label": "自动情感（推荐）"},
    {"id": "calm", "label": "平静沉稳"},
    {"id": "fluent", "label": "流畅叙事"},
    {"id": "happy", "label": "轻快明朗"},
    {"id": "sad", "label": "低沉抒情"},
    {"id": "whisper", "label": "轻声气声"},
]

VALID_PROVIDERS = {p["id"] for p in TTS_PROVIDERS}
VALID_THEMES = {"obsidian", "oled", "paper", "sage", "parchment"}
VALID_FONTS = {"sans", "serif", "kaiti"}
VALID_HL_COLORS = {"gold", "jade", "crimson"}

DEFAULT_CONFIG: dict[str, Any] = {
    "provider": "edge",
    "voice": "zh-CN-YunxiNeural",
    "edge_voice": "zh-CN-YunxiNeural",
    "siliconflow_base_url": "https://api.siliconflow.cn/v1/audio/speech",
    "siliconflow_model": "FunAudioLLM/CosyVoice2-0.5B",
    "siliconflow_voice": "FunAudioLLM/CosyVoice2-0.5B:anna",
    "siliconflow_custom_voice": "",
    "minimax_base_url": "https://api.minimaxi.com/v1/t2a_v2",
    "minimax_model": "speech-2.8-hd",
    "minimax_voice": "audiobook_male_1",
    "minimax_custom_voice": "",
    "minimax_emotion": "",
    "minimax_group_id": "",
    "custom_base_url": "",
    "custom_model": "tts-1",
    "custom_voice": "alloy",
    "speed": 1.0,
    "volume": 1.0,
    "tts_batch_chars": 300,
    "font_size": 19,
    "theme": "obsidian",
    "font_family": "sans",
    "line_height": 1.9,
    "para_gap": 12,
    "page_width": 740,
    "click_to_speak": True,
    "auto_scroll_speed": 2,
    "export_lrc": True,
    "para_pause_sec": 0.42,
    "title_pause_sec": 0.85,
}

DEFAULT_SECRETS: dict[str, str] = {
    "siliconflow_api_key": "",
    "minimax_api_key": "",
    "custom_api_key": "",
}

CHAPTER_HEADING_RE = re.compile(
    r"^(?:"
    r"第\s*[零〇一二三四五六七八九十百千万两0-9]+\s*[章节回卷集部篇话](?:[\s　：:·\-—].*)?"
    r"|(?:序章|楔子|引子|前言|序言|内容简介|卷首语|后记|尾声|终章|完本感言|番外)(?:[\s　：:·\-—].*)?"
    r"|(?:Chapter|CHAPTER|Part|PART|Prologue|Epilogue)\s*[0-9IVXLC]+(?:[\s：:·\-—].*)?"
    r")$"
)
DECORATIVE_LINE_RE = re.compile(r"^[\s\-_=*~·•—─━═★☆◇◆■□▲△]+$")
SENTENCE_SPLIT_RE = re.compile(r"[^。！？；.!?;]+[。！？；.!?;]+[”’』」》）)\"]*|[^。！？；.!?;]+$")
INVALID_FILENAME_RE = re.compile(r'[<>:"/\\|?*]+')

_CACHE_KEY_LOCKS_GUARD = threading.Lock()
_CACHE_KEY_LOCKS: dict[str, threading.Lock] = {}


class BookToolError(Exception):
    """面向用户的清晰中文业务异常。"""


def configure_console_utf8() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except Exception:
                pass


def sanitize_filename(name: str, fallback: str = "audiobook") -> str:
    cleaned = INVALID_FILENAME_RE.sub("_", str(name or "").strip()).strip(". ")
    return cleaned[:64] if cleaned else fallback


def speed_to_edge_rate(speed: float) -> str:
    """将 0.7..2.0 倍速换算为 Edge-TTS 的百分比语速字符串（如 +20% / -10%）。"""
    clamped = max(0.7, min(2.0, float(speed)))
    pct = round((clamped - 1.0) * 100)
    return f"{pct:+d}%"


def _provider_voice_field(provider: str) -> str:
    return {
        "edge": "edge_voice",
        "siliconflow": "siliconflow_voice",
        "minimax": "minimax_voice",
        "openai_compat": "custom_voice",
    }.get(provider, "edge_voice")


def get_active_voice(config: dict[str, Any]) -> str:
    provider = str(config.get("provider") or "edge")
    if provider == "siliconflow":
        custom = str(config.get("siliconflow_custom_voice") or "").strip()
        if custom:
            return custom
        return str(config.get("siliconflow_voice") or DEFAULT_CONFIG["siliconflow_voice"]).strip()
    if provider == "minimax":
        custom = str(config.get("minimax_custom_voice") or "").strip()
        if custom:
            return custom
        return str(config.get("minimax_voice") or DEFAULT_CONFIG["minimax_voice"]).strip()
    if provider == "openai_compat":
        return str(config.get("custom_voice") or DEFAULT_CONFIG["custom_voice"]).strip()
    return str(config.get("edge_voice") or config.get("voice") or DEFAULT_CONFIG["edge_voice"]).strip()


def _validate_http_url(url: str, label: str) -> str:
    clean = str(url or "").strip()
    parsed = urllib_parse.urlparse(clean)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise BookToolError(f"{label}地址无效，必须以 http:// 或 https:// 开头。")
    return clean


def _apply_config_fields(cur: dict[str, Any], raw: dict[str, Any]) -> dict[str, Any]:
    if isinstance(raw.get("provider"), str) and raw["provider"].strip() in VALID_PROVIDERS:
        cur["provider"] = raw["provider"].strip()

    str_fields = (
        "edge_voice",
        "siliconflow_base_url",
        "siliconflow_model",
        "siliconflow_voice",
        "siliconflow_custom_voice",
        "minimax_base_url",
        "minimax_model",
        "minimax_voice",
        "minimax_custom_voice",
        "minimax_emotion",
        "minimax_group_id",
        "custom_base_url",
        "custom_model",
        "custom_voice",
    )
    for k in str_fields:
        if k in raw and isinstance(raw[k], str):
            val = raw[k].strip()
            # 必填默认项不允许被清空为空串，可选字段允许清空
            if val or k in (
                "siliconflow_custom_voice",
                "minimax_custom_voice",
                "minimax_emotion",
                "minimax_group_id",
                "custom_base_url",
            ):
                cur[k] = val

    # 兼容仅传 voice（例如底栏快捷切换音色或旧版 config.json）；
    # 若本次明确传了对应音源的专用字段（如 minimax_voice），则以专用字段为准。
    pf = _provider_voice_field(cur["provider"])
    if isinstance(raw.get("voice"), str) and raw["voice"].strip() and not (
        isinstance(raw.get(pf), str) and raw[pf].strip()
    ):
        v = raw["voice"].strip()
        cur[pf] = v
        cur["voice"] = v
    else:
        cur["voice"] = str(cur.get(pf) or DEFAULT_CONFIG["voice"])

    if "speed" in raw:
        cur["speed"] = round(max(0.7, min(2.0, float(raw["speed"]))), 2)
    if "volume" in raw:
        cur["volume"] = round(max(0.0, min(1.0, float(raw["volume"]))), 2)
    if "tts_batch_chars" in raw:
        bc = int(raw["tts_batch_chars"])
        cur["tts_batch_chars"] = 0 if bc <= 0 else max(120, min(800, bc))
    if "font_size" in raw:
        cur["font_size"] = max(14, min(30, int(raw["font_size"])))
    if isinstance(raw.get("theme"), str) and raw["theme"].strip() in VALID_THEMES:
        cur["theme"] = raw["theme"].strip()
    if isinstance(raw.get("font_family"), str) and raw["font_family"].strip() in VALID_FONTS:
        cur["font_family"] = raw["font_family"].strip()
    if "line_height" in raw:
        cur["line_height"] = round(max(1.4, min(2.5, float(raw["line_height"]))), 2)
    if "para_gap" in raw:
        cur["para_gap"] = max(4, min(32, int(raw["para_gap"])))
    if "page_width" in raw:
        cur["page_width"] = max(560, min(1040, int(raw["page_width"])))
    if "click_to_speak" in raw:
        cur["click_to_speak"] = bool(raw["click_to_speak"])
    if "auto_scroll_speed" in raw:
        cur["auto_scroll_speed"] = max(1, min(5, int(raw["auto_scroll_speed"])))
    if "export_lrc" in raw:
        cur["export_lrc"] = bool(raw["export_lrc"])
    if "para_pause_sec" in raw:
        cur["para_pause_sec"] = round(max(0.1, min(2.0, float(raw["para_pause_sec"]))), 2)
    if "title_pause_sec" in raw:
        cur["title_pause_sec"] = round(max(0.2, min(3.0, float(raw["title_pause_sec"]))), 2)
    return cur


def load_config(config_path: Path = CONFIG_PATH) -> dict[str, Any]:
    merged = dict(DEFAULT_CONFIG)
    if config_path.exists():
        try:
            raw = json.loads(config_path.read_text(encoding="utf-8-sig"))
            if isinstance(raw, dict):
                _apply_config_fields(merged, raw)
        except Exception:
            pass
    return merged


def save_config(patch: dict[str, Any], config_path: Path = CONFIG_PATH) -> dict[str, Any]:
    cur = load_config(config_path)
    _apply_config_fields(cur, patch)
    config_path.write_text(json.dumps(cur, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return cur


def _mask_secret(raw: str) -> str:
    clean = str(raw or "").strip()
    if not clean:
        return ""
    if len(clean) <= 8:
        return "••••"
    return f"{clean[:3]}••••{clean[-4:]}"


def load_secrets(secrets_path: Path = SECRETS_PATH) -> dict[str, str]:
    merged = dict(DEFAULT_SECRETS)
    if secrets_path.exists():
        try:
            raw = json.loads(secrets_path.read_text(encoding="utf-8-sig"))
            if isinstance(raw, dict):
                for k in DEFAULT_SECRETS:
                    if isinstance(raw.get(k), str):
                        merged[k] = raw[k].strip()
        except Exception:
            pass
    return merged


def save_secrets(patch: dict[str, Any], secrets_path: Path = SECRETS_PATH) -> dict[str, str]:
    cur = load_secrets(secrets_path)
    changed = False
    mapping = (
        ("siliconflow_api_key", "clear_siliconflow_key"),
        ("minimax_api_key", "clear_minimax_key"),
        ("custom_api_key", "clear_custom_key"),
    )
    for key_name, clear_flag in mapping:
        if patch.get(clear_flag):
            cur[key_name] = ""
            changed = True
        elif isinstance(patch.get(key_name), str) and patch[key_name].strip():
            cur[key_name] = patch[key_name].strip()
            changed = True
    if changed:
        secrets_path.write_text(json.dumps(cur, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return cur


def get_secret_status(secrets_path: Path = SECRETS_PATH) -> dict[str, dict[str, Any]]:
    sec = load_secrets(secrets_path)
    return {
        "siliconflow": {
            "has_key": bool(sec["siliconflow_api_key"]),
            "masked": _mask_secret(sec["siliconflow_api_key"]),
        },
        "minimax": {
            "has_key": bool(sec["minimax_api_key"]),
            "masked": _mask_secret(sec["minimax_api_key"]),
        },
        "openai_compat": {
            "has_key": bool(sec["custom_api_key"]),
            "masked": _mask_secret(sec["custom_api_key"]),
        },
    }


def load_pronunciation_map(pron_path: Path = PRONUNCIATION_PATH) -> dict[str, str]:
    if not pron_path.exists():
        return {}
    try:
        raw = json.loads(pron_path.read_text(encoding="utf-8-sig"))
    except Exception:
        return {}
    if not isinstance(raw, dict):
        return {}
    cleaned: dict[str, str] = {}
    for k, v in raw.items():
        if isinstance(k, str) and not k.startswith("_") and k.strip() and isinstance(v, str) and v.strip():
            cleaned[k.strip()] = v.strip()
    return cleaned


def save_pronunciation_map(rules: dict[str, Any], pron_path: Path = PRONUNCIATION_PATH) -> dict[str, str]:
    cleaned: dict[str, str] = {}
    for k, v in rules.items():
        ks = str(k).strip()
        vs = str(v).strip()
        if ks and not ks.startswith("_") and vs:
            cleaned[ks] = vs
    payload = {"_说明": "原词→同音读法（仅改朗读发音，不改电子书原字）", **cleaned}
    pron_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return cleaned


def apply_pronunciation_map(text: str, pron_map: dict[str, str] | None) -> str:
    if not pron_map:
        return text
    out = text
    for src, dst in sorted(pron_map.items(), key=lambda kv: len(kv[0]), reverse=True):
        if src in out:
            out = out.replace(src, dst)
    return out


def decode_text_bytes(raw_bytes: bytes) -> str:
    """自动探测 UTF-8 / UTF-8-BOM / GB18030 / GBK / UTF-16，解决中文网文 .txt 乱码。"""
    if raw_bytes.startswith((b"\xff\xfe", b"\xfe\xff")):
        try:
            return raw_bytes.decode("utf-16")
        except UnicodeDecodeError:
            pass
    for enc in ("utf-8-sig", "utf-8", "gb18030", "gbk"):
        try:
            return raw_bytes.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw_bytes.decode("utf-8", errors="replace")


def split_paragraph_for_narration(raw_para: str, max_chars: int = 160) -> list[str]:
    """把过长自然段按句号/问号/叹号自然拆成顺畅听书段（绝不按逗号切碎）。"""
    text = re.sub(r"\s+", " ", raw_para).strip()
    if not text or DECORATIVE_LINE_RE.match(text):
        return []
    if len(text) <= max_chars:
        return [text]

    sentences = [m.group(0).strip() for m in SENTENCE_SPLIT_RE.finditer(text) if m.group(0).strip()]
    if not sentences:
        return [text]

    chunks: list[str] = []
    buf = ""
    for sent in sentences:
        if not buf:
            buf = sent
        elif len(buf) + len(sent) <= max_chars:
            buf += sent
        else:
            chunks.append(buf)
            buf = sent
    if buf:
        chunks.append(buf)
    return chunks


def _looks_like_chapter_heading(line: str) -> bool:
    s = line.strip()
    if not s or len(s) > 48:
        return False
    if any(ch in s for ch in "。！？；"):
        return False
    return bool(CHAPTER_HEADING_RE.match(s))


def parse_txt_book(raw_bytes: bytes, fallback_title: str) -> dict[str, Any]:
    """将纯文本 .txt 拆分为章节列表（支持无章名长文按段落自动分页）。"""
    text = decode_text_bytes(raw_bytes).replace("\r\n", "\n").replace("\r", "\n")
    lines = text.split("\n")

    chapters: list[dict[str, Any]] = []
    cur_title = ""
    cur_paras: list[str] = []

    def flush_chapter() -> None:
        nonlocal cur_title, cur_paras
        if cur_paras:
            title_out = cur_title.strip() or (f"第 {len(chapters) + 1} 节" if chapters else "正文")
            chapters.append({"title": title_out, "paragraphs": cur_paras})
        cur_paras = []

    for raw_line in lines:
        s = raw_line.strip()
        if not s or DECORATIVE_LINE_RE.match(s):
            continue
        if _looks_like_chapter_heading(s):
            flush_chapter()
            cur_title = s
        else:
            cur_paras.extend(split_paragraph_for_narration(s))
    flush_chapter()

    if not chapters:
        raise BookToolError("这本书里没有读取到有效的正文内容，请检查文件是否为空。")

    # 若未识别到章节标题且单章字数很长，按每节约 2600 字自动切段，阅读与定位更流畅
    if len(chapters) == 1:
        only = chapters[0]
        total_len = sum(len(p) for p in only["paragraphs"])
        if total_len > 3600:
            rebuilt: list[dict[str, Any]] = []
            buf: list[str] = []
            buf_len = 0
            for p in only["paragraphs"]:
                buf.append(p)
                buf_len += len(p)
                if buf_len >= 2600:
                    rebuilt.append({"title": f"第 {len(rebuilt) + 1} 节", "paragraphs": buf})
                    buf = []
                    buf_len = 0
            if buf:
                rebuilt.append({"title": f"第 {len(rebuilt) + 1} 节", "paragraphs": buf})
            chapters = rebuilt

    for idx, ch in enumerate(chapters):
        ch["index"] = idx

    return {
        "title": fallback_title.strip() or "未命名书籍",
        "author": "",
        "format": "txt",
        "chapters": chapters,
    }


class _XhtmlTextExtractor(HTMLParser):
    BLOCK_TAGS = {"p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "section", "article"}
    HEADING_TAGS = {"h1", "h2", "h3"}
    SKIP_TAGS = {"script", "style", "head", "title"}

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.paragraphs: list[str] = []
        self.first_heading: str = ""
        self._buf: list[str] = []
        self._skip_depth = 0
        self._in_heading = False
        self._heading_buf: list[str] = []

    def _flush(self) -> None:
        text = "".join(self._buf).strip()
        self._buf = []
        if text:
            self.paragraphs.append(text)

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t in self.SKIP_TAGS:
            self._skip_depth += 1
            return
        if self._skip_depth > 0:
            return
        if t == "br":
            self._flush()
            return
        if t in self.BLOCK_TAGS:
            self._flush()
        if t in self.HEADING_TAGS and not self.first_heading:
            self._in_heading = True
            self._heading_buf = []

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t in self.SKIP_TAGS:
            self._skip_depth = max(0, self._skip_depth - 1)
            return
        if self._skip_depth > 0:
            return
        if t in self.HEADING_TAGS and self._in_heading:
            cand = re.sub(r"\s+", " ", "".join(self._heading_buf)).strip()
            if cand and not self.first_heading:
                self.first_heading = cand[:48]
            self._in_heading = False
            self._heading_buf = []
        if t in self.BLOCK_TAGS:
            self._flush()

    def handle_data(self, data: str) -> None:
        if self._skip_depth > 0:
            return
        self._buf.append(data)
        if self._in_heading:
            self._heading_buf.append(data)

    def finish(self) -> tuple[str, list[str]]:
        self._flush()
        return self.first_heading, self.paragraphs


def _xml_local_name(tag: str) -> str:
    return tag.split("}", 1)[-1] if "}" in tag else tag


def parse_epub_book(raw_bytes: bytes, fallback_title: str) -> dict[str, Any]:
    """纯标准库解析标准 .epub 电子书（读取 OPF 脊柱顺序与 NCX/NAV 目录标题）。"""
    import io

    try:
        zf = zipfile.ZipFile(io.BytesIO(raw_bytes))
    except zipfile.BadZipFile as exc:
        raise BookToolError("EPUB 文件已损坏或不是标准 EPUB 格式。") from exc

    with zf:
        names = set(zf.namelist())
        opf_path = ""
        if "META-INF/container.xml" in names:
            try:
                c_root = ET.fromstring(zf.read("META-INF/container.xml"))
                for elem in c_root.iter():
                    if _xml_local_name(elem.tag) == "rootfile" and elem.attrib.get("full-path"):
                        opf_path = elem.attrib["full-path"]
                        break
            except Exception:
                opf_path = ""
        if not opf_path:
            opf_candidates = [n for n in names if n.lower().endswith(".opf")]
            if not opf_candidates:
                raise BookToolError("找不到 EPUB 目录索引（.opf 文件），无法解析。")
            opf_path = opf_candidates[0]

        opf_dir = PurePosixPath(opf_path).parent
        try:
            opf_root = ET.fromstring(zf.read(opf_path))
        except Exception as exc:
            raise BookToolError(f"解析 EPUB 目录结构失败：{exc}") from exc

        book_title = fallback_title.strip() or "未命名书籍"
        book_author = ""
        manifest: dict[str, dict[str, str]] = {}
        spine_ids: list[str] = []

        for elem in opf_root.iter():
            lname = _xml_local_name(elem.tag)
            if lname == "title" and elem.text and elem.text.strip():
                book_title = elem.text.strip()
            elif lname == "creator" and elem.text and elem.text.strip() and not book_author:
                book_author = elem.text.strip()
            elif lname == "item":
                iid = elem.attrib.get("id", "")
                href = elem.attrib.get("href", "")
                if iid and href:
                    manifest[iid] = {
                        "href": href,
                        "media_type": elem.attrib.get("media-type", ""),
                        "properties": elem.attrib.get("properties", ""),
                    }
            elif lname == "itemref":
                idref = elem.attrib.get("idref", "")
                if idref:
                    spine_ids.append(idref)

        def resolve_zip_path(base_dir: PurePosixPath, rel_href: str) -> str:
            clean_href = rel_href.split("#", 1)[0]
            joined = (base_dir / clean_href).as_posix()
            parts: list[str] = []
            for p in joined.split("/"):
                if not p or p == ".":
                    continue
                if p == "..":
                    if parts:
                        parts.pop()
                else:
                    parts.append(p)
            return "/".join(parts)

        # 尽量从 toc.ncx 读取正式章节标题映射
        toc_titles: dict[str, str] = {}
        for info in manifest.values():
            if info["href"].lower().endswith(".ncx") or "ncx" in info["media_type"].lower():
                ncx_zip = resolve_zip_path(opf_dir, info["href"])
                if ncx_zip in names:
                    try:
                        ncx_root = ET.fromstring(zf.read(ncx_zip))
                        ncx_dir = PurePosixPath(ncx_zip).parent
                        for np in ncx_root.iter():
                            if _xml_local_name(np.tag) != "navPoint":
                                continue
                            label_txt = ""
                            src_href = ""
                            for ch in np:
                                cl = _xml_local_name(ch.tag)
                                if cl == "navLabel":
                                    for sub in ch.iter():
                                        if _xml_local_name(sub.tag) == "text" and sub.text:
                                            label_txt = sub.text.strip()
                                            break
                                elif cl == "content":
                                    src_href = ch.attrib.get("src", "")
                            if label_txt and src_href:
                                resolved = resolve_zip_path(ncx_dir, src_href)
                                toc_titles.setdefault(resolved, label_txt)
                    except Exception:
                        pass

        # 组装章节
        chapters: list[dict[str, Any]] = []
        target_files: list[str] = []
        for idref in spine_ids:
            info = manifest.get(idref)
            if not info:
                continue
            mt = info["media_type"].lower()
            href_low = info["href"].lower()
            if "html" in mt or href_low.endswith((".xhtml", ".html", ".htm")):
                zp = resolve_zip_path(opf_dir, info["href"])
                if zp in names and zp not in target_files:
                    target_files.append(zp)

        if not target_files:
            target_files = sorted(
                n for n in names if n.lower().endswith((".xhtml", ".html", ".htm"))
            )

        for zp in target_files:
            try:
                html_str = decode_text_bytes(zf.read(zp))
            except Exception:
                continue
            parser = _XhtmlTextExtractor()
            parser.feed(html_str)
            parser.close()
            heading, raw_paras = parser.finish()

            paras: list[str] = []
            for rp in raw_paras:
                paras.extend(split_paragraph_for_narration(rp))
            if not paras:
                continue

            ch_title = toc_titles.get(zp) or heading or f"第 {len(chapters) + 1} 章"
            # 如果第一段恰好和章节标题完全重复，避免朗读两遍标题
            if len(paras) > 1 and paras[0].strip() == ch_title.strip():
                paras = paras[1:]
            chapters.append({"index": len(chapters), "title": ch_title, "paragraphs": paras})

        if not chapters:
            raise BookToolError("未能从该 EPUB 文件中提取到正文文字（可能是扫描图片版 EPUB）。")

        return {
            "title": book_title,
            "author": book_author,
            "format": "epub",
            "chapters": chapters,
        }


def parse_book_bytes(filename: str, raw_bytes: bytes) -> dict[str, Any]:
    ext = Path(filename).suffix.lower()
    stem = Path(filename).stem
    if ext == ".epub":
        return parse_epub_book(raw_bytes, fallback_title=stem)
    if ext == ".txt":
        return parse_txt_book(raw_bytes, fallback_title=stem)
    raise BookToolError(f"暂不支持「{ext or '未知'}」格式，请导入 .txt 或 .epub 电子书。")


# ============ 本地书架与进度持久化 ============

def _books_index_path(library_dir: Path = LIBRARY_DIR) -> Path:
    return library_dir / "books.json"


def _book_data_path(book_id: str, library_dir: Path = LIBRARY_DIR) -> Path:
    safe_id = re.sub(r"[^a-zA-Z0-9_-]", "", book_id)
    if not safe_id:
        raise BookToolError("无效的书籍 ID。")
    return library_dir / f"{safe_id}.json"


def list_books(library_dir: Path = LIBRARY_DIR) -> list[dict[str, Any]]:
    idx_path = _books_index_path(library_dir)
    if not idx_path.exists():
        return []
    try:
        items = json.loads(idx_path.read_text(encoding="utf-8-sig"))
        if isinstance(items, list):
            return sorted(items, key=lambda b: float(b.get("last_played_at") or b.get("added_at") or 0), reverse=True)
    except Exception:
        pass
    return []


def _save_books_index(items: list[dict[str, Any]], library_dir: Path = LIBRARY_DIR) -> None:
    library_dir.mkdir(parents=True, exist_ok=True)
    _books_index_path(library_dir).write_text(
        json.dumps(items, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )


def import_book_to_library(
    filename: str,
    raw_bytes: bytes,
    library_dir: Path = LIBRARY_DIR,
) -> dict[str, Any]:
    parsed = parse_book_bytes(filename, raw_bytes)
    book_id = "b_" + hashlib.sha256(f"{filename}:{time.time_ns()}".encode("utf-8")).hexdigest()[:12]
    chapters = parsed["chapters"]
    char_count = sum(sum(len(p) for p in ch["paragraphs"]) for ch in chapters)
    now_ts = int(time.time())

    meta = {
        "id": book_id,
        "title": parsed["title"],
        "author": parsed.get("author", ""),
        "filename": Path(filename).name,
        "format": parsed["format"],
        "chapter_count": len(chapters),
        "char_count": char_count,
        "added_at": now_ts,
        "last_played_at": now_ts,
        "last_chapter": 0,
        "last_para": 0,
    }

    library_dir.mkdir(parents=True, exist_ok=True)
    _book_data_path(book_id, library_dir).write_text(
        json.dumps({"meta": meta, "chapters": chapters}, ensure_ascii=False),
        encoding="utf-8",
    )

    items = list_books(library_dir)
    items.insert(0, meta)
    _save_books_index(items, library_dir)
    return meta


def ensure_sample_book_seeded(
    library_dir: Path = LIBRARY_DIR,
    samples_dir: Path = SAMPLES_DIR,
) -> list[dict[str, Any]]:
    """首次打开且书架为空时，自动导入内置试听示例书，让用户打开就能直接点播放。"""
    existing = list_books(library_dir)
    if existing or _books_index_path(library_dir).exists():
        return existing
    sample_file = samples_dir / "古文三篇（试听示例）.txt"
    if sample_file.exists():
        import_book_to_library(sample_file.name, sample_file.read_bytes(), library_dir)
    return list_books(library_dir)


def load_book_data(book_id: str, library_dir: Path = LIBRARY_DIR) -> dict[str, Any]:
    path = _book_data_path(book_id, library_dir)
    if not path.exists():
        raise BookToolError("找不到该书籍，可能已被删除。")
    try:
        return json.loads(path.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        raise BookToolError(f"读取书籍数据失败：{exc}") from exc


def _book_notes_path(book_id: str, library_dir: Path = LIBRARY_DIR) -> Path:
    safe_id = re.sub(r"[^a-zA-Z0-9_-]", "", book_id)
    if not safe_id:
        raise BookToolError("无效的书籍 ID。")
    return library_dir / f"{safe_id}_notes.json"


def get_book_toc(book_id: str, library_dir: Path = LIBRARY_DIR) -> dict[str, Any]:
    data = load_book_data(book_id, library_dir)
    items = list_books(library_dir)
    meta = next((b for b in items if b["id"] == book_id), data.get("meta") or {})
    toc = [
        {
            "index": ch["index"],
            "title": ch["title"],
            "para_count": len(ch["paragraphs"]),
            "char_count": sum(len(p) for p in ch["paragraphs"]),
        }
        for ch in data.get("chapters", [])
    ]
    return {"meta": meta, "chapters": toc, "notes": load_book_notes(book_id, library_dir)}


def get_book_chapter(book_id: str, chapter_index: int, library_dir: Path = LIBRARY_DIR) -> dict[str, Any]:
    data = load_book_data(book_id, library_dir)
    chapters = data.get("chapters", [])
    if chapter_index < 0 or chapter_index >= len(chapters):
        raise BookToolError(f"章节编号越界（共 {len(chapters)} 章）。")
    ch = chapters[chapter_index]
    ch_lengths = [sum(len(p) for p in c["paragraphs"]) for c in chapters]
    chars_before = sum(ch_lengths[:chapter_index])
    chapter_chars = ch_lengths[chapter_index]
    book_total_chars = sum(ch_lengths)
    return {
        "book_id": book_id,
        "index": ch["index"],
        "title": ch["title"],
        "paragraphs": ch["paragraphs"],
        "total_chapters": len(chapters),
        "chapter_chars": chapter_chars,
        "chars_before": chars_before,
        "book_total_chars": book_total_chars,
    }


def search_book(
    book_id: str,
    query: str,
    limit: int = 80,
    library_dir: Path = LIBRARY_DIR,
) -> dict[str, Any]:
    """在整本书中极速全文搜索关键词，返回命中章节、段落号与上下文摘要。"""
    q = str(query or "").strip()
    if not q:
        return {"query": "", "total_matches": 0, "truncated": False, "results": []}
    cap = max(1, min(200, int(limit)))
    q_low = q.lower()
    data = load_book_data(book_id, library_dir)
    results: list[dict[str, Any]] = []
    total_matches = 0

    for ch in data.get("chapters", []):
        ch_idx = int(ch["index"])
        ch_title = str(ch["title"])
        for p_idx, para in enumerate(ch.get("paragraphs", [])):
            pos = para.lower().find(q_low)
            if pos == -1:
                continue
            total_matches += 1
            if len(results) < cap:
                win_start = max(0, pos - 22)
                win_end = min(len(para), pos + len(q) + 34)
                prefix = "…" if win_start > 0 else ""
                suffix = "…" if win_end < len(para) else ""
                snippet = prefix + para[win_start:win_end] + suffix
                match_start = len(prefix) + (pos - win_start)
                results.append(
                    {
                        "chapter_index": ch_idx,
                        "chapter_title": ch_title,
                        "para_index": p_idx,
                        "snippet": snippet,
                        "match_start": match_start,
                        "match_len": len(q),
                    }
                )

    return {
        "query": q,
        "total_matches": total_matches,
        "truncated": total_matches > len(results),
        "results": results,
    }


def load_book_notes(book_id: str, library_dir: Path = LIBRARY_DIR) -> dict[str, list[dict[str, Any]]]:
    path = _book_notes_path(book_id, library_dir)
    if not path.exists():
        return {"bookmarks": [], "highlights": []}
    try:
        raw = json.loads(path.read_text(encoding="utf-8-sig"))
        if isinstance(raw, dict):
            bms = raw.get("bookmarks") if isinstance(raw.get("bookmarks"), list) else []
            hls = raw.get("highlights") if isinstance(raw.get("highlights"), list) else []
            return {"bookmarks": bms, "highlights": hls}
    except Exception:
        pass
    return {"bookmarks": [], "highlights": []}


def _save_book_notes(book_id: str, notes: dict[str, list[dict[str, Any]]], library_dir: Path = LIBRARY_DIR) -> None:
    library_dir.mkdir(parents=True, exist_ok=True)
    _book_notes_path(book_id, library_dir).write_text(
        json.dumps(notes, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )


def toggle_bookmark(
    book_id: str,
    chapter_index: int,
    para_index: int,
    library_dir: Path = LIBRARY_DIR,
) -> dict[str, Any]:
    ch = get_book_chapter(book_id, int(chapter_index), library_dir)
    paras = ch["paragraphs"]
    p_idx = max(0, min(int(para_index), max(0, len(paras) - 1)))
    notes = load_book_notes(book_id, library_dir)
    bms = notes["bookmarks"]

    existing = [b for b in bms if int(b.get("chapter_index", -1)) == ch["index"] and int(b.get("para_index", -1)) == p_idx]
    if existing:
        notes["bookmarks"] = [
            b for b in bms if not (int(b.get("chapter_index", -1)) == ch["index"] and int(b.get("para_index", -1)) == p_idx)
        ]
        _save_book_notes(book_id, notes, library_dir)
        return {"added": False, "notes": notes}

    raw_excerpt = paras[p_idx] if paras else ch["title"]
    excerpt = raw_excerpt[:46] + ("…" if len(raw_excerpt) > 46 else "")
    bm_id = "bm_" + hashlib.sha256(f"{book_id}:{ch['index']}:{p_idx}:{time.time_ns()}".encode("utf-8")).hexdigest()[:10]
    bms.insert(
        0,
        {
            "id": bm_id,
            "chapter_index": ch["index"],
            "chapter_title": ch["title"],
            "para_index": p_idx,
            "excerpt": excerpt,
            "created_at": int(time.time()),
        },
    )
    _save_book_notes(book_id, notes, library_dir)
    return {"added": True, "notes": notes}


def delete_bookmark(book_id: str, bookmark_id: str, library_dir: Path = LIBRARY_DIR) -> dict[str, list[dict[str, Any]]]:
    notes = load_book_notes(book_id, library_dir)
    notes["bookmarks"] = [b for b in notes["bookmarks"] if b.get("id") != bookmark_id]
    _save_book_notes(book_id, notes, library_dir)
    return notes


def upsert_highlight(
    book_id: str,
    chapter_index: int,
    para_index: int,
    start: int,
    end: int,
    color: str = "gold",
    note: str = "",
    highlight_id: str | None = None,
    library_dir: Path = LIBRARY_DIR,
) -> dict[str, Any]:
    safe_color = color if color in VALID_HL_COLORS else "gold"
    safe_note = str(note or "").strip()[:1000]
    notes = load_book_notes(book_id, library_dir)
    hls = notes["highlights"]
    now_ts = int(time.time())

    if highlight_id:
        for h in hls:
            if h.get("id") == highlight_id:
                h["color"] = safe_color
                h["note"] = safe_note
                h["updated_at"] = now_ts
                _save_book_notes(book_id, notes, library_dir)
                return {"highlight": h, "notes": notes}
        raise BookToolError("找不到要修改的划线笔记。")

    ch = get_book_chapter(book_id, int(chapter_index), library_dir)
    paras = ch["paragraphs"]
    p_idx = int(para_index)
    if p_idx < 0 or p_idx >= len(paras):
        raise BookToolError("段落编号无效，无法添加划线。")
    para_text = paras[p_idx]
    s = max(0, min(int(start), len(para_text)))
    e = max(0, min(int(end), len(para_text)))
    if e <= s:
        raise BookToolError("请先在正文中选中一段文字后再划线。")
    quote = para_text[s:e]

    # 如果与同段旧划线重叠，先移除被重叠的旧划线再写入新划线，避免渲染错乱
    filtered: list[dict[str, Any]] = []
    for h in hls:
        if int(h.get("chapter_index", -1)) == ch["index"] and int(h.get("para_index", -1)) == p_idx:
            hs = int(h.get("start", 0))
            he = int(h.get("end", 0))
            if not (he <= s or hs >= e):
                continue
        filtered.append(h)

    hl_id = "hl_" + hashlib.sha256(f"{book_id}:{ch['index']}:{p_idx}:{s}:{e}:{time.time_ns()}".encode("utf-8")).hexdigest()[:10]
    item = {
        "id": hl_id,
        "chapter_index": ch["index"],
        "chapter_title": ch["title"],
        "para_index": p_idx,
        "start": s,
        "end": e,
        "quote": quote,
        "color": safe_color,
        "note": safe_note,
        "created_at": now_ts,
        "updated_at": now_ts,
    }
    filtered.insert(0, item)
    notes["highlights"] = filtered
    _save_book_notes(book_id, notes, library_dir)
    return {"highlight": item, "notes": notes}


def delete_highlight(book_id: str, highlight_id: str, library_dir: Path = LIBRARY_DIR) -> dict[str, list[dict[str, Any]]]:
    notes = load_book_notes(book_id, library_dir)
    notes["highlights"] = [h for h in notes["highlights"] if h.get("id") != highlight_id]
    _save_book_notes(book_id, notes, library_dir)
    return notes


def export_book_notes_markdown(book_id: str, library_dir: Path = LIBRARY_DIR) -> tuple[str, str]:
    data = load_book_data(book_id, library_dir)
    meta = data.get("meta") or {}
    title = str(meta.get("title") or "未命名书籍")
    notes = load_book_notes(book_id, library_dir)
    bms = sorted(notes["bookmarks"], key=lambda x: (int(x.get("chapter_index", 0)), int(x.get("para_index", 0))))
    hls = sorted(notes["highlights"], key=lambda x: (int(x.get("chapter_index", 0)), int(x.get("para_index", 0)), int(x.get("start", 0))))

    lines: list[str] = [f"# 《{title}》读书笔记与书签", ""]
    lines.append(f"共 {len(hls)} 条划线笔记 · {len(bms)} 个书签")
    lines.append("")

    if hls:
        lines.append("## 划线与想法")
        lines.append("")
        cur_ch = None
        for h in hls:
            ch_title = h.get("chapter_title") or f"第 {int(h.get('chapter_index', 0)) + 1} 章"
            if ch_title != cur_ch:
                lines.append(f"### {ch_title}")
                lines.append("")
                cur_ch = ch_title
            lines.append(f"> {h.get('quote', '')}")
            if h.get("note"):
                lines.append(f"")
                lines.append(f"**想法**：{h['note']}")
            lines.append("")

    if bms:
        lines.append("## 书签")
        lines.append("")
        for b in bms:
            ch_title = b.get("chapter_title") or f"第 {int(b.get('chapter_index', 0)) + 1} 章"
            lines.append(f"- **{ch_title}**（第 {int(b.get('para_index', 0)) + 1} 段）：{b.get('excerpt', '')}")
        lines.append("")

    filename = f"{sanitize_filename(title, fallback='book')}_读书笔记.md"
    return filename, "\n".join(lines)


def save_book_progress(
    book_id: str,
    chapter_index: int,
    para_index: int,
    library_dir: Path = LIBRARY_DIR,
) -> dict[str, Any]:
    items = list_books(library_dir)
    updated: dict[str, Any] | None = None
    for b in items:
        if b["id"] == book_id:
            b["last_chapter"] = max(0, int(chapter_index))
            b["last_para"] = max(0, int(para_index))
            b["last_played_at"] = int(time.time())
            updated = b
            break
    if updated is None:
        raise BookToolError("找不到要更新进度的书籍。")
    _save_books_index(items, library_dir)
    return updated


def delete_book(book_id: str, library_dir: Path = LIBRARY_DIR) -> list[dict[str, Any]]:
    items = [b for b in list_books(library_dir) if b["id"] != book_id]
    _save_books_index(items, library_dir)
    for path in (_book_data_path(book_id, library_dir), _book_notes_path(book_id, library_dir)):
        if path.exists():
            path.unlink()
    return items


# ============ Edge-TTS 单段合成 + 并发安全磁盘缓存 ============

def _get_key_lock(key: str) -> threading.Lock:
    with _CACHE_KEY_LOCKS_GUARD:
        lock = _CACHE_KEY_LOCKS.get(key)
        if lock is None:
            lock = threading.Lock()
            _CACHE_KEY_LOCKS[key] = lock
        return lock


def compute_tts_cache_key(
    spoken_text: str,
    voice: str,
    speed: float,
    provider: str = "edge",
    model: str = "",
    emotion: str = "",
    endpoint: str = "",
) -> str:
    if provider == "edge":
        payload: dict[str, Any] = {
            "v": 1,
            "voice": voice,
            "rate": speed_to_edge_rate(speed),
            "text": spoken_text,
        }
    else:
        payload = {
            "v": 2,
            "provider": provider,
            "endpoint": endpoint,
            "model": model,
            "voice": voice,
            "speed": round(float(speed), 2),
            "emotion": emotion,
            "text": spoken_text,
        }
    return hashlib.sha256(
        json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")
    ).hexdigest()[:24]


def get_tts_cache_stats(cache_dir: Path = CACHE_DIR) -> dict[str, int]:
    if not cache_dir.exists() or not cache_dir.is_dir():
        return {"count": 0, "bytes": 0}
    count = 0
    total_bytes = 0
    for p in cache_dir.iterdir():
        if p.is_file() and p.suffix.lower() == ".mp3":
            count += 1
            total_bytes += p.stat().st_size
    return {"count": count, "bytes": total_bytes}


def clear_tts_cache(cache_dir: Path = CACHE_DIR) -> dict[str, int]:
    deleted = 0
    if cache_dir.exists() and cache_dir.is_dir():
        for p in cache_dir.iterdir():
            if p.is_file() and p.suffix.lower() == ".mp3":
                try:
                    p.unlink()
                    deleted += 1
                except OSError:
                    pass
    return {"deleted": deleted, "count": 0, "bytes": 0}


async def _edge_tts_to_file(text: str, voice: str, rate: str, out_mp3: Path, retries: int = 2) -> None:
    try:
        import edge_tts
    except ImportError as exc:
        raise BookToolError(
            "缺少语音插件 edge-tts。请通过「启动听书台.bat」运行，确认 poem-recite-tool\\.venv 完好。"
        ) from exc

    last_err: Exception | None = None
    for attempt in range(retries + 1):
        try:
            comm = edge_tts.Communicate(text=text, voice=voice, rate=rate)
            await comm.save(str(out_mp3))
            if out_mp3.exists() and out_mp3.stat().st_size > 0:
                return
            last_err = RuntimeError("语音接口返回了空音频")
        except Exception as exc:
            last_err = exc
            if attempt < retries:
                await asyncio.sleep(0.8 * (attempt + 1))

    raise BookToolError(f"微软免费语音合成失败（网络波动或暂时限流）：{last_err}")


def _http_post_json(
    url: str,
    headers: dict[str, str],
    payload: dict[str, Any],
    provider_label: str,
    timeout: float = 45.0,
) -> tuple[str, bytes]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib_request.Request(
        url,
        data=data,
        headers={
            "Content-Type": "application/json",
            "User-Agent": "AudiobookTool/1.0",
            **headers,
        },
        method="POST",
    )
    try:
        with urllib_request.urlopen(req, timeout=timeout) as resp:
            ctype = str(resp.headers.get("Content-Type") or "")
            return ctype, resp.read()
    except urllib_error.HTTPError as exc:
        err_raw = ""
        try:
            err_raw = exc.read().decode("utf-8", errors="replace").strip()
        except Exception:
            pass
        detail = err_raw[:220]
        try:
            parsed = json.loads(err_raw)
            if isinstance(parsed, dict):
                err_obj = parsed.get("error")
                base_obj = parsed.get("base_resp")
                msg = (
                    parsed.get("message")
                    or (err_obj.get("message") if isinstance(err_obj, dict) else err_obj)
                    or (base_obj.get("status_msg") if isinstance(base_obj, dict) else None)
                )
                if isinstance(msg, str) and msg.strip():
                    detail = msg.strip()[:220]
        except Exception:
            pass
        hint = ""
        if exc.code == 401:
            hint = "（请检查 API Key 是否填对或已失效）"
        elif exc.code in (402, 403):
            hint = "（可能是账号余额不足或当前 Key 无权调用该模型）"
        elif exc.code == 429:
            hint = "（请求太快触发限流，请稍后再试）"
        raise BookToolError(f"{provider_label}请求失败（HTTP {exc.code}）{hint}：{detail or exc.reason}") from exc
    except urllib_error.URLError as exc:
        raise BookToolError(f"无法连接 {provider_label}（请检查网络或接口地址）：{exc.reason}") from exc
    except TimeoutError as exc:
        raise BookToolError(f"连接 {provider_label} 超时，请稍后再试。") from exc


def _resolve_siliconflow_voice(model: str, selected_voice: str, custom_voice: str) -> str:
    if custom_voice.strip():
        return custom_voice.strip()
    v = selected_voice.strip() or DEFAULT_CONFIG["siliconflow_voice"]
    if v.startswith("speech:"):
        return v
    if ":" in v:
        prefix, short = v.split(":", 1)
        if prefix == DEFAULT_CONFIG["siliconflow_model"] and model and model != prefix:
            return f"{model}:{short}"
        return v
    return f"{model}:{v}" if model else v


def _siliconflow_tts_bytes(
    spoken: str,
    cfg: dict[str, Any],
    api_key: str,
    voice: str,
    speed: float,
) -> bytes:
    if not api_key.strip():
        raise BookToolError("请先点顶栏「音源 ▾」填入硅基流动 API Key，或切回「微软免费」继续听书。")
    url = _validate_http_url(str(cfg.get("siliconflow_base_url") or DEFAULT_CONFIG["siliconflow_base_url"]), "硅基流动接口")
    model = str(cfg.get("siliconflow_model") or DEFAULT_CONFIG["siliconflow_model"]).strip()
    custom_v = str(cfg.get("siliconflow_custom_voice") or "").strip()
    eff_voice = _resolve_siliconflow_voice(model, voice, custom_v)
    clamped_speed = round(max(0.25, min(4.0, float(speed))), 2)

    ctype, raw = _http_post_json(
        url,
        headers={"Authorization": f"Bearer {api_key.strip()}"},
        payload={
            "model": model,
            "input": spoken,
            "voice": eff_voice,
            "response_format": "mp3",
            "sample_rate": 32000,
            "stream": False,
            "speed": clamped_speed,
        },
        provider_label="硅基流动语音",
    )
    if "application/json" in ctype.lower() or raw[:1] == b"{":
        msg = raw.decode("utf-8", errors="replace")[:220]
        raise BookToolError(f"硅基流动语音返回了错误信息：{msg}")
    if len(raw) < 128:
        raise BookToolError("硅基流动语音返回了空音频，请检查音色或模型名称。")
    return raw


def _minimax_tts_bytes(
    spoken: str,
    cfg: dict[str, Any],
    api_key: str,
    voice: str,
    speed: float,
) -> bytes:
    if not api_key.strip():
        raise BookToolError("请先点顶栏「音源 ▾」填入 MiniMax API Key，或切回「微软免费」继续听书。")
    base_url = _validate_http_url(str(cfg.get("minimax_base_url") or DEFAULT_CONFIG["minimax_base_url"]), "MiniMax 接口")
    group_id = str(cfg.get("minimax_group_id") or "").strip()
    url = base_url
    if group_id and "GroupId=" not in base_url:
        sep = "&" if "?" in base_url else "?"
        url = f"{base_url}{sep}GroupId={urllib_parse.quote(group_id)}"

    model = str(cfg.get("minimax_model") or DEFAULT_CONFIG["minimax_model"]).strip()
    custom_v = str(cfg.get("minimax_custom_voice") or "").strip()
    eff_voice = custom_v or voice.strip() or DEFAULT_CONFIG["minimax_voice"]
    emotion = str(cfg.get("minimax_emotion") or "").strip()
    clamped_speed = round(max(0.5, min(2.0, float(speed))), 2)

    voice_setting: dict[str, Any] = {
        "voice_id": eff_voice,
        "speed": clamped_speed,
        "vol": 1.0,
        "pitch": 0,
    }
    if emotion:
        voice_setting["emotion"] = emotion

    payload: dict[str, Any] = {
        "model": model,
        "text": spoken,
        "stream": False,
        "output_format": "hex",
        "voice_setting": voice_setting,
        "audio_setting": {
            "sample_rate": 32000,
            "bitrate": 128000,
            "format": "mp3",
            "channel": 1,
        },
    }

    _, raw = _http_post_json(
        url,
        headers={"Authorization": f"Bearer {api_key.strip()}"},
        payload=payload,
        provider_label="MiniMax 海螺语音",
    )
    try:
        resp_json = json.loads(raw.decode("utf-8"))
    except Exception as exc:
        raise BookToolError("MiniMax 接口返回格式异常（非 JSON）。") from exc

    base_resp = resp_json.get("base_resp") if isinstance(resp_json, dict) else None
    if isinstance(base_resp, dict):
        code = int(base_resp.get("status_code") or 0)
        if code != 0:
            msg = str(base_resp.get("status_msg") or "未知错误")
            hint = ""
            if code in (1004, 2049):
                hint = "（请检查 API Key 或 GroupId 是否正确）"
            elif code == 1008:
                hint = "（账号余额不足，请检查 MiniMax 控制台余额）"
            raise BookToolError(f"MiniMax 合成失败（错误码 {code}）{hint}：{msg}")

    data_obj = resp_json.get("data") if isinstance(resp_json, dict) else None
    audio_field = str(data_obj.get("audio") or "").strip() if isinstance(data_obj, dict) else ""
    if not audio_field:
        raise BookToolError("MiniMax 返回成功但未包含音频数据。")

    if audio_field.startswith(("http://", "https://")):
        try:
            with urllib_request.urlopen(audio_field, timeout=30.0) as dl:
                audio_bytes = dl.read()
        except Exception as exc:
            raise BookToolError(f"下载 MiniMax 音频链接失败：{exc}") from exc
    else:
        try:
            audio_bytes = bytes.fromhex(audio_field)
        except ValueError as exc:
            raise BookToolError("解析 MiniMax 音频数据失败（非有效 hex 音频）。") from exc

    if len(audio_bytes) < 128:
        raise BookToolError("MiniMax 返回的音频内容为空。")
    return audio_bytes


def _openai_compat_tts_bytes(
    spoken: str,
    cfg: dict[str, Any],
    api_key: str,
    voice: str,
    speed: float,
) -> bytes:
    url = _validate_http_url(str(cfg.get("custom_base_url") or ""), "自定义语音接口")
    model = str(cfg.get("custom_model") or DEFAULT_CONFIG["custom_model"]).strip()
    eff_voice = voice.strip() or str(cfg.get("custom_voice") or DEFAULT_CONFIG["custom_voice"]).strip()
    clamped_speed = round(max(0.25, min(4.0, float(speed))), 2)
    headers: dict[str, str] = {}
    if api_key.strip():
        headers["Authorization"] = f"Bearer {api_key.strip()}"

    ctype, raw = _http_post_json(
        url,
        headers=headers,
        payload={
            "model": model,
            "input": spoken,
            "voice": eff_voice,
            "response_format": "mp3",
            "speed": clamped_speed,
        },
        provider_label="自定义语音接口",
    )
    if "application/json" in ctype.lower() or raw[:1] == b"{":
        msg = raw.decode("utf-8", errors="replace")[:220]
        raise BookToolError(f"自定义语音接口返回了错误信息：{msg}")
    if len(raw) < 128:
        raise BookToolError("自定义语音接口返回了空音频。")
    return raw


def _resolve_tts_routing(
    voice: str,
    config: dict[str, Any] | None,
) -> tuple[str, str, str, str, str]:
    """返回 (provider, model, effective_voice, emotion, endpoint)。"""
    cfg = config or DEFAULT_CONFIG
    provider = str(cfg.get("provider") or "edge")
    if provider not in VALID_PROVIDERS:
        provider = "edge"

    if provider == "siliconflow":
        model = str(cfg.get("siliconflow_model") or DEFAULT_CONFIG["siliconflow_model"]).strip()
        custom_v = str(cfg.get("siliconflow_custom_voice") or "").strip()
        eff_voice = _resolve_siliconflow_voice(
            model,
            voice or str(cfg.get("siliconflow_voice") or DEFAULT_CONFIG["siliconflow_voice"]),
            custom_v,
        )
        endpoint = str(cfg.get("siliconflow_base_url") or DEFAULT_CONFIG["siliconflow_base_url"]).strip()
        return provider, model, eff_voice, "", endpoint

    if provider == "minimax":
        model = str(cfg.get("minimax_model") or DEFAULT_CONFIG["minimax_model"]).strip()
        custom_v = str(cfg.get("minimax_custom_voice") or "").strip()
        eff_voice = custom_v or (voice or str(cfg.get("minimax_voice") or DEFAULT_CONFIG["minimax_voice"])).strip()
        emotion = str(cfg.get("minimax_emotion") or "").strip()
        endpoint = str(cfg.get("minimax_base_url") or DEFAULT_CONFIG["minimax_base_url"]).strip()
        return provider, model, eff_voice, emotion, endpoint

    if provider == "openai_compat":
        model = str(cfg.get("custom_model") or DEFAULT_CONFIG["custom_model"]).strip()
        eff_voice = (voice or str(cfg.get("custom_voice") or DEFAULT_CONFIG["custom_voice"])).strip()
        endpoint = str(cfg.get("custom_base_url") or "").strip()
        return provider, model, eff_voice, "", endpoint

    eff_voice = (voice or str(cfg.get("edge_voice") or cfg.get("voice") or DEFAULT_CONFIG["edge_voice"])).strip()
    return "edge", "", eff_voice, "", ""


def synthesize_text_cached(
    raw_text: str,
    voice: str,
    speed: float,
    pron_map: dict[str, str] | None = None,
    cache_dir: Path = CACHE_DIR,
    force_refresh: bool = False,
    config: dict[str, Any] | None = None,
    secrets: dict[str, str] | None = None,
) -> tuple[bytes, bool]:
    """合成单段朗读 MP3 并自动读写本地缓存，支持微软免费/硅基流动/MiniMax/自定义接口。"""
    spoken = apply_pronunciation_map(raw_text.strip(), pron_map)
    if not spoken:
        raise BookToolError("该段落没有可朗读的文字。")

    cfg = config if config is not None else dict(DEFAULT_CONFIG)
    sec = secrets if secrets is not None else dict(DEFAULT_SECRETS)
    provider, model, eff_voice, emotion, endpoint = _resolve_tts_routing(voice, cfg)

    key = compute_tts_cache_key(
        spoken_text=spoken,
        voice=eff_voice,
        speed=speed,
        provider=provider,
        model=model,
        emotion=emotion,
        endpoint=endpoint,
    )
    cache_path = cache_dir / f"{key}.mp3"

    lock = _get_key_lock(key)
    with lock:
        if (not force_refresh) and cache_path.exists() and cache_path.stat().st_size > 0:
            return cache_path.read_bytes(), True

        cache_dir.mkdir(parents=True, exist_ok=True)
        tmp_path = cache_dir / f"{key}.tmp.{threading.get_ident()}.mp3"
        try:
            if provider == "edge":
                asyncio.run(_edge_tts_to_file(spoken, eff_voice, speed_to_edge_rate(speed), tmp_path))
            elif provider == "siliconflow":
                audio_bytes = _siliconflow_tts_bytes(
                    spoken, cfg, sec.get("siliconflow_api_key", ""), eff_voice, speed
                )
                tmp_path.write_bytes(audio_bytes)
            elif provider == "minimax":
                audio_bytes = _minimax_tts_bytes(
                    spoken, cfg, sec.get("minimax_api_key", ""), eff_voice, speed
                )
                tmp_path.write_bytes(audio_bytes)
            elif provider == "openai_compat":
                audio_bytes = _openai_compat_tts_bytes(
                    spoken, cfg, sec.get("custom_api_key", ""), eff_voice, speed
                )
                tmp_path.write_bytes(audio_bytes)
            else:
                raise BookToolError(f"暂不支持的语音音源：{provider}")
            os.replace(tmp_path, cache_path)
            return cache_path.read_bytes(), False
        finally:
            if tmp_path.exists():
                try:
                    tmp_path.unlink()
                except OSError:
                    pass


def synthesize_provider_test_audio(
    draft_config: dict[str, Any],
    draft_secrets: dict[str, str],
    sample_text: str = "清风徐来，水波不兴。当前音源连接成功，可以开始听书啦。",
) -> bytes:
    """不写入本地缓存，直接测试所选音源配置和 API Key 是否可用。"""
    cfg = dict(DEFAULT_CONFIG)
    _apply_config_fields(cfg, draft_config)
    provider = cfg["provider"]
    voice = get_active_voice(cfg)
    speed = float(cfg.get("speed", 1.0))

    if provider == "edge":
        with tempfile.TemporaryDirectory(prefix="audiobook_test_") as td:
            out_mp3 = Path(td) / "test.mp3"
            asyncio.run(_edge_tts_to_file(sample_text, voice, speed_to_edge_rate(speed), out_mp3))
            return out_mp3.read_bytes()
    if provider == "siliconflow":
        return _siliconflow_tts_bytes(
            sample_text, cfg, draft_secrets.get("siliconflow_api_key", ""), voice, speed
        )
    if provider == "minimax":
        return _minimax_tts_bytes(
            sample_text, cfg, draft_secrets.get("minimax_api_key", ""), voice, speed
        )
    if provider == "openai_compat":
        return _openai_compat_tts_bytes(
            sample_text, cfg, draft_secrets.get("custom_api_key", ""), voice, speed
        )
    raise BookToolError(f"暂不支持的语音音源：{provider}")


# ============ 单章 / 批量导出 MP3 + .lrc 同步歌词（放手机听） ============

def _get_ffmpeg_exe() -> str:
    try:
        import imageio_ffmpeg
    except ImportError as exc:
        raise BookToolError("缺少音视频处理插件 imageio-ffmpeg，无法合并导出 MP3。") from exc
    return imageio_ffmpeg.get_ffmpeg_exe()


def _run_ffmpeg(ffmpeg_exe: str, args: list[str], step_desc: str) -> None:
    proc = subprocess.run(
        [ffmpeg_exe, "-hide_banner", "-loglevel", "error", *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        raise BookToolError(f"音频合并失败（{step_desc}）：{proc.stderr.strip() or '未知错误'}")


def _read_wav_pcm16(wav_path: Path) -> array:
    with wave.open(str(wav_path), "rb") as wf:
        raw = wf.readframes(wf.getnframes())
    samples = array("h")
    samples.frombytes(raw)
    if sys.byteorder != "little":
        samples.byteswap()
    return samples


def _write_wav_pcm16(wav_path: Path, samples: array) -> None:
    out = array("h", samples)
    if sys.byteorder != "little":
        out.byteswap()
    with wave.open(str(wav_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(out.tobytes())


def _trim_silence(samples: array, threshold_dbfs: float = -42.0, pad_start_ms: int = 25, pad_end_ms: int = 55) -> array:
    n = len(samples)
    if n == 0:
        return samples
    thresh = max(1, int(32767 * (10.0 ** (threshold_dbfs / 20.0))))
    frame = max(1, int(SAMPLE_RATE * 0.01))
    total_frames = (n + frame - 1) // frame
    first_active: int | None = None
    last_active: int | None = None
    for f in range(total_frames):
        s = f * frame
        e = min(n, s + frame)
        chunk = samples[s:e]
        if max(abs(min(chunk)), abs(max(chunk))) >= thresh:
            if first_active is None:
                first_active = f
            last_active = f
    if first_active is None or last_active is None:
        return samples
    c0 = max(0, first_active * frame - int(SAMPLE_RATE * pad_start_ms / 1000))
    c1 = min(n, (last_active + 1) * frame + int(SAMPLE_RATE * pad_end_ms / 1000))
    return samples[c0:c1] if c1 > c0 else samples


def _apply_pcm_edge_fades(samples: array, fade_in_ms: int = 12, fade_out_ms: int = 35) -> array:
    """对 16-bit PCM 首尾做极短淡入淡出，避免 MP3 拼接或段尾产生咔哒/摩擦音。"""
    n = len(samples)
    if n < 20:
        return samples
    out = array("h", samples)
    fin = min(n // 4, int(SAMPLE_RATE * fade_in_ms / 1000))
    fout = min(n // 3, int(SAMPLE_RATE * fade_out_ms / 1000))
    for i in range(fin):
        out[i] = int(out[i] * (i / max(1, fin)))
    for i in range(fout):
        idx = n - 1 - i
        out[idx] = int(out[idx] * (i / max(1, fout)))
    return out


def group_paragraphs_into_batches(paras: list[str], target_chars: int = 300) -> list[list[str]]:
    """把连续短自然段按目标字数打包发送给语音接口，减少请求次数并提升朗读连贯度。"""
    clean = [p.strip() for p in paras if p and p.strip()]
    if not clean:
        return []
    if target_chars <= 0:
        return [[p] for p in clean]

    batches: list[list[str]] = []
    cur: list[str] = []
    cur_len = 0
    for p in clean:
        if cur and cur_len + len(p) > target_chars:
            batches.append(cur)
            cur = [p]
            cur_len = len(p)
        else:
            cur.append(p)
            cur_len += len(p)
    if cur:
        batches.append(cur)
    return batches


def format_lrc_timestamp(ms: int) -> str:
    ms = max(0, int(ms))
    mins, rem = divmod(ms, 60_000)
    secs, millis = divmod(rem, 1000)
    centis = millis // 10
    return f"[{mins:02d}:{secs:02d}.{centis:02d}]"


def export_chapters_to_mp3(
    book_id: str,
    chapter_indices: list[int],
    config: dict[str, Any],
    pron_map: dict[str, str] | None = None,
    library_dir: Path = LIBRARY_DIR,
    output_dir: Path = OUTPUT_DIR,
    cache_dir: Path = CACHE_DIR,
    include_lrc: bool = True,
    progress_cb: Callable[[dict[str, Any]], None] | None = None,
    cancel_event: threading.Event | None = None,
    secrets: dict[str, str] | None = None,
) -> dict[str, Any]:
    """批量导出指定章节为手机友好 MP3（可选附带 .lrc 同步歌词），自动复用缓存。"""
    data = load_book_data(book_id, library_dir)
    meta = data.get("meta") or {}
    all_chapters = data.get("chapters") or []
    book_title = sanitize_filename(str(meta.get("title") or "有声书"))
    valid_indices = [i for i in chapter_indices if 0 <= i < len(all_chapters)]
    if not valid_indices:
        raise BookToolError("没有选中可导出的有效章节。")

    ffmpeg_exe = _get_ffmpeg_exe()
    voice = get_active_voice(config)
    speed = float(config.get("speed", 1.0))
    batch_chars = int(config.get("tts_batch_chars", DEFAULT_CONFIG["tts_batch_chars"]))
    title_pause = float(config.get("title_pause_sec", 0.85))
    para_pause = float(config.get("para_pause_sec", 0.42))

    book_out_dir = output_dir / book_title
    book_out_dir.mkdir(parents=True, exist_ok=True)
    exported_files: list[str] = []

    total_ch = len(valid_indices)
    for ch_pos, ch_idx in enumerate(valid_indices, start=1):
        if cancel_event is not None and cancel_event.is_set():
            break
        ch = all_chapters[ch_idx]
        ch_title = str(ch["title"]).strip()
        paras = [p for p in ch["paragraphs"] if p.strip()]
        body_batches = group_paragraphs_into_batches(paras, batch_chars)
        # units: (list_of_original_lines, pause_sec)
        units: list[tuple[list[str], float]] = [([ch_title], title_pause)] + [(b, para_pause) for b in body_batches]

        master = array("h")
        lrc_lines: list[str] = [f"[ti:{ch_title}]", f"[al:{book_title}]"]
        total_samples = 0

        with tempfile.TemporaryDirectory(prefix="audiobook_exp_") as tmp_str:
            tmp_dir = Path(tmp_str)
            for u_idx, (u_lines, pause_sec) in enumerate(units, start=1):
                if cancel_event is not None and cancel_event.is_set():
                    break
                if progress_cb is not None:
                    base_pct = ((ch_pos - 1) / total_ch) * 100.0
                    inner_pct = (u_idx / max(1, len(units))) * (100.0 / total_ch)
                    progress_cb(
                        {
                            "current_chapter": ch_pos,
                            "total_chapters": total_ch,
                            "current_para": u_idx,
                            "total_paras": len(units),
                            "pct": min(99, round(base_pct + inner_pct)),
                            "label": f"导出第 {ch_pos}/{total_ch} 章（第 {u_idx}/{len(units)} 批）：{ch_title}",
                        }
                    )
                u_text = "\n".join(u_lines)
                mp3_bytes, _ = synthesize_text_cached(
                    raw_text=u_text,
                    voice=voice,
                    speed=speed,
                    pron_map=pron_map,
                    cache_dir=cache_dir,
                    config=config,
                    secrets=secrets,
                )
                seg_mp3 = tmp_dir / f"u_{u_idx:04d}.mp3"
                seg_wav = tmp_dir / f"u_{u_idx:04d}.wav"
                seg_mp3.write_bytes(mp3_bytes)
                _run_ffmpeg(
                    ffmpeg_exe,
                    ["-y", "-i", str(seg_mp3), "-ac", "1", "-ar", str(SAMPLE_RATE), "-sample_fmt", "s16", str(seg_wav)],
                    f"解码 {ch_title} 第 {u_idx} 批",
                )
                pcm = _apply_pcm_edge_fades(_trim_silence(_read_wav_pcm16(seg_wav)))
                batch_start_ms = round(total_samples * 1000 / SAMPLE_RATE)
                batch_dur_ms = round(len(pcm) * 1000 / SAMPLE_RATE)
                total_line_chars = max(1, sum(len(x) for x in u_lines))
                cum_chars = 0
                for line in u_lines:
                    line_ms = batch_start_ms + round(batch_dur_ms * cum_chars / total_line_chars)
                    lrc_lines.append(f"{format_lrc_timestamp(line_ms)}{line}")
                    cum_chars += len(line)
                master.extend(pcm)
                total_samples += len(pcm)
                pause_samples = max(0, round(pause_sec * SAMPLE_RATE))
                if pause_samples > 0:
                    master.extend(array("h", [0]) * pause_samples)
                    total_samples += pause_samples

            if cancel_event is not None and cancel_event.is_set():
                break

            stem = f"{ch_idx + 1:03d}_{sanitize_filename(ch_title, fallback=f'ch_{ch_idx + 1}')}"
            out_mp3 = book_out_dir / f"{stem}.mp3"
            master_wav = tmp_dir / "master.wav"
            _write_wav_pcm16(master_wav, master)
            _run_ffmpeg(
                ffmpeg_exe,
                ["-y", "-i", str(master_wav), "-codec:a", "libmp3lame", "-b:a", "128k", str(out_mp3)],
                f"输出章节 MP3：{ch_title}",
            )
            exported_files.append(out_mp3.name)
            if include_lrc:
                out_lrc = book_out_dir / f"{stem}.lrc"
                out_lrc.write_text("\n".join(lrc_lines) + "\n", encoding="utf-8")

    return {
        "book_title": book_title,
        "out_dir": str(book_out_dir),
        "files": exported_files,
        "cancelled": bool(cancel_event is not None and cancel_event.is_set()),
    }
