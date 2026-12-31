package com.duokanaudio.reader

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TtsEngine(
    private val context: Context,
    private val engine: BookEngine,
) {
    private val keyLocks = ConcurrentHashMap<String, Any>()
    private val ttsLock = Any()

    @Volatile
    private var androidTts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    @Volatile
    private var ttsInitLatch = CountDownLatch(1)

    private val pendingSyntheses = ConcurrentHashMap<String, SynthesisCallback>()

    private data class SynthesisCallback(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var ok: Boolean = false,
        @Volatile var errorMsg: String = "",
    )

    init {
        initAndroidTts()
    }

    private fun initAndroidTts() {
        val latch = CountDownLatch(1)
        ttsInitLatch = latch
        try {
            androidTts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = (status == TextToSpeech.SUCCESS)
                if (ttsReady) {
                    try {
                        androidTts?.language = Locale.SIMPLIFIED_CHINESE
                        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {
                                utteranceId?.let { id ->
                                    pendingSyntheses.remove(id)?.let { cb ->
                                        cb.ok = true
                                        cb.latch.countDown()
                                    }
                                }
                            }

                            @Deprecated("Required by Android TextToSpeech API")
                            override fun onError(utteranceId: String?) = onError(utteranceId, -1)

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                utteranceId?.let { id ->
                                    pendingSyntheses.remove(id)?.let { cb ->
                                        cb.ok = false
                                        cb.errorMsg = "手机系统语音错误（代码 $errorCode）"
                                        cb.latch.countDown()
                                    }
                                }
                            }
                        })
                    } catch (_: Exception) {
                    }
                }
                latch.countDown()
            }
        } catch (_: Exception) {
            ttsReady = false
            latch.countDown()
        }
    }

    fun listSystemChineseVoices(): List<Pair<String, String>> {
        ttsInitLatch.await(1500, TimeUnit.MILLISECONDS)
        val tts = androidTts ?: return emptyList()
        if (!ttsReady) return emptyList()
        return try {
            val voices = tts.voices ?: return emptyList()
            voices
                .filter { v -> v.locale.language.equals("zh", ignoreCase = true) && !v.isNetworkConnectionRequired }
                .sortedBy { it.name }
                .take(12)
                .mapIndexed { idx, v ->
                    val region = when (v.locale.country.uppercase(Locale.ROOT)) {
                        "TW" -> "台湾"
                        "HK" -> "粤语"
                        else -> "普通话"
                    }
                    v.name to "系统语音 ${idx + 1} · $region"
                }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun validateHttpUrl(url: String, label: String): String {
        val clean = url.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) {
            throw BookToolException("${label}地址无效，必须以 http:// 或 https:// 开头。")
        }
        return clean
    }

    private fun httpPostJson(
        urlStr: String,
        headers: Map<String, String>,
        payload: JSONObject,
        providerLabel: String,
        timeoutMs: Int = 45000,
    ): Pair<String, ByteArray> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "DuokanAudioAndroid/1.0")
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        try {
            val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val ctype = conn.contentType ?: ""
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code !in 200..299) {
                var detail = String(respBytes, Charsets.UTF_8).trim().take(220)
                try {
                    val parsed = JSONObject(detail)
                    val errObj = parsed.optJSONObject("error")
                    val baseObj = parsed.optJSONObject("base_resp")
                    val msg = parsed.optString("message").ifBlank {
                        errObj?.optString("message").orEmpty().ifBlank {
                            parsed.optString("error").ifBlank { baseObj?.optString("status_msg").orEmpty() }
                        }
                    }
                    if (msg.isNotBlank()) detail = msg.take(220)
                } catch (_: Exception) {
                }
                val hint = when (code) {
                    401 -> "（请检查 API Key 是否填对）"
                    402, 403 -> "（可能是余额不足或无该模型权限）"
                    429 -> "（请求过快触发限流，请稍后再试）"
                    else -> ""
                }
                throw BookToolException("${providerLabel}请求失败（HTTP $code）$hint：${detail.ifBlank { conn.responseMessage ?: "未知错误" }}")
            }
            return ctype to respBytes
        } catch (e: BookToolException) {
            throw e
        } catch (e: Exception) {
            throw BookToolException("连接${providerLabel}失败（请检查手机网络或接口地址）：${e.message}")
        } finally {
            conn.disconnect()
        }
    }

    private fun decodeHexBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) throw BookToolException("MiniMax 返回的音频十六进制长度异常。")
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            val hi = Character.digit(clean[i], 16)
            val lo = Character.digit(clean[i + 1], 16)
            if (hi == -1 || lo == -1) throw BookToolException("MiniMax 返回的音频数据解析失败。")
            out[i / 2] = ((hi shl 4) + lo).toByte()
            i += 2
        }
        return out
    }

    private fun resolveSiliconFlowVoice(model: String, selectedVoice: String, customVoice: String): String {
        if (customVoice.isNotBlank()) return customVoice.trim()
        val v = selectedVoice.trim().ifEmpty { "FunAudioLLM/CosyVoice2-0.5B:anna" }
        if (v.startsWith("speech:")) return v
        if (':' in v) {
            val prefix = v.substringBefore(':')
            val shortName = v.substringAfter(':')
            if (prefix == "FunAudioLLM/CosyVoice2-0.5B" && model.isNotBlank() && model != prefix) {
                return "$model:$shortName"
            }
            return v
        }
        return if (model.isNotBlank()) "$model:$v" else v
    }

    private fun synthSiliconFlow(spoken: String, cfg: JSONObject, apiKey: String, voice: String, speed: Double): ByteArray {
        if (apiKey.isBlank()) {
            throw BookToolException("请先点底部「音源」填入硅基流动 API Key，或切回「手机离线免费」听书。")
        }
        val url = validateHttpUrl(cfg.optString("siliconflow_base_url", "https://api.siliconflow.cn/v1/audio/speech"), "硅基流动接口")
        val model = cfg.optString("siliconflow_model", "FunAudioLLM/CosyVoice2-0.5B").trim()
        val effVoice = resolveSiliconFlowVoice(model, voice, cfg.optString("siliconflow_custom_voice", ""))
        val spd = speed.coerceIn(0.25, 4.0)

        val payload = JSONObject()
            .put("model", model)
            .put("input", spoken)
            .put("voice", effVoice)
            .put("response_format", "mp3")
            .put("sample_rate", 32000)
            .put("stream", false)
            .put("speed", spd)

        val (ctype, raw) = httpPostJson(url, mapOf("Authorization" to "Bearer ${apiKey.trim()}"), payload, "硅基流动语音")
        if (ctype.lowercase(Locale.ROOT).contains("application/json") || (raw.isNotEmpty() && raw[0] == '{'.code.toByte())) {
            throw BookToolException("硅基流动语音返回错误：${String(raw, Charsets.UTF_8).take(200)}")
        }
        if (raw.size < 128) throw BookToolException("硅基流动返回了空音频，请检查音色或模型名称。")
        return raw
    }

    private fun synthMiniMax(spoken: String, cfg: JSONObject, apiKey: String, voice: String, speed: Double): ByteArray {
        if (apiKey.isBlank()) {
            throw BookToolException("请先点底部「音源」填入 MiniMax API Key，或切回「手机离线免费」听书。")
        }
        val baseUrl = validateHttpUrl(cfg.optString("minimax_base_url", "https://api.minimaxi.com/v1/t2a_v2"), "MiniMax 接口")
        val groupId = cfg.optString("minimax_group_id", "").trim()
        val url = if (groupId.isNotEmpty() && !baseUrl.contains("GroupId=")) {
            val sep = if ('?' in baseUrl) "&" else "?"
            "$baseUrl${sep}GroupId=${URLEncoder.encode(groupId, "UTF-8")}"
        } else baseUrl

        val model = cfg.optString("minimax_model", "speech-2.8-hd").trim()
        val effVoice = cfg.optString("minimax_custom_voice", "").trim()
            .ifEmpty { voice.trim().ifEmpty { "audiobook_male_1" } }
        val emotion = cfg.optString("minimax_emotion", "").trim()
        val spd = speed.coerceIn(0.5, 2.0)

        val voiceSetting = JSONObject()
            .put("voice_id", effVoice)
            .put("speed", spd)
            .put("vol", 1.0)
            .put("pitch", 0)
        if (emotion.isNotEmpty()) voiceSetting.put("emotion", emotion)

        val audioSetting = JSONObject()
            .put("sample_rate", 32000)
            .put("bitrate", 128000)
            .put("format", "mp3")
            .put("channel", 1)

        val payload = JSONObject()
            .put("model", model)
            .put("text", spoken)
            .put("stream", false)
            .put("output_format", "hex")
            .put("voice_setting", voiceSetting)
            .put("audio_setting", audioSetting)

        val (_, raw) = httpPostJson(url, mapOf("Authorization" to "Bearer ${apiKey.trim()}"), payload, "MiniMax 海螺语音")
        val json = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (_: Exception) {
            throw BookToolException("MiniMax 返回格式异常（非 JSON）。")
        }

        val baseResp = json.optJSONObject("base_resp")
        if (baseResp != null) {
            val code = baseResp.optInt("status_code", 0)
            if (code != 0) {
                val msg = baseResp.optString("status_msg", "未知错误")
                val hint = when (code) {
                    1004, 2049 -> "（请检查 API Key 或 GroupId）"
                    1008 -> "（账号余额不足）"
                    else -> ""
                }
                throw BookToolException("MiniMax 合成失败（错误码 $code）$hint：$msg")
            }
        }

        val audioField = json.optJSONObject("data")?.optString("audio", "").orEmpty().trim()
        if (audioField.isEmpty()) throw BookToolException("MiniMax 未返回音频数据。")

        val audioBytes = if (audioField.startsWith("http://", true) || audioField.startsWith("https://", true)) {
            val c = URL(audioField).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.inputStream.use { it.readBytes() }
            } finally {
                c.disconnect()
            }
        } else {
            decodeHexBytes(audioField)
        }
        if (audioBytes.size < 128) throw BookToolException("MiniMax 返回的音频内容为空。")
        return audioBytes
    }

    private fun synthOpenAiCompat(spoken: String, cfg: JSONObject, apiKey: String, voice: String, speed: Double): ByteArray {
        val url = validateHttpUrl(cfg.optString("custom_base_url", ""), "自定义语音接口")
        val model = cfg.optString("custom_model", "tts-1").trim()
        val effVoice = voice.trim().ifEmpty { cfg.optString("custom_voice", "alloy").trim() }
        val spd = speed.coerceIn(0.25, 4.0)

        val headers = mutableMapOf<String, String>()
        if (apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${apiKey.trim()}"

        val payload = JSONObject()
            .put("model", model)
            .put("input", spoken)
            .put("voice", effVoice)
            .put("response_format", "mp3")
            .put("speed", spd)

        val (ctype, raw) = httpPostJson(url, headers, payload, "自定义语音接口")
        if (ctype.lowercase(Locale.ROOT).contains("application/json") || (raw.isNotEmpty() && raw[0] == '{'.code.toByte())) {
            throw BookToolException("自定义语音接口返回错误：${String(raw, Charsets.UTF_8).take(200)}")
        }
        if (raw.size < 128) throw BookToolException("自定义语音接口返回了空音频。")
        return raw
    }

    private fun synthAndroidSystemTtsToFile(spoken: String, voiceId: String, speed: Double, outWav: File) {
        ttsInitLatch.await(4000, TimeUnit.MILLISECONDS)
        synchronized(ttsLock) {
            val tts = androidTts
            if (tts == null || !ttsReady) {
                throw BookToolException("手机系统语音引擎尚未就绪，请检查系统设置「无障碍 / 文字转语音」是否启用了中文语音引擎，或切换到 MiniMax / 硅基流动音源。")
            }
            tts.setSpeechRate(speed.toFloat().coerceIn(0.7f, 2.0f))
            if (voiceId.isNotBlank() && voiceId != "system_default") {
                try {
                    val match = tts.voices?.firstOrNull { it.name == voiceId }
                    if (match != null) tts.voice = match else tts.language = Locale.SIMPLIFIED_CHINESE
                } catch (_: Exception) {
                    tts.language = Locale.SIMPLIFIED_CHINESE
                }
            } else {
                tts.language = Locale.SIMPLIFIED_CHINESE
            }

            val uttId = "syn_${System.nanoTime()}"
            val cb = SynthesisCallback()
            pendingSyntheses[uttId] = cb
            val params = Bundle()
            val res = tts.synthesizeToFile(spoken, params, outWav, uttId)
            if (res != TextToSpeech.SUCCESS) {
                pendingSyntheses.remove(uttId)
                throw BookToolException("手机系统语音合成调用失败（请检查系统 TTS 中文语音包是否安装）。")
            }
            val finished = cb.latch.await(25, TimeUnit.SECONDS)
            pendingSyntheses.remove(uttId)
            if (!finished) {
                throw BookToolException("手机系统语音合成超时，请稍后再试。")
            }
            if (!cb.ok || !outWav.exists() || outWav.length() < 64) {
                throw BookToolException(cb.errorMsg.ifBlank { "手机系统语音未生成有效音频（部分手机需在系统设置中下载中文离线语音包）。" })
            }
            applyWavEdgeFades(outWav)
        }
    }

    /**
     * 对 16-bit PCM WAV 首尾做极短淡入（15ms）淡出（45ms），彻底消除切段时的咔哒/摩擦音。
     */
    private fun applyWavEdgeFades(wavFile: File) {
        try {
            val bytes = wavFile.readBytes()
            if (bytes.size < 44) return
            if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return

            fun readU16LE(off: Int): Int =
                (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
            fun readU32LE(off: Int): Int =
                (bytes[off].toInt() and 0xFF) or
                    ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[off + 3].toInt() and 0xFF) shl 24)

            var pos = 12
            var channels = 1
            var sampleRate = 22050
            var bitsPerSample = 16
            var dataOffset = -1
            var dataSize = 0

            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val sz = readU32LE(pos + 4)
                val body = pos + 8
                if (sz < 0 || body + sz > bytes.size) break
                if (id == "fmt " && sz >= 16) {
                    val audioFmt = readU16LE(body)
                    if (audioFmt != 1) return // 仅处理 PCM
                    channels = maxOf(1, readU16LE(body + 2))
                    sampleRate = maxOf(8000, readU32LE(body + 4))
                    bitsPerSample = readU16LE(body + 14)
                } else if (id == "data") {
                    dataOffset = body
                    dataSize = sz
                    break
                }
                pos = body + sz + (sz and 1)
            }
            if (bitsPerSample != 16 || dataOffset < 0 || dataSize < 4) return

            val bytesPerFrame = channels * 2
            val totalFrames = dataSize / bytesPerFrame
            if (totalFrames < 10) return

            val fadeInFrames = minOf(totalFrames / 4, (sampleRate * 15) / 1000)
            val fadeOutFrames = minOf(totalFrames / 3, (sampleRate * 45) / 1000)

            fun scaleFrame(frameIdx: Int, factor: Double) {
                val base = dataOffset + frameIdx * bytesPerFrame
                for (c in 0 until channels) {
                    val off = base + c * 2
                    val lo = bytes[off].toInt() and 0xFF
                    val hi = bytes[off + 1].toInt()
                    val sample = (hi shl 8) or lo
                    val scaled = (sample * factor).toInt().coerceIn(-32768, 32767)
                    bytes[off] = (scaled and 0xFF).toByte()
                    bytes[off + 1] = ((scaled shr 8) and 0xFF).toByte()
                }
            }

            for (i in 0 until fadeInFrames) {
                scaleFrame(i, i.toDouble() / maxOf(1, fadeInFrames))
            }
            for (i in 0 until fadeOutFrames) {
                val fIdx = totalFrames - 1 - i
                scaleFrame(fIdx, i.toDouble() / maxOf(1, fadeOutFrames))
            }
            wavFile.writeBytes(bytes)
        } catch (_: Exception) {
        }
    }

    /**
     * 合成并缓存单段朗读音频，返回本地缓存文件（.mp3 或 .wav）。
     */
    fun synthesizeToCachedFile(
        rawText: String,
        cfg: JSONObject = engine.loadConfig(),
        secrets: Map<String, String> = engine.loadSecrets(),
    ): File {
        val spoken = engine.applyPronunciation(rawText.trim())
        if (spoken.isEmpty()) throw BookToolException("该段落没有可朗读的文字。")

        val provider = cfg.optString("provider", "system")
        val voice = BookEngine.getActiveVoice(cfg)
        val speed = cfg.optDouble("speed", 1.0)
        val model = when (provider) {
            "minimax" -> cfg.optString("minimax_model", "speech-2.8-hd")
            "siliconflow" -> cfg.optString("siliconflow_model", "FunAudioLLM/CosyVoice2-0.5B")
            "openai_compat" -> cfg.optString("custom_model", "tts-1")
            else -> "android_tts"
        }
        val emotion = if (provider == "minimax") cfg.optString("minimax_emotion", "") else ""
        val ext = if (provider == "system") "wav" else "mp3"
        val keySeed = "$provider|$model|$voice|$emotion|${"%.2f".format(Locale.ROOT, speed)}|$spoken"
        val key = BookEngine.sha256Hex(keySeed).take(24)

        val cacheFile = File(engine.cacheDir, "$key.$ext")
        val lock = keyLocks.computeIfAbsent(key) { Any() }

        synchronized(lock) {
            if (cacheFile.exists() && cacheFile.length() > 128) return cacheFile
            engine.cacheDir.mkdirs()
            val tmpFile = File(engine.cacheDir, "$key.tmp.${Thread.currentThread().id}.$ext")
            try {
                when (provider) {
                    "system" -> synthAndroidSystemTtsToFile(spoken, voice, speed, tmpFile)
                    "minimax" -> tmpFile.writeBytes(
                        synthMiniMax(spoken, cfg, secrets["minimax_api_key"].orEmpty(), voice, speed)
                    )
                    "siliconflow" -> tmpFile.writeBytes(
                        synthSiliconFlow(spoken, cfg, secrets["siliconflow_api_key"].orEmpty(), voice, speed)
                    )
                    "openai_compat" -> tmpFile.writeBytes(
                        synthOpenAiCompat(spoken, cfg, secrets["custom_api_key"].orEmpty(), voice, speed)
                    )
                    else -> throw BookToolException("不支持的语音音源：$provider")
                }
                if (cacheFile.exists()) cacheFile.delete()
                if (!tmpFile.renameTo(cacheFile)) {
                    tmpFile.copyTo(cacheFile, overwrite = true)
                    tmpFile.delete()
                }
                return cacheFile
            } finally {
                if (tmpFile.exists()) tmpFile.delete()
            }
        }
    }

    fun synthesizeTestAudio(
        draftCfg: JSONObject,
        draftSecrets: Map<String, String>,
        sampleText: String = "清风徐来，水波不兴。当前音源连接成功，可以开始听书啦。",
    ): Pair<String, ByteArray> {
        val provider = draftCfg.optString("provider", "system")
        val voice = BookEngine.getActiveVoice(draftCfg)
        val speed = draftCfg.optDouble("speed", 1.0)
        return when (provider) {
            "system" -> {
                val tmp = File(context.cacheDir, "tts_test_${System.nanoTime()}.wav")
                try {
                    synthAndroidSystemTtsToFile(sampleText, voice, speed, tmp)
                    "audio/wav" to tmp.readBytes()
                } finally {
                    tmp.delete()
                }
            }
            "minimax" -> "audio/mpeg" to synthMiniMax(
                sampleText, draftCfg, draftSecrets["minimax_api_key"].orEmpty(), voice, speed
            )
            "siliconflow" -> "audio/mpeg" to synthSiliconFlow(
                sampleText, draftCfg, draftSecrets["siliconflow_api_key"].orEmpty(), voice, speed
            )
            "openai_compat" -> "audio/mpeg" to synthOpenAiCompat(
                sampleText, draftCfg, draftSecrets["custom_api_key"].orEmpty(), voice, speed
            )
            else -> throw BookToolException("不支持的语音音源：$provider")
        }
    }
}
