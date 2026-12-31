package com.duokanaudio.reader

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

class BookToolException(message: String) : Exception(message)

data class ChapterData(
    val index: Int,
    val title: String,
    val paragraphs: List<String>,
)

data class ParsedBook(
    val title: String,
    val author: String,
    val format: String,
    val chapters: List<ChapterData>,
)

data class NarrationBatch(
    val startIdx: Int,
    val endIdx: Int,
    val text: String,
    val charLengths: List<Int>,
    val totalChars: Int,
)

class BookEngine(val baseDir: File) {

    val libraryDir: File = File(baseDir, "library")
    val cacheDir: File = File(baseDir, ".tts_cache")
    val configFile: File = File(baseDir, "config.json")
    val secretsFile: File = File(baseDir, "tts_secrets.json")
    val pronunciationFile: File = File(baseDir, "pronunciation.json")

    private val storageLock = Any()

    companion object {
        val VALID_PROVIDERS = setOf("system", "minimax", "siliconflow", "openai_compat")
        val VALID_THEMES = setOf("obsidian", "oled", "paper", "sage", "parchment")
        val VALID_FONTS = setOf("sans", "serif", "kaiti")
        val VALID_HL_COLORS = setOf("gold", "jade", "crimson")

        private val CHAPTER_HEADING_RE = Regex(
            "^(?:" +
                "第\\s*[零〇一二三四五六七八九十百千万两0-9]+\\s*[章节回卷集部篇话](?:[\\s　：:·\\-—].*)?" +
                "|(?:序章|楔子|引子|前言|序言|内容简介|卷首语|后记|尾声|终章|完本感言|番外)(?:[\\s　：:·\\-—].*)?" +
                "|(?:Chapter|CHAPTER|Part|PART|Prologue|Epilogue)\\s*[0-9IVXLC]+(?:[\\s：:·\\-—].*)?" +
                ")$"
        )
        private val DECORATIVE_LINE_RE = Regex("^[\\s\\-_=*~·•—─━═★☆◇◆■□▲△]+$")
        private val SENTENCE_SPLIT_RE = Regex("[^。！？；.!?;]+[。！？；.!?;]+[”’』」》）)\"]*|[^。！？；.!?;]+$")
        private val INVALID_FILENAME_RE = Regex("[<>:\"/\\\\|?*]+")
        private val HTML_STRIP_BLOCK_RE = Regex("(?is)<(script|style|head|title)[^>]*>.*?</\\1>")
        private val HTML_HEADING_RE = Regex("(?is)<h[1-3][^>]*>(.*?)</h[1-3]>")
        private val HTML_BLOCK_BREAK_RE = Regex("(?is)</?(?:p|div|br|li|h[1-6]|blockquote|tr|section|article)[^>]*>")
        private val HTML_TAG_RE = Regex("(?s)<[^>]+>")
        private val HTML_NUM_ENTITY_RE = Regex("&#(x?[0-9a-fA-F]+);")

        fun defaultConfigJson(): JSONObject = JSONObject().apply {
            put("provider", "system")
            put("voice", "system_default")
            put("system_voice", "system_default")
            put("minimax_base_url", "https://api.minimaxi.com/v1/t2a_v2")
            put("minimax_model", "speech-2.8-hd")
            put("minimax_voice", "audiobook_male_1")
            put("minimax_custom_voice", "")
            put("minimax_emotion", "")
            put("minimax_group_id", "")
            put("siliconflow_base_url", "https://api.siliconflow.cn/v1/audio/speech")
            put("siliconflow_model", "FunAudioLLM/CosyVoice2-0.5B")
            put("siliconflow_voice", "FunAudioLLM/CosyVoice2-0.5B:anna")
            put("siliconflow_custom_voice", "")
            put("custom_base_url", "")
            put("custom_model", "tts-1")
            put("custom_voice", "alloy")
            put("speed", 1.0)
            put("volume", 1.0)
            put("tts_batch_chars", 300)
            put("font_size", 19)
            put("theme", "obsidian")
            put("font_family", "sans")
            put("line_height", 1.9)
            put("para_gap", 12)
            put("page_padding", 18)
            put("click_to_speak", true)
            put("auto_scroll_speed", 2)
            put("github_repo", "Goochuu/audiobook")
            put("github_proxy", "")
        }

        fun providersMetadataJson(): JSONArray = JSONArray().apply {
            put(JSONObject().put("id", "system").put("name", "手机离线免费").put("badge", "免费"))
            put(JSONObject().put("id", "minimax").put("name", "MiniMax 海螺").put("badge", "在线"))
            put(JSONObject().put("id", "siliconflow").put("name", "硅基流动").put("badge", "在线"))
            put(JSONObject().put("id", "openai_compat").put("name", "自定义接口").put("badge", "通用"))
        }

        fun providerVoicesJson(systemVoices: List<Pair<String, String>> = emptyList()): JSONObject {
            val sysArr = JSONArray().apply {
                put(JSONObject().put("id", "system_default").put("label", "手机默认中文语音（免费离线）"))
                for ((id, label) in systemVoices) {
                    put(JSONObject().put("id", id).put("label", label))
                }
            }
            val mmArr = JSONArray().apply {
                val list = listOf(
                    "audiobook_male_1" to "有声书男声 1 · 故事叙事",
                    "audiobook_male_2" to "有声书男声 2 · 沉稳讲书",
                    "audiobook_female_1" to "有声书女声 1 · 温润文学",
                    "audiobook_female_2" to "有声书女声 2 · 细腻叙事",
                    "presenter_male" to "男主播 · 清晰播音",
                    "presenter_female" to "女主播 · 专业播音",
                    "male-qn-jingying" to "精英青年 · 成熟磁性",
                    "male-qn-qingse" to "青涩青年 · 自然对话",
                    "female-yujie" to "知性御姐 · 大气温柔",
                    "female-chengshu" to "成熟女声 · 沉稳柔和",
                    "female-shaonv" to "清纯少女 · 轻快灵动",
                )
                for ((id, label) in list) put(JSONObject().put("id", id).put("label", label))
            }
            val sfArr = JSONArray().apply {
                val list = listOf(
                    "FunAudioLLM/CosyVoice2-0.5B:anna" to "Anna · 沉稳叙事女声",
                    "FunAudioLLM/CosyVoice2-0.5B:bella" to "Bella · 温润知性女声",
                    "FunAudioLLM/CosyVoice2-0.5B:claire" to "Claire · 温柔治愈女声",
                    "FunAudioLLM/CosyVoice2-0.5B:diana" to "Diana · 明朗活力女声",
                    "FunAudioLLM/CosyVoice2-0.5B:alex" to "Alex · 沉稳质感男声",
                    "FunAudioLLM/CosyVoice2-0.5B:benjamin" to "Benjamin · 低沉叙事男声",
                    "FunAudioLLM/CosyVoice2-0.5B:charles" to "Charles · 磁性播音男声",
                    "FunAudioLLM/CosyVoice2-0.5B:david" to "David · 清爽青年男声",
                )
                for ((id, label) in list) put(JSONObject().put("id", id).put("label", label))
            }
            val customArr = JSONArray().apply {
                put(JSONObject().put("id", "alloy").put("label", "默认音色（音源页自填）"))
            }
            return JSONObject()
                .put("system", sysArr)
                .put("minimax", mmArr)
                .put("siliconflow", sfArr)
                .put("openai_compat", customArr)
        }

        fun minimaxModelsJson(): JSONArray = JSONArray().apply {
            val list = listOf(
                "speech-2.8-hd" to "Speech 2.8 HD · 旗舰有声书",
                "speech-2.8-turbo" to "Speech 2.8 Turbo · 极速省额度",
                "speech-02-hd" to "Speech 02 HD · 经典高清",
                "speech-02-turbo" to "Speech 02 Turbo · 经典极速",
            )
            for ((id, label) in list) put(JSONObject().put("id", id).put("label", label))
        }

        fun minimaxEmotionsJson(): JSONArray = JSONArray().apply {
            val list = listOf(
                "" to "自动情感（推荐）",
                "calm" to "平静沉稳",
                "fluent" to "流畅叙事",
                "happy" to "轻快明朗",
                "sad" to "低沉抒情",
                "whisper" to "轻声气声",
            )
            for ((id, label) in list) put(JSONObject().put("id", id).put("label", label))
        }

        fun sha256Hex(input: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        fun sanitizeFilename(name: String, fallback: String = "audiobook"): String {
            val cleaned = INVALID_FILENAME_RE.replace(name.trim(), "_").trim('.', ' ')
            return if (cleaned.isEmpty()) fallback else cleaned.take(64)
        }

        fun providerVoiceField(provider: String): String = when (provider) {
            "minimax" -> "minimax_voice"
            "siliconflow" -> "siliconflow_voice"
            "openai_compat" -> "custom_voice"
            else -> "system_voice"
        }

        fun getActiveVoice(cfg: JSONObject): String {
            val p = cfg.optString("provider", "system")
            return when (p) {
                "minimax" -> cfg.optString("minimax_custom_voice", "").trim()
                    .ifEmpty { cfg.optString("minimax_voice", "audiobook_male_1").trim() }
                "siliconflow" -> cfg.optString("siliconflow_custom_voice", "").trim()
                    .ifEmpty { cfg.optString("siliconflow_voice", "FunAudioLLM/CosyVoice2-0.5B:anna").trim() }
                "openai_compat" -> cfg.optString("custom_voice", "alloy").trim().ifEmpty { "alloy" }
                else -> cfg.optString("system_voice", "system_default").trim().ifEmpty { "system_default" }
            }
        }

        fun decodeTextBytes(raw: ByteArray): String {
            if (raw.size >= 2) {
                val b0 = raw[0].toInt() and 0xFF
                val b1 = raw[1].toInt() and 0xFF
                if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) {
                    try {
                        return String(raw, Charsets.UTF_16)
                    } catch (_: Exception) {
                    }
                }
            }
            val startOffset = if (raw.size >= 3 &&
                (raw[0].toInt() and 0xFF) == 0xEF &&
                (raw[1].toInt() and 0xFF) == 0xBB &&
                (raw[2].toInt() and 0xFF) == 0xBF
            ) 3 else 0

            val candidates = listOf("UTF-8", "GB18030", "GBK")
            for (name in candidates) {
                if (!Charset.isSupported(name)) continue
                try {
                    val dec = Charset.forName(name).newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    val offset = if (name == "UTF-8") startOffset else 0
                    val cb = dec.decode(ByteBuffer.wrap(raw, offset, raw.size - offset))
                    return cb.toString()
                } catch (_: Exception) {
                }
            }
            return String(raw, startOffset, raw.size - startOffset, Charsets.UTF_8)
        }

        fun buildNarrationBatch(paras: List<String>, startIdx: Int, targetChars: Int = 300): NarrationBatch? {
            if (startIdx < 0 || startIdx >= paras.size) return null
            if (targetChars <= 0) {
                val t = paras[startIdx]
                return NarrationBatch(startIdx, startIdx, t, listOf(t.length), maxOf(1, t.length))
            }
            val items = mutableListOf(paras[startIdx])
            val lens = mutableListOf(paras[startIdx].length)
            var total = paras[startIdx].length
            var endIdx = startIdx
            while (endIdx + 1 < paras.size) {
                val nextLen = paras[endIdx + 1].length
                if (total + nextLen > targetChars) break
                endIdx += 1
                items.add(paras[endIdx])
                lens.add(nextLen)
                total += nextLen
            }
            return NarrationBatch(
                startIdx = startIdx,
                endIdx = endIdx,
                text = items.joinToString("\n"),
                charLengths = lens,
                totalChars = maxOf(1, total),
            )
        }

        fun splitParagraphForNarration(rawPara: String, maxChars: Int = 160): List<String> {
            val text = rawPara.replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty() || DECORATIVE_LINE_RE.matches(text)) return emptyList()
            if (text.length <= maxChars) return listOf(text)

            val sentences = SENTENCE_SPLIT_RE.findAll(text).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
            if (sentences.isEmpty()) return listOf(text)

            val chunks = mutableListOf<String>()
            var buf = StringBuilder()
            for (sent in sentences) {
                if (sent.length > maxChars) {
                    if (buf.isNotEmpty()) {
                        chunks.add(buf.toString())
                        buf = StringBuilder()
                    }
                    var i = 0
                    while (i < sent.length) {
                        chunks.add(sent.substring(i, minOf(i + maxChars, sent.length)))
                        i += maxChars
                    }
                    continue
                }
                if (buf.isNotEmpty() && buf.length + sent.length > maxChars) {
                    chunks.add(buf.toString())
                    buf = StringBuilder(sent)
                } else {
                    buf.append(sent)
                }
            }
            if (buf.isNotEmpty()) chunks.add(buf.toString())
            return chunks
        }

