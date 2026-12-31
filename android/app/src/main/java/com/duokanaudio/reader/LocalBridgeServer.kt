package com.duokanaudio.reader

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors

class LocalBridgeServer(
    private val context: Context,
    private val bookEngine: BookEngine,
    private val ttsEngine: TtsEngine,
    private val appUpdater: AppUpdater,
    private val onPickBook: () -> Unit,
    private val onExportNotes: (String) -> Unit,
    private val onThemeChanged: (String) -> Unit,
) {
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var running = false

    val port: Int
        get() = serverSocket?.localPort ?: 0

    companion object {
        private val BOOK_TOC_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)$")
        private val BOOK_CHAPTER_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/chapter/(\\d+)$")
        private val BOOK_SEARCH_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/search$")
        private val BOOK_NOTES_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/notes$")
        private val BOOK_PROGRESS_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/progress$")
        private val BOOK_DELETE_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/delete$")
        private val BOOK_BM_TOGGLE_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/bookmarks/toggle$")
        private val BOOK_BM_DELETE_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/bookmarks/delete$")
        private val BOOK_HL_UPSERT_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/highlights/upsert$")
        private val BOOK_HL_DELETE_RE = Regex("^/api/books/([a-zA-Z0-9_-]+)/highlights/delete$")
    }

    fun start(): Int {
        if (running && serverSocket != null) return port
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        running = true
        executor.submit {
            while (running) {
                try {
                    val client = ss.accept()
                    executor.submit { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        return ss.localPort
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        executor.shutdownNow()
    }

    private fun readLine(inp: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = inp.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("UTF-8")
            }
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.UTF_8)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        if (rawQuery.isEmpty()) return out
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val k = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val v = if ('=' in pair) URLDecoder.decode(pair.substringAfter('='), "UTF-8") else ""
            out[k] = v
        }
        return out
    }

    private fun sendResponse(
        out: OutputStream,
        status: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
    ) {
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun sendJson(out: OutputStream, json: JSONObject, status: Int = 200) {
        val text = if (status == 200) "OK" else if (status == 404) "Not Found" else "Bad Request"
        sendResponse(out, status, text, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 60000
            val inp = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()

            val requestLine = readLine(inp) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val fullTarget = parts[1]
            val path = fullTarget.substringBefore('?')
            val query = parseQuery(if ('?' in fullTarget) fullTarget.substringAfter('?') else "")

            var contentLength = 0
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    if (key == "content-length") {
                        contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: 0
                    }
                }
            }

            val bodyBytes = if (contentLength > 0 && contentLength < 20 * 1024 * 1024) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = inp.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                buf.copyOf(read)
            } else ByteArray(0)

            try {
                if (method == "GET") {
                    handleGet(path, query, out)
                } else if (method == "POST") {
                    val bodyJson = if (bodyBytes.isNotEmpty()) {
                        JSONObject(String(bodyBytes, Charsets.UTF_8))
                    } else JSONObject()
                    handlePost(path, bodyJson, out)
                } else {
                    sendJson(out, JSONObject().put("error", "不支持的请求方法"), 400)
                }
            } catch (e: BookToolException) {
                sendJson(out, JSONObject().put("error", e.message ?: "操作失败"), 400)
            } catch (e: Exception) {
                sendJson(out, JSONObject().put("error", "内部错误：${e.message}"), 500)
            }
        }
    }

    private fun handleGet(path: String, query: Map<String, String>, out: OutputStream) {
        if (path == "/api/state") {
            val books = bookEngine.ensureSampleSeeded("古文三篇（试听示例）.txt") {
                try {
                    context.assets.open("samples/sample_classics.txt").use { it.readBytes() }
                } catch (_: Exception) {
                    null
                }
            }
            val cfg = bookEngine.loadConfig()
            val sysVoices = ttsEngine.listSystemChineseVoices()
            val pronObj = JSONObject()
            for ((k, v) in bookEngine.loadPronunciationMap()) pronObj.put(k, v)
            val resp = JSONObject()
                .put("books", books)
                .put("config", cfg)
                .put("pronunciation", pronObj)
                .put("providers", BookEngine.providersMetadataJson())
                .put("provider_voices", BookEngine.providerVoicesJson(sysVoices))
                .put("minimax_models", BookEngine.minimaxModelsJson())
                .put("minimax_emotions", BookEngine.minimaxEmotionsJson())
                .put("secret_status", bookEngine.getSecretStatus())
                .put("cache_stats", bookEngine.getCacheStats())
                .put("player", AudioPlaybackService.snapshotJson(cfg))
                .put("update", appUpdater.snapshotJson())
            sendJson(out, resp)
            return
        }

        if (path == "/api/update/status") {
            sendJson(out, appUpdater.snapshotJson())
            return
        }

        if (path == "/api/player/status") {
            val cfg = bookEngine.loadConfig()
            sendJson(out, AudioPlaybackService.snapshotJson(cfg))
            return
        }

        BOOK_CHAPTER_RE.matchEntire(path)?.let { m ->
            val bId = m.groupValues[1]
            val chIdx = m.groupValues[2].toInt()
            sendJson(out, bookEngine.getBookChapter(bId, chIdx))
            return
        }

        BOOK_SEARCH_RE.matchEntire(path)?.let { m ->
            val bId = m.groupValues[1]
            val q = query["q"].orEmpty()
            val limit = query["limit"]?.toIntOrNull() ?: 80
            sendJson(out, bookEngine.searchBook(bId, q, limit))
            return
        }

        BOOK_NOTES_RE.matchEntire(path)?.let { m ->
            sendJson(out, bookEngine.loadBookNotes(m.groupValues[1]))
            return
        }

        BOOK_TOC_RE.matchEntire(path)?.let { m ->
            sendJson(out, bookEngine.getBookToc(m.groupValues[1]))
            return
        }

        // 静态网页资源（assets/web/）
        val rel = if (path == "/" || path.isEmpty()) "index.html" else path.removePrefix("/")
        if (rel.contains("..")) {
            sendJson(out, JSONObject().put("error", "无效路径"), 400)
            return
        }
        val bytes = try {
            context.assets.open("web/$rel").use { it.readBytes() }
        } catch (_: Exception) {
            sendJson(out, JSONObject().put("error", "找不到资源：$rel"), 404)
            return
        }
        val ctype = when {
            rel.endsWith(".html") -> "text/html; charset=utf-8"
            rel.endsWith(".css") -> "text/css; charset=utf-8"
            rel.endsWith(".js") -> "application/javascript; charset=utf-8"
            rel.endsWith(".svg") -> "image/svg+xml"
            else -> "application/octet-stream"
        }
        sendResponse(out, 200, "OK", ctype, bytes)
    }

    private fun handlePost(path: String, body: JSONObject, out: OutputStream) {
        when (path) {
            "/api/config" -> {
                bookEngine.saveSecrets(body)
                val saved = bookEngine.saveConfig(body)
                onThemeChanged(saved.optString("theme", "obsidian"))
                if (body.has("volume")) {
                    val vol = saved.optDouble("volume", 1.0).toFloat()
                    AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_SET_VOLUME) {
                        putExtra(AudioPlaybackService.EXTRA_VOLUME, vol)
                    }
                }
                sendJson(
                    out,
                    JSONObject()
                        .put("ok", true)
                        .put("config", saved)
                        .put("secret_status", bookEngine.getSecretStatus())
                )
                return
            }
            "/api/pronunciation" -> {
                val rules = body.optJSONObject("rules") ?: body
                val saved = bookEngine.savePronunciationMap(rules)
                sendJson(out, JSONObject().put("ok", true).put("pronunciation", saved))
                return
            }
            "/api/cache/clear" -> {
                val res = bookEngine.clearCache()
                sendJson(out, JSONObject().put("ok", true).put("deleted", res.optInt("deleted")).put("cache_stats", bookEngine.getCacheStats()))
                return
            }
            "/api/tts/test" -> {
                val draftCfg = bookEngine.loadConfig()
                val patch = JSONObject()
                val keys = body.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!k.endsWith("_api_key")) patch.put(k, body.get(k))
                }
                bookEngine.applyConfigFields(draftCfg, patch)
                val draftSec = bookEngine.loadSecrets()
                for ((k, clearFlag) in listOf(
                    "minimax_api_key" to "clear_minimax_key",
                    "siliconflow_api_key" to "clear_siliconflow_key",
                    "custom_api_key" to "clear_custom_key",
                )) {
                    if (body.optBoolean(clearFlag, false)) {
                        draftSec[k] = ""
                    } else if (body.optString(k, "").isNotBlank()) {
                        draftSec[k] = body.optString(k).trim()
                    }
                }
                val sample = body.optString("text", "").ifBlank { "清风徐来，水波不兴。当前音源连接成功，可以开始听书啦。" }
                val (ctype, audioBytes) = ttsEngine.synthesizeTestAudio(draftCfg, draftSec, sample)
                sendResponse(out, 200, "OK", ctype, audioBytes)
                return
            }
            "/api/player/play" -> {
                val bId = body.optString("book_id", "")
                val ch = body.optInt("chapter_index", 0)
                val pa = body.optInt("para_index", 0)
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_PLAY_AT) {
                    putExtra(AudioPlaybackService.EXTRA_BOOK_ID, bId)
                    putExtra(AudioPlaybackService.EXTRA_CHAPTER_INDEX, ch)
                    putExtra(AudioPlaybackService.EXTRA_PARA_INDEX, pa)
                }
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/player/toggle" -> {
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_TOGGLE)
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/player/pause" -> {
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_PAUSE)
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/player/prev" -> {
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_PREV)
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/player/next" -> {
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_NEXT)
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/player/sleep" -> {
                val mode = body.optString("mode", "off")
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_SET_SLEEP) {
                    putExtra(AudioPlaybackService.EXTRA_SLEEP_MODE, mode)
                }
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/player/volume" -> {
                val vol = body.optDouble("volume", 1.0).coerceIn(0.0, 1.0).toFloat()
                if (body.optBoolean("persist", false)) {
                    bookEngine.saveConfig(JSONObject().put("volume", vol.toDouble()))
                }
                AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_SET_VOLUME) {
                    putExtra(AudioPlaybackService.EXTRA_VOLUME, vol)
                }
                sendJson(out, JSONObject().put("ok", true).put("volume", vol.toDouble()))
                return
            }
            "/api/native/pick-book" -> {
                onPickBook()
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/native/export-notes" -> {
                val bId = body.optString("book_id", "")
                if (bId.isBlank()) throw BookToolException("请先选择一本书。")
                onExportNotes(bId)
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/update/check" -> {
                val repo = if (body.has("github_repo")) body.optString("github_repo", "") else null
                val proxy = if (body.has("github_proxy")) body.optString("github_proxy", "") else null
                val res = appUpdater.checkLatestRelease(repo, proxy)
                sendJson(out, res.put("ok", true))
                return
            }
            "/api/update/download" -> {
                val proxy = if (body.has("github_proxy")) body.optString("github_proxy", "") else null
                appUpdater.startDownloadAndInstall(proxy)
                sendJson(out, appUpdater.snapshotJson().put("ok", true))
                return
            }
            "/api/update/install" -> {
                appUpdater.triggerInstallReadyApk()
                sendJson(out, JSONObject().put("ok", true))
                return
            }
            "/api/update/cancel" -> {
                appUpdater.cancelDownload()
                sendJson(out, appUpdater.snapshotJson().put("ok", true))
                return
            }
        }

        BOOK_PROGRESS_RE.matchEntire(path)?.let { m ->
            val bId = m.groupValues[1]
            val ch = body.optInt("chapter_index", 0)
            val pa = body.optInt("para_index", 0)
            val updated = bookEngine.saveProgress(bId, ch, pa)
            AudioPlaybackService.sendCommand(context, AudioPlaybackService.ACTION_SYNC_LOCATION) {
                putExtra(AudioPlaybackService.EXTRA_BOOK_ID, bId)
                putExtra(AudioPlaybackService.EXTRA_CHAPTER_INDEX, ch)
                putExtra(AudioPlaybackService.EXTRA_PARA_INDEX, pa)
            }
            sendJson(out, JSONObject().put("ok", true).put("book", updated))
            return
        }

        BOOK_DELETE_RE.matchEntire(path)?.let { m ->
            val books = bookEngine.deleteBook(m.groupValues[1])
            sendJson(out, JSONObject().put("ok", true).put("books", books))
            return
        }

        BOOK_BM_TOGGLE_RE.matchEntire(path)?.let { m ->
            val res = bookEngine.toggleBookmark(m.groupValues[1], body.optInt("chapter_index", 0), body.optInt("para_index", 0))
            sendJson(out, res.put("ok", true))
            return
        }

        BOOK_BM_DELETE_RE.matchEntire(path)?.let { m ->
            val notes = bookEngine.deleteBookmark(m.groupValues[1], body.optString("id", ""))
            sendJson(out, JSONObject().put("ok", true).put("notes", notes))
            return
        }

        BOOK_HL_UPSERT_RE.matchEntire(path)?.let { m ->
            val res = bookEngine.upsertHighlight(
                bookId = m.groupValues[1],
                chapterIndex = body.optInt("chapter_index", 0),
                paraIndex = body.optInt("para_index", 0),
                start = body.optInt("start", 0),
                end = body.optInt("end", 0),
                color = body.optString("color", "gold"),
                note = body.optString("note", ""),
                highlightId = body.optString("id", "").ifBlank { null },
            )
            sendJson(out, res.put("ok", true))
            return
        }

        BOOK_HL_DELETE_RE.matchEntire(path)?.let { m ->
            val notes = bookEngine.deleteHighlight(m.groupValues[1], body.optString("id", ""))
            sendJson(out, JSONObject().put("ok", true).put("notes", notes))
            return
        }

        sendJson(out, JSONObject().put("error", "未知接口：$path"), 404)
    }
}