        fun parseTxtBook(rawBytes: ByteArray, fallbackTitle: String): ParsedBook {
            val fullText = decodeTextBytes(rawBytes).replace("\r\n", "\n").replace("\r", "\n")
            val lines = fullText.split("\n")

            val chapters = mutableListOf<ChapterData>()
            var currentTitle: String? = null
            var currentParas = mutableListOf<String>()

            fun flush() {
                if (currentParas.isNotEmpty()) {
                    val t = currentTitle ?: if (chapters.isEmpty()) "正文" else "第 ${chapters.size + 1} 节"
                    chapters.add(ChapterData(chapters.size, t, currentParas.toList()))
                    currentParas = mutableListOf()
                }
            }

            for (rawLine in lines) {
                val stripped = rawLine.trim()
                if (stripped.isEmpty() || DECORATIVE_LINE_RE.matches(stripped)) continue
                if (stripped.length <= 48 && CHAPTER_HEADING_RE.matches(stripped)) {
                    flush()
                    currentTitle = stripped
                    continue
                }
                currentParas.addAll(splitParagraphForNarration(stripped))
            }
            flush()

            if (chapters.isEmpty()) {
                throw BookToolException("未能从 TXT 中读取到正文内容。")
            }

            // 无章节标题的长文本自动按 ~2600 字切节
            val finalChapters = if (chapters.size == 1 && currentTitle == null) {
                val allParas = chapters[0].paragraphs
                val totalChars = allParas.sumOf { it.length }
                if (totalChars > 3500) {
                    val sectioned = mutableListOf<ChapterData>()
                    var cur = mutableListOf<String>()
                    var curLen = 0
                    for (p in allParas) {
                        if (cur.isNotEmpty() && curLen + p.length > 2600) {
                            sectioned.add(ChapterData(sectioned.size, "第 ${sectioned.size + 1} 节", cur))
                            cur = mutableListOf()
                            curLen = 0
                        }
                        cur.add(p)
                        curLen += p.length
                    }
                    if (cur.isNotEmpty()) {
                        sectioned.add(ChapterData(sectioned.size, "第 ${sectioned.size + 1} 节", cur))
                    }
                    sectioned
                } else chapters
            } else chapters

            return ParsedBook(
                title = fallbackTitle.trim().ifEmpty { "未命名书籍" },
                author = "",
                format = "txt",
                chapters = finalChapters,
            )
        }

        private fun unescapeHtml(s: String): String {
            val basic = s
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”")
                .replace("&lsquo;", "‘")
                .replace("&rsquo;", "’")
                .replace("&mdash;", "—")
                .replace("&hellip;", "…")
            return HTML_NUM_ENTITY_RE.replace(basic) { m ->
                val raw = m.groupValues[1]
                val code = try {
                    if (raw.startsWith("x", true)) raw.substring(1).toInt(16) else raw.toInt()
                } catch (_: Exception) {
                    -1
                }
                if (code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
            }
        }

        private fun resolveZipPath(baseDir: String, href: String): String {
            val cleanHref = href.substringBefore('#').substringBefore('?')
            val combined = if (baseDir.isEmpty()) cleanHref else "$baseDir/$cleanHref"
            val parts = mutableListOf<String>()
            for (seg in combined.split('/')) {
                when (seg) {
                    "", "." -> {}
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                    else -> parts.add(seg)
                }
            }
            return parts.joinToString("/")
        }

        private fun xmlChildElements(parent: Node): List<Element> {
            val out = mutableListOf<Element>()
            val nl = parent.childNodes
            for (i in 0 until nl.length) {
                val n = nl.item(i)
                if (n is Element) out.add(n)
            }
            return out
        }

        private fun localName(el: Element): String {
            val raw = el.localName ?: el.tagName
            return raw.substringAfter(':').lowercase(Locale.ROOT)
        }

        fun parseEpubFile(epubFile: File, fallbackTitle: String): ParsedBook {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                try {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", false)
                    setFeature("http://xml.org/sax/features/external-general-entities", false)
                    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                } catch (_: Exception) {
                }
            }
            val db = dbf.newDocumentBuilder()

            ZipFile(epubFile).use { zf ->
                val entriesMap = mutableMapOf<String, String>()
                val enumEntries = zf.entries()
                while (enumEntries.hasMoreElements()) {
                    val e = enumEntries.nextElement()
                    entriesMap[e.name] = e.name
                }

                fun readEntry(path: String): ByteArray? {
                    val entry = zf.getEntry(path) ?: return null
                    return zf.getInputStream(entry).use { it.readBytes() }
                }

                var opfPath = ""
                readEntry("META-INF/container.xml")?.let { bytes ->
                    try {
                        val doc = db.parse(ByteArrayInputStream(bytes))
                        val nodes = doc.getElementsByTagName("*")
                        for (i in 0 until nodes.length) {
                            val el = nodes.item(i) as? Element ?: continue
                            if (localName(el) == "rootfile") {
                                val fp = el.getAttribute("full-path").trim()
                                if (fp.isNotEmpty()) {
                                    opfPath = fp
                                    break
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                if (opfPath.isEmpty()) {
                    opfPath = entriesMap.keys.firstOrNull { it.lowercase(Locale.ROOT).endsWith(".opf") }
                        ?: throw BookToolException("无效的 EPUB 文件（缺少目录索引 OPF）。")
                }

                val opfBytes = readEntry(opfPath)
                    ?: throw BookToolException("无法读取 EPUB 目录索引。")
                val opfDir = if ('/' in opfPath) opfPath.substringBeforeLast('/') else ""

                var bookTitle = fallbackTitle.trim().ifEmpty { "未命名电子书" }
                var bookAuthor = ""
                val manifest = linkedMapOf<String, Pair<String, String>>() // id -> (href, mediaType)
                val spineIds = mutableListOf<String>()

                try {
                    val opfDoc = db.parse(ByteArrayInputStream(opfBytes))
                    val all = opfDoc.getElementsByTagName("*")
                    for (i in 0 until all.length) {
                        val el = all.item(i) as? Element ?: continue
                        when (localName(el)) {
                            "title" -> {
                                val t = el.textContent?.trim().orEmpty()
                                if (t.isNotEmpty() && bookTitle == fallbackTitle.trim().ifEmpty { "未命名电子书" }) {
                                    bookTitle = t
                                }
                            }
                            "creator" -> {
                                val c = el.textContent?.trim().orEmpty()
                                if (c.isNotEmpty() && bookAuthor.isEmpty()) bookAuthor = c
                            }
                            "item" -> {
                                val id = el.getAttribute("id")
                                val href = el.getAttribute("href")
                                val mt = el.getAttribute("media-type")
                                if (id.isNotEmpty() && href.isNotEmpty()) {
                                    manifest[id] = href to mt
                                }
                            }
                            "itemref" -> {
                                val idref = el.getAttribute("idref")
                                if (idref.isNotEmpty()) spineIds.add(idref)
                            }
                        }
                    }
                } catch (e: Exception) {
                    throw BookToolException("解析 EPUB 目录失败：${e.message}")
                }

                // 读取 toc.ncx 章节标题映射
                val tocTitles = mutableMapOf<String, String>()
                for ((href, mt) in manifest.values) {
                    if (href.lowercase(Locale.ROOT).endsWith(".ncx") || mt.lowercase(Locale.ROOT).contains("ncx")) {
                        val ncxPath = resolveZipPath(opfDir, href)
                        val ncxBytes = readEntry(ncxPath) ?: continue
                        val ncxDir = if ('/' in ncxPath) ncxPath.substringBeforeLast('/') else ""
                        try {
                            val ncxDoc = db.parse(ByteArrayInputStream(ncxBytes))
                            val all = ncxDoc.getElementsByTagName("*")
                            for (i in 0 until all.length) {
                                val np = all.item(i) as? Element ?: continue
                                if (localName(np) != "navpoint") continue
                                var label = ""
                                var src = ""
                                for (child in xmlChildElements(np)) {
                                    when (localName(child)) {
                                        "navlabel" -> {
                                            val txt = child.textContent?.trim().orEmpty()
                                            if (txt.isNotEmpty()) label = txt.replace(Regex("\\s+"), " ")
                                        }
                                        "content" -> src = child.getAttribute("src").trim()
                                    }
                                }
                                if (label.isNotEmpty() && src.isNotEmpty()) {
                                    val target = resolveZipPath(ncxDir, src)
                                    tocTitles.putIfAbsent(target, label)
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }

                val targetFiles = mutableListOf<String>()
                for (idref in spineIds) {
                    val (href, mt) = manifest[idref] ?: continue
                    val lowHref = href.lowercase(Locale.ROOT)
                    if (mt.lowercase(Locale.ROOT).contains("html") ||
                        lowHref.endsWith(".xhtml") || lowHref.endsWith(".html") || lowHref.endsWith(".htm")
                    ) {
                        val zp = resolveZipPath(opfDir, href)
                        if (entriesMap.containsKey(zp) && !targetFiles.contains(zp)) {
                            targetFiles.add(zp)
                        }
                    }
                }
                if (targetFiles.isEmpty()) {
                    targetFiles.addAll(
                        entriesMap.keys
                            .filter { it.lowercase(Locale.ROOT).let { l -> l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm") } }
                            .sorted()
                    )
                }

                val chapters = mutableListOf<ChapterData>()
                for (zp in targetFiles) {
                    val htmlBytes = readEntry(zp) ?: continue
                    val htmlStr = decodeTextBytes(htmlBytes)
                    val noScript = HTML_STRIP_BLOCK_RE.replace(htmlStr, "")
                    val headingMatch = HTML_HEADING_RE.find(noScript)
                    val heading = headingMatch?.groupValues?.get(1)?.let {
                        unescapeHtml(HTML_TAG_RE.replace(it, "")).replace(Regex("\\s+"), " ").trim()
                    }.orEmpty()

                    val withBreaks = HTML_BLOCK_BREAK_RE.replace(noScript, "\n")
                    val plain = unescapeHtml(HTML_TAG_RE.replace(withBreaks, ""))
                    val paras = mutableListOf<String>()
                    for (line in plain.split("\n")) {
                        paras.addAll(splitParagraphForNarration(line))
                    }
                    if (paras.isEmpty()) continue

                    val chTitle = tocTitles[zp] ?: heading.ifEmpty { "第 ${chapters.size + 1} 章" }
                    val cleanParas = if (paras.size > 1 && paras[0].trim() == chTitle.trim()) {
                        paras.drop(1)
                    } else paras
                    chapters.add(ChapterData(chapters.size, chTitle, cleanParas))
                }

                if (chapters.isEmpty()) {
                    throw BookToolException("未能从该 EPUB 提取到正文（可能是纯图片扫描版）。")
                }

                return ParsedBook(
                    title = bookTitle,
                    author = bookAuthor,
                    format = "epub",
                    chapters = chapters,
                )
            }
        }
    }

    // ============ 配置、密钥与多音字持久化 ============

    fun loadConfig(): JSONObject = synchronized(storageLock) {
        val cur = defaultConfigJson()
        if (configFile.exists()) {
            try {
                val raw = JSONObject(configFile.readText(Charsets.UTF_8))
                applyConfigFields(cur, raw)
            } catch (_: Exception) {
            }
        }
        cur
    }

    fun applyConfigFields(cur: JSONObject, raw: JSONObject): JSONObject {
        val p = raw.optString("provider", "").trim()
        if (p in VALID_PROVIDERS) cur.put("provider", p)

        val strFields = listOf(
            "system_voice",
            "minimax_base_url", "minimax_model", "minimax_voice", "minimax_custom_voice", "minimax_emotion", "minimax_group_id",
            "siliconflow_base_url", "siliconflow_model", "siliconflow_voice", "siliconflow_custom_voice",
            "custom_base_url", "custom_model", "custom_voice",
            "github_repo", "github_proxy",
        )
        val allowEmpty = setOf(
            "minimax_custom_voice", "minimax_emotion", "minimax_group_id",
            "siliconflow_custom_voice", "custom_base_url", "github_proxy",
        )
        for (k in strFields) {
            if (raw.has(k) && !raw.isNull(k)) {
                val v = raw.optString(k, "").trim()
                if (v.isNotEmpty() || k in allowEmpty) cur.put(k, v)
            }
        }

        val pf = providerVoiceField(cur.optString("provider", "system"))
        val rawVoice = raw.optString("voice", "").trim()
        val rawPf = raw.optString(pf, "").trim()
        if (rawVoice.isNotEmpty() && rawPf.isEmpty()) {
            cur.put(pf, rawVoice)
            cur.put("voice", rawVoice)
        } else {
            cur.put("voice", cur.optString(pf, "system_default"))
        }

        if (raw.has("speed")) {
            val s = raw.optDouble("speed", 1.0).coerceIn(0.7, 2.0)
            cur.put("speed", kotlin.math.round(s * 100.0) / 100.0)
        }
        if (raw.has("volume")) {
            val v = raw.optDouble("volume", 1.0).coerceIn(0.0, 1.0)
            cur.put("volume", kotlin.math.round(v * 100.0) / 100.0)
        }
        if (raw.has("tts_batch_chars")) {
            val bc = raw.optInt("tts_batch_chars", 300)
            cur.put("tts_batch_chars", if (bc <= 0) 0 else bc.coerceIn(120, 800))
        }
        if (raw.has("font_size")) cur.put("font_size", raw.optInt("font_size", 19).coerceIn(14, 30))
        val th = raw.optString("theme", "").trim()
        if (th in VALID_THEMES) cur.put("theme", th)
        val fn = raw.optString("font_family", "").trim()
        if (fn in VALID_FONTS) cur.put("font_family", fn)
        if (raw.has("line_height")) {
            val lh = raw.optDouble("line_height", 1.9).coerceIn(1.4, 2.5)
            cur.put("line_height", kotlin.math.round(lh * 100.0) / 100.0)
        }
        if (raw.has("para_gap")) cur.put("para_gap", raw.optInt("para_gap", 12).coerceIn(4, 32))
        if (raw.has("page_padding")) cur.put("page_padding", raw.optInt("page_padding", 18).coerceIn(10, 36))
        if (raw.has("click_to_speak")) cur.put("click_to_speak", raw.optBoolean("click_to_speak", true))
        if (raw.has("auto_scroll_speed")) cur.put("auto_scroll_speed", raw.optInt("auto_scroll_speed", 2).coerceIn(1, 3))
        return cur
    }

    fun saveConfig(patch: JSONObject): JSONObject = synchronized(storageLock) {
        val cur = loadConfig()
        applyConfigFields(cur, patch)
        baseDir.mkdirs()
        configFile.writeText(cur.toString(2), Charsets.UTF_8)
        cur
    }

    fun loadSecrets(): MutableMap<String, String> = synchronized(storageLock) {
        val map = mutableMapOf(
            "minimax_api_key" to "",
            "siliconflow_api_key" to "",
            "custom_api_key" to "",
        )
        if (secretsFile.exists()) {
            try {
                val raw = JSONObject(secretsFile.readText(Charsets.UTF_8))
                for (k in map.keys.toList()) {
                    map[k] = raw.optString(k, "").trim()
                }
            } catch (_: Exception) {
            }
        }
        map
    }

    fun saveSecrets(patch: JSONObject): Map<String, String> = synchronized(storageLock) {
        val cur = loadSecrets()
        var changed = false
        val pairs = listOf(
            "minimax_api_key" to "clear_minimax_key",
            "siliconflow_api_key" to "clear_siliconflow_key",
            "custom_api_key" to "clear_custom_key",
        )
        for ((k, clearFlag) in pairs) {
            if (patch.optBoolean(clearFlag, false)) {
                cur[k] = ""
                changed = true
            } else if (patch.has(k) && !patch.isNull(k)) {
                val v = patch.optString(k, "").trim()
                if (v.isNotEmpty()) {
                    cur[k] = v
                    changed = true
                }
            }
        }
        if (changed) {
            baseDir.mkdirs()
            val obj = JSONObject()
            for ((k, v) in cur) obj.put(k, v)
            secretsFile.writeText(obj.toString(2), Charsets.UTF_8)
        }
        cur
    }

    private fun maskSecret(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        if (s.length <= 8) return "••••"
        return "${s.take(3)}••••${s.takeLast(4)}"
    }

    fun getSecretStatus(): JSONObject {
        val s = loadSecrets()
        fun entry(key: String) = JSONObject()
            .put("has_key", key.isNotEmpty())
            .put("masked", maskSecret(key))
        return JSONObject()
            .put("minimax", entry(s["minimax_api_key"].orEmpty()))
            .put("siliconflow", entry(s["siliconflow_api_key"].orEmpty()))
            .put("openai_compat", entry(s["custom_api_key"].orEmpty()))
    }

    fun loadPronunciationMap(): LinkedHashMap<String, String> = synchronized(storageLock) {
        val out = linkedMapOf<String, String>()
        if (pronunciationFile.exists()) {
            try {
                val raw = JSONObject(pronunciationFile.readText(Charsets.UTF_8))
                val keys = raw.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!k.startsWith("_")) {
                        val v = raw.optString(k, "").trim()
                        if (k.trim().isNotEmpty() && v.isNotEmpty()) out[k.trim()] = v
                    }
                }
            } catch (_: Exception) {
            }
        }
        out
    }

    fun savePronunciationMap(rules: JSONObject): JSONObject = synchronized(storageLock) {
        val cleaned = JSONObject()
        val keys = rules.keys()
        while (keys.hasNext()) {
            val k = keys.next().trim()
            if (k.isNotEmpty() && !k.startsWith("_")) {
                val v = rules.optString(k, "").trim()
                if (v.isNotEmpty()) cleaned.put(k, v)
            }
        }
        baseDir.mkdirs()
        pronunciationFile.writeText(cleaned.toString(2), Charsets.UTF_8)
        cleaned
    }

    fun applyPronunciation(text: String): String {
        val map = loadPronunciationMap()
        if (map.isEmpty()) return text
        var out = text
        for ((src, dst) in map.entries.sortedByDescending { it.key.length }) {
            if (out.contains(src)) out = out.replace(src, dst)
        }
        return out
    }

    // ============ 书架、章节、搜索与笔记持久化 ============

    private fun booksIndexFile(): File = File(libraryDir, "books.json")

    private fun safeBookId(bookId: String): String {
        val safe = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
        if (safe.isEmpty()) throw BookToolException("无效的书籍 ID。")
        return safe
    }

    private fun bookDataFile(bookId: String): File = File(libraryDir, "${safeBookId(bookId)}.json")

    private fun bookNotesFile(bookId: String): File = File(libraryDir, "${safeBookId(bookId)}_notes.json")

    fun listBooks(): JSONArray = synchronized(storageLock) {
        val f = booksIndexFile()
        if (!f.exists()) return JSONArray()
        try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val list = (0 until arr.length()).map { arr.getJSONObject(it) }
                .sortedByDescending { it.optLong("last_played_at", it.optLong("added_at", 0L)) }
            return JSONArray().apply { list.forEach { put(it) } }
        } catch (_: Exception) {
            return JSONArray()
        }
    }

    private fun saveBooksIndex(arr: JSONArray) {
        libraryDir.mkdirs()
        booksIndexFile().writeText(arr.toString(2), Charsets.UTF_8)
    }

    fun importBookFile(filename: String, sourceFile: File): JSONObject {
        val low = filename.lowercase(Locale.ROOT)
        val stem = filename.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        val parsed = when {
            low.endsWith(".txt") -> parseTxtBook(sourceFile.readBytes(), stem)
            low.endsWith(".epub") -> parseEpubFile(sourceFile, stem)
            else -> throw BookToolException("目前仅支持导入 .txt 或 .epub 格式电子书。")
        }
        return saveParsedBook(filename, parsed)
    }

    private fun saveParsedBook(filename: String, parsed: ParsedBook): JSONObject = synchronized(storageLock) {
        val bookId = "b_" + sha256Hex("$filename:${System.nanoTime()}").take(12)
        val charCount = parsed.chapters.sumOf { ch -> ch.paragraphs.sumOf { it.length } }
        val nowSec = System.currentTimeMillis() / 1000L

        val meta = JSONObject().apply {
            put("id", bookId)
            put("title", parsed.title)
            put("author", parsed.author)
            put("filename", filename.substringAfterLast('/').substringAfterLast('\\'))
            put("format", parsed.format)
            put("chapter_count", parsed.chapters.size)
            put("char_count", charCount)
            put("added_at", nowSec)
            put("last_played_at", nowSec)
            put("last_chapter", 0)
            put("last_para", 0)
        }

        val chaptersArr = JSONArray()
        for (ch in parsed.chapters) {
            val pArr = JSONArray()
            ch.paragraphs.forEach { pArr.put(it) }
            chaptersArr.put(
                JSONObject()
                    .put("index", ch.index)
                    .put("title", ch.title)
                    .put("paragraphs", pArr)
            )
        }

        libraryDir.mkdirs()
        bookDataFile(bookId).writeText(
            JSONObject().put("meta", meta).put("chapters", chaptersArr).toString(),
            Charsets.UTF_8,
        )

        val old = listBooks()
        val next = JSONArray().apply {
            put(meta)
            for (i in 0 until old.length()) put(old.getJSONObject(i))
        }
        saveBooksIndex(next)
        meta
    }

    fun ensureSampleSeeded(sampleName: String, sampleLoader: () -> ByteArray?): JSONArray = synchronized(storageLock) {
        val existing = listBooks()
        if (existing.length() > 0 || booksIndexFile().exists()) return existing
        val bytes = sampleLoader()
        if (bytes != null && bytes.isNotEmpty()) {
            try {
                val stem = sampleName.substringBeforeLast('.')
                saveParsedBook(sampleName, parseTxtBook(bytes, stem))
            } catch (_: Exception) {
            }
        }
        listBooks()
    }

    fun loadBookData(bookId: String): JSONObject {
        val f = bookDataFile(bookId)
        if (!f.exists()) throw BookToolException("找不到该书籍，可能已被删除。")
        return try {
            JSONObject(f.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            throw BookToolException("读取书籍失败：${e.message}")
        }
    }

    fun getBookToc(bookId: String): JSONObject {
        val data = loadBookData(bookId)
        val books = listBooks()
        var meta = data.optJSONObject("meta") ?: JSONObject()
        for (i in 0 until books.length()) {
            val b = books.getJSONObject(i)
            if (b.optString("id") == bookId) {
                meta = b
                break
            }
        }
        val chapters = data.optJSONArray("chapters") ?: JSONArray()
        val toc = JSONArray()
        for (i in 0 until chapters.length()) {
            val ch = chapters.getJSONObject(i)
            val ps = ch.optJSONArray("paragraphs") ?: JSONArray()
            var chChars = 0
            for (j in 0 until ps.length()) chChars += ps.optString(j).length
            toc.put(
                JSONObject()
                    .put("index", ch.optInt("index", i))
                    .put("title", ch.optString("title", "第 ${i + 1} 章"))
                    .put("para_count", ps.length())
                    .put("char_count", chChars)
            )
        }
        return JSONObject()
            .put("meta", meta)
            .put("chapters", toc)
            .put("notes", loadBookNotes(bookId))
    }

    fun getBookChapter(bookId: String, chapterIndex: Int): JSONObject {
        val data = loadBookData(bookId)
        val chapters = data.optJSONArray("chapters") ?: JSONArray()
        if (chapterIndex < 0 || chapterIndex >= chapters.length()) {
            throw BookToolException("章节编号越界（共 ${chapters.length()} 章）。")
        }
        var charsBefore = 0
        var chapterChars = 0
        var totalChars = 0
        for (i in 0 until chapters.length()) {
            val ps = chapters.getJSONObject(i).optJSONArray("paragraphs") ?: JSONArray()
            var cLen = 0
            for (j in 0 until ps.length()) cLen += ps.optString(j).length
            if (i < chapterIndex) charsBefore += cLen
            if (i == chapterIndex) chapterChars = cLen
            totalChars += cLen
        }
        val ch = chapters.getJSONObject(chapterIndex)
        return JSONObject()
            .put("book_id", bookId)
            .put("index", ch.optInt("index", chapterIndex))
            .put("title", ch.optString("title", "第 ${chapterIndex + 1} 章"))
            .put("paragraphs", ch.optJSONArray("paragraphs") ?: JSONArray())
            .put("total_chapters", chapters.length())
            .put("chapter_chars", chapterChars)
            .put("chars_before", charsBefore)
            .put("book_total_chars", totalChars)
    }

    fun saveProgress(bookId: String, chapterIndex: Int, paraIndex: Int): JSONObject = synchronized(storageLock) {
        val books = listBooks()
        var updated: JSONObject? = null
        val nowSec = System.currentTimeMillis() / 1000L
        for (i in 0 until books.length()) {
            val b = books.getJSONObject(i)
            if (b.optString("id") == bookId) {
                b.put("last_chapter", maxOf(0, chapterIndex))
                b.put("last_para", maxOf(0, paraIndex))
                b.put("last_played_at", nowSec)
                updated = b
                break
            }
        }
        if (updated == null) throw BookToolException("找不到要更新进度的书籍。")
        saveBooksIndex(books)
        updated
    }

    fun deleteBook(bookId: String): JSONArray = synchronized(storageLock) {
        val old = listBooks()
        val next = JSONArray()
        for (i in 0 until old.length()) {
            val b = old.getJSONObject(i)
            if (b.optString("id") != bookId) next.put(b)
        }
        saveBooksIndex(next)
        bookDataFile(bookId).delete()
        bookNotesFile(bookId).delete()
        next
    }

    fun searchBook(bookId: String, query: String, limit: Int = 80): JSONObject {
        val q = query.trim()
        if (q.isEmpty()) {
            return JSONObject()
                .put("query", "")
                .put("total_matches", 0)
                .put("truncated", false)
                .put("results", JSONArray())
        }
        val cap = limit.coerceIn(1, 200)
        val qLow = q.lowercase(Locale.ROOT)
        val data = loadBookData(bookId)
        val chapters = data.optJSONArray("chapters") ?: JSONArray()
        val results = JSONArray()
        var totalMatches = 0

        for (i in 0 until chapters.length()) {
            val ch = chapters.getJSONObject(i)
            val chIdx = ch.optInt("index", i)
            val chTitle = ch.optString("title", "第 ${i + 1} 章")
            val ps = ch.optJSONArray("paragraphs") ?: continue
            for (pIdx in 0 until ps.length()) {
                val para = ps.optString(pIdx)
                val pos = para.lowercase(Locale.ROOT).indexOf(qLow)
                if (pos == -1) continue
                totalMatches += 1
                if (results.length() < cap) {
                    val ws = maxOf(0, pos - 20)
                    val we = minOf(para.length, pos + q.length + 32)
                    val prefix = if (ws > 0) "…" else ""
                    val suffix = if (we < para.length) "…" else ""
                    val snippet = prefix + para.substring(ws, we) + suffix
                    results.put(
                        JSONObject()
                            .put("chapter_index", chIdx)
                            .put("chapter_title", chTitle)
                            .put("para_index", pIdx)
                            .put("snippet", snippet)
                            .put("match_start", prefix.length + (pos - ws))
                            .put("match_len", q.length)
                    )
                }
            }
        }
        return JSONObject()
            .put("query", q)
            .put("total_matches", totalMatches)
            .put("truncated", totalMatches > results.length())
            .put("results", results)
    }

    fun loadBookNotes(bookId: String): JSONObject = synchronized(storageLock) {
        val f = bookNotesFile(bookId)
        if (!f.exists()) {
            return JSONObject().put("bookmarks", JSONArray()).put("highlights", JSONArray())
        }
        try {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            if (!obj.has("bookmarks")) obj.put("bookmarks", JSONArray())
            if (!obj.has("highlights")) obj.put("highlights", JSONArray())
            obj
        } catch (_: Exception) {
            JSONObject().put("bookmarks", JSONArray()).put("highlights", JSONArray())
        }
    }

    private fun saveBookNotes(bookId: String, notes: JSONObject) {
        libraryDir.mkdirs()
        bookNotesFile(bookId).writeText(notes.toString(2), Charsets.UTF_8)
    }

    fun toggleBookmark(bookId: String, chapterIndex: Int, paraIndex: Int): JSONObject = synchronized(storageLock) {
        val ch = getBookChapter(bookId, chapterIndex)
        val paras = ch.getJSONArray("paragraphs")
        val pIdx = paraIndex.coerceIn(0, maxOf(0, paras.length() - 1))
        val notes = loadBookNotes(bookId)
        val bms = notes.getJSONArray("bookmarks")

        val kept = JSONArray()
        var removed = false
        for (i in 0 until bms.length()) {
            val b = bms.getJSONObject(i)
            if (b.optInt("chapter_index", -1) == ch.getInt("index") && b.optInt("para_index", -1) == pIdx) {
                removed = true
            } else {
                kept.put(b)
            }
        }
        if (removed) {
            notes.put("bookmarks", kept)
            saveBookNotes(bookId, notes)
            return JSONObject().put("added", false).put("notes", notes)
        }

        val rawExcerpt = if (paras.length() > 0) paras.optString(pIdx) else ch.getString("title")
        val excerpt = if (rawExcerpt.length > 46) rawExcerpt.take(46) + "…" else rawExcerpt
        val bm = JSONObject().apply {
            put("id", "bm_" + sha256Hex("$bookId:${ch.getInt("index")}:$pIdx:${System.nanoTime()}").take(10))
            put("chapter_index", ch.getInt("index"))
            put("chapter_title", ch.getString("title"))
            put("para_index", pIdx)
            put("excerpt", excerpt)
            put("created_at", System.currentTimeMillis() / 1000L)
        }
        val next = JSONArray().apply {
            put(bm)
            for (i in 0 until kept.length()) put(kept.getJSONObject(i))
        }
        notes.put("bookmarks", next)
        saveBookNotes(bookId, notes)
        JSONObject().put("added", true).put("notes", notes)
    }

    fun deleteBookmark(bookId: String, bookmarkId: String): JSONObject = synchronized(storageLock) {
        val notes = loadBookNotes(bookId)
        val bms = notes.getJSONArray("bookmarks")
        val next = JSONArray()
        for (i in 0 until bms.length()) {
            val b = bms.getJSONObject(i)
            if (b.optString("id") != bookmarkId) next.put(b)
        }
        notes.put("bookmarks", next)
        saveBookNotes(bookId, notes)
        notes
    }

    fun upsertHighlight(
        bookId: String,
        chapterIndex: Int,
        paraIndex: Int,
        start: Int,
        end: Int,
        color: String,
        note: String,
        highlightId: String? = null,
    ): JSONObject = synchronized(storageLock) {
        val safeColor = if (color in VALID_HL_COLORS) color else "gold"
        val safeNote = note.trim().take(1000)
        val notes = loadBookNotes(bookId)
        val hls = notes.getJSONArray("highlights")
        val nowSec = System.currentTimeMillis() / 1000L

        if (!highlightId.isNullOrBlank()) {
            for (i in 0 until hls.length()) {
                val h = hls.getJSONObject(i)
                if (h.optString("id") == highlightId) {
                    h.put("color", safeColor)
                    h.put("note", safeNote)
                    h.put("updated_at", nowSec)
                    saveBookNotes(bookId, notes)
                    return JSONObject().put("highlight", h).put("notes", notes)
                }
            }
            throw BookToolException("找不到要修改的划线笔记。")
        }

        val ch = getBookChapter(bookId, chapterIndex)
        val paras = ch.getJSONArray("paragraphs")
        if (paraIndex < 0 || paraIndex >= paras.length()) throw BookToolException("段落编号无效。")
        val paraText = paras.optString(paraIndex)
        val s = start.coerceIn(0, paraText.length)
        val e = end.coerceIn(0, paraText.length)
        if (e <= s) throw BookToolException("请先选中一段文字后再划线。")

        val filtered = JSONArray()
        val item = JSONObject().apply {
            put("id", "hl_" + sha256Hex("$bookId:$chapterIndex:$paraIndex:$s:$e:${System.nanoTime()}").take(10))
            put("chapter_index", ch.getInt("index"))
            put("chapter_title", ch.getString("title"))
            put("para_index", paraIndex)
            put("start", s)
            put("end", e)
            put("quote", paraText.substring(s, e))
            put("color", safeColor)
            put("note", safeNote)
            put("created_at", nowSec)
            put("updated_at", nowSec)
        }
        filtered.put(item)
        for (i in 0 until hls.length()) {
            val h = hls.getJSONObject(i)
            if (h.optInt("chapter_index", -1) == ch.getInt("index") && h.optInt("para_index", -1) == paraIndex) {
                val hs = h.optInt("start", 0)
                val he = h.optInt("end", 0)
                if (!(he <= s || hs >= e)) continue
            }
            filtered.put(h)
        }
        notes.put("highlights", filtered)
        saveBookNotes(bookId, notes)
        JSONObject().put("highlight", item).put("notes", notes)
    }

    fun deleteHighlight(bookId: String, highlightId: String): JSONObject = synchronized(storageLock) {
        val notes = loadBookNotes(bookId)
        val hls = notes.getJSONArray("highlights")
        val next = JSONArray()
        for (i in 0 until hls.length()) {
            val h = hls.getJSONObject(i)
            if (h.optString("id") != highlightId) next.put(h)
        }
        notes.put("highlights", next)
        saveBookNotes(bookId, notes)
        notes
    }

    fun exportNotesMarkdown(bookId: String): Pair<String, String> {
        val data = loadBookData(bookId)
        val title = data.optJSONObject("meta")?.optString("title").orEmpty().ifEmpty { "未命名书籍" }
        val notes = loadBookNotes(bookId)
        val bmsArr = notes.getJSONArray("bookmarks")
        val hlsArr = notes.getJSONArray("highlights")
        val bms = (0 until bmsArr.length()).map { bmsArr.getJSONObject(it) }
            .sortedWith(compareBy({ it.optInt("chapter_index") }, { it.optInt("para_index") }))
        val hls = (0 until hlsArr.length()).map { hlsArr.getJSONObject(it) }
            .sortedWith(compareBy({ it.optInt("chapter_index") }, { it.optInt("para_index") }, { it.optInt("start") }))

        val sb = StringBuilder()
        sb.appendLine("# 《$title》读书笔记与书签")
        sb.appendLine()
        sb.appendLine("共 ${hls.size} 条划线笔记 · ${bms.size} 个书签")
        sb.appendLine()
        if (hls.isNotEmpty()) {
            sb.appendLine("## 划线与想法")
            sb.appendLine()
            var curCh = ""
            for (h in hls) {
                val chTitle = h.optString("chapter_title", "第 ${h.optInt("chapter_index") + 1} 章")
                if (chTitle != curCh) {
                    sb.appendLine("### $chTitle")
                    sb.appendLine()
                    curCh = chTitle
                }
                sb.appendLine("> ${h.optString("quote")}")
                val thought = h.optString("note").trim()
                if (thought.isNotEmpty()) {
                    sb.appendLine()
                    sb.appendLine("**想法**：$thought")
                }
                sb.appendLine()
            }
        }
        if (bms.isNotEmpty()) {
            sb.appendLine("## 书签")
            sb.appendLine()
            for (b in bms) {
                val chTitle = b.optString("chapter_title", "第 ${b.optInt("chapter_index") + 1} 章")
                sb.appendLine("- **$chTitle**（第 ${b.optInt("para_index") + 1} 段）：${b.optString("excerpt")}")
            }
            sb.appendLine()
        }
        return "${sanitizeFilename(title, "book")}_读书笔记.md" to sb.toString()
    }

    fun getCacheStats(): JSONObject {
        if (!cacheDir.exists() || !cacheDir.isDirectory) {
            return JSONObject().put("count", 0).put("bytes", 0L)
        }
        var count = 0
        var total = 0L
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".mp3") || f.name.endsWith(".wav"))) {
                count += 1
                total += f.length()
            }
        }
        return JSONObject().put("count", count).put("bytes", total)
    }

    fun clearCache(): JSONObject {
        var deleted = 0
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".mp3") || f.name.endsWith(".wav"))) {
                if (f.delete()) deleted += 1
            }
        }
        return JSONObject().put("deleted", deleted).put("count", 0).put("bytes", 0L)
    }
}
