package com.duokanaudio.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import androidx.media.app.NotificationCompat.MediaStyle
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object AppCore {
    @Volatile
    private var bookEngine: BookEngine? = null
    @Volatile
    private var ttsEngine: TtsEngine? = null

    fun getBookEngine(context: Context): BookEngine {
        return bookEngine ?: synchronized(this) {
            bookEngine ?: BookEngine(context.applicationContext.filesDir).also { bookEngine = it }
        }
    }

    fun getTtsEngine(context: Context): TtsEngine {
        return ttsEngine ?: synchronized(this) {
            ttsEngine ?: TtsEngine(context.applicationContext, getBookEngine(context)).also { ttsEngine = it }
        }
    }
}

class AudioPlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "duokan_audio_playback"
        const val NOTIF_ID = 8771

        const val ACTION_PLAY_AT = "com.duokanaudio.reader.ACTION_PLAY_AT"
        const val ACTION_TOGGLE = "com.duokanaudio.reader.ACTION_TOGGLE"
        const val ACTION_PAUSE = "com.duokanaudio.reader.ACTION_PAUSE"
        const val ACTION_PREV = "com.duokanaudio.reader.ACTION_PREV"
        const val ACTION_NEXT = "com.duokanaudio.reader.ACTION_NEXT"
        const val ACTION_STOP = "com.duokanaudio.reader.ACTION_STOP"
        const val ACTION_SET_SLEEP = "com.duokanaudio.reader.ACTION_SET_SLEEP"
        const val ACTION_SET_VOLUME = "com.duokanaudio.reader.ACTION_SET_VOLUME"
        const val ACTION_SYNC_LOCATION = "com.duokanaudio.reader.ACTION_SYNC_LOCATION"

        const val EXTRA_BOOK_ID = "book_id"
        const val EXTRA_CHAPTER_INDEX = "chapter_index"
        const val EXTRA_PARA_INDEX = "para_index"
        const val EXTRA_SLEEP_MODE = "sleep_mode"
        const val EXTRA_VOLUME = "volume"

        private val stateLock = Any()
        @Volatile var playing: Boolean = false
        @Volatile var loading: Boolean = false
        @Volatile var bookId: String = ""
        @Volatile var bookTitle: String = ""
        @Volatile var chapterIndex: Int = 0
        @Volatile var chapterTitle: String = ""
        @Volatile var paraIndex: Int = 0
        @Volatile var batchStartIdx: Int = 0
        @Volatile var batchEndIdx: Int = 0
        @Volatile var totalParas: Int = 0
        @Volatile var totalChapters: Int = 0
        @Volatile var sleepMode: String = "off"
        @Volatile var sleepDeadlineMs: Long = 0L
        @Volatile var currentVolume: Float = 1.0f
        @Volatile var lastError: String = ""
        @Volatile var statusSeq: Long = 1L

        fun snapshotJson(cfg: JSONObject): JSONObject = synchronized(stateLock) {
            val remSec = if (sleepDeadlineMs > 0L) {
                maxOf(0L, (sleepDeadlineMs - System.currentTimeMillis()) / 1000L)
            } else 0L
            val vol = cfg.optDouble("volume", currentVolume.toDouble()).coerceIn(0.0, 1.0)
            JSONObject()
                .put("playing", playing)
                .put("loading", loading)
                .put("book_id", bookId)
                .put("book_title", bookTitle)
                .put("chapter_index", chapterIndex)
                .put("chapter_title", chapterTitle)
                .put("para_index", paraIndex)
                .put("batch_start", batchStartIdx)
                .put("batch_end", batchEndIdx)
                .put("total_paras", totalParas)
                .put("total_chapters", totalChapters)
                .put("sleep_mode", sleepMode)
                .put("sleep_remaining_sec", remSec)
                .put("volume", vol)
                .put("provider", cfg.optString("provider", "system"))
                .put("error", lastError)
                .put("seq", statusSeq)
        }

        fun sendCommand(context: Context, action: String, extras: (Intent.() -> Unit)? = null) {
            val intent = Intent(context.applicationContext, AudioPlaybackService::class.java).apply {
                this.action = action
                extras?.invoke(this)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && action == ACTION_PLAY_AT) {
                    context.applicationContext.startForegroundService(intent)
                } else {
                    context.applicationContext.startService(intent)
                }
            } catch (_: Exception) {
                try {
                    context.applicationContext.startService(intent)
                } catch (_: Exception) {
                }
            }
        }
    }

    private lateinit var bookEngine: BookEngine
    private lateinit var ttsEngine: TtsEngine
    private lateinit var audioManager: AudioManager
    private var mediaSession: MediaSessionCompat? = null
    private var mediaPlayer: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequestCompat? = null

    private val playerLock = Any()
    private val playExecutor = Executors.newSingleThreadExecutor()
    private val prefetchExecutor = Executors.newFixedThreadPool(2)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var sleepFuture: ScheduledFuture<*>? = null
    private var nextParaFuture: ScheduledFuture<*>? = null
    private var batchTrackFuture: ScheduledFuture<*>? = null
    private val fadeFutures = mutableListOf<ScheduledFuture<*>>()
    private val playToken = AtomicLong(0L)
    private var isForeground = false
    private var hasAudioFocus = false
    @Volatile
    private var isFadingOut = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> pausePlayback()
        }
    }

    override fun onCreate() {
        super.onCreate()
        bookEngine = AppCore.getBookEngine(this)
        ttsEngine = AppCore.getTtsEngine(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        currentVolume = bookEngine.loadConfig().optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        createNotificationChannel()
        initMediaSession()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_AT -> {
                val bId = intent.getStringExtra(EXTRA_BOOK_ID).orEmpty()
                val ch = intent.getIntExtra(EXTRA_CHAPTER_INDEX, 0)
                val pa = intent.getIntExtra(EXTRA_PARA_INDEX, 0)
                if (bId.isNotEmpty()) {
                    startPlayAt(bId, ch, pa)
                }
            }
            ACTION_TOGGLE -> togglePlayback()
            ACTION_PAUSE -> pausePlayback()
            ACTION_PREV -> stepParagraph(-1)
            ACTION_NEXT -> stepParagraph(1)
            ACTION_STOP -> stopCompletely()
            ACTION_SET_SLEEP -> {
                val mode = intent.getStringExtra(EXTRA_SLEEP_MODE).orEmpty().ifEmpty { "off" }
                applySleepMode(mode)
            }
            ACTION_SET_VOLUME -> {
                val vol = intent.getFloatExtra(EXTRA_VOLUME, currentVolume).coerceIn(0f, 1f)
                setAppVolume(vol)
            }
            ACTION_SYNC_LOCATION -> {
                val bId = intent.getStringExtra(EXTRA_BOOK_ID).orEmpty()
                val ch = intent.getIntExtra(EXTRA_CHAPTER_INDEX, 0)
                val pa = intent.getIntExtra(EXTRA_PARA_INDEX, 0)
                if (!playing && bId.isNotEmpty()) {
                    synchronized(stateLock) {
                        bookId = bId
                        chapterIndex = ch
                        paraIndex = pa
                        statusSeq += 1
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCompletely()
        playExecutor.shutdownNow()
        prefetchExecutor.shutdownNow()
        scheduler.shutdownNow()
        mediaSession?.release()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "听书播放控制",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "锁屏与通知栏听书播控"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "DuokanAudioSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = togglePlayback()
                override fun onPause() = pausePlayback()
                override fun onSkipToNext() = stepParagraph(1)
                override fun onSkipToPrevious() = stepParagraph(-1)
                override fun onStop() = stopCompletely()
            })
            isActive = true
        }
    }

    private fun requestAudioFocusOnce(): Boolean {
        if (hasAudioFocus) return true
        val req = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributesCompat.Builder()
                    .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        focusRequest = req
        val granted = AudioManagerCompat.requestAudioFocus(audioManager, req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = granted
        return granted
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        hasAudioFocus = false
        try {
            focusRequest?.let { AudioManagerCompat.abandonAudioFocusRequest(audioManager, it) }
        } catch (_: Exception) {
        }
    }

    private fun effectiveGain(vol: Float = currentVolume): Float {
        val v = vol.coerceIn(0f, 1f).toDouble()
        return Math.pow(v, 1.5).toFloat()
    }

    private fun cancelScheduledAudioTasks() {
        synchronized(playerLock) {
            nextParaFuture?.cancel(false)
            nextParaFuture = null
            batchTrackFuture?.cancel(false)
            batchTrackFuture = null
            fadeFutures.forEach { it.cancel(false) }
            fadeFutures.clear()
            isFadingOut = false
        }
    }

    private fun setAppVolume(vol: Float) {
        currentVolume = vol.coerceIn(0f, 1f)
        synchronized(stateLock) { statusSeq += 1 }
        val gain = effectiveGain(currentVolume)
        synchronized(playerLock) {
            if (!isFadingOut) {
                try {
                    mediaPlayer?.setVolume(gain, gain)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun resetOrReleasePlayer(destroy: Boolean) {
        cancelScheduledAudioTasks()
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return
            try {
                if (mp.isPlaying) {
                    mp.setVolume(0f, 0f)
                    mp.pause()
                }
            } catch (_: Exception) {
            }
            if (destroy) {
                try {
                    mp.release()
                } catch (_: Exception) {
                }
                mediaPlayer = null
            } else {
                try {
                    mp.reset()
                } catch (_: Exception) {
                    try {
                        mp.release()
                    } catch (_: Exception) {
                    }
                    mediaPlayer = null
                }
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DuokanAudio::PlaybackLock")
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun servicePi(action: String, reqCode: Int): PendingIntent {
            val i = Intent(this, AudioPlaybackService::class.java).setAction(action)
            return PendingIntent.getService(
                this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val title = bookTitle.ifEmpty { "极简听书台" }
        val subtitle = when {
            loading -> "$chapterTitle · 正在合成第 ${paraIndex + 1}/$totalParas 段…"
            playing -> "$chapterTitle · 第 ${paraIndex + 1}/$totalParas 段"
            else -> "$chapterTitle · 已暂停"
        }

        val toggleIcon = if (playing) R.drawable.ic_notif_pause else R.drawable.ic_notif_play
        val toggleLabel = if (playing) "暂停" else "播放"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(contentPi)
            .setOngoing(playing || loading)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_notif_prev, "上一段", servicePi(ACTION_PREV, 1))
            .addAction(toggleIcon, toggleLabel, servicePi(ACTION_TOGGLE, 2))
            .addAction(R.drawable.ic_notif_next, "下一段", servicePi(ACTION_NEXT, 3))
            .addAction(R.drawable.ic_notif_close, "关闭", servicePi(ACTION_STOP, 4))
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun updateNotificationAndSession() {
        val stateCode = when {
            loading -> PlaybackStateCompat.STATE_BUFFERING
            playing -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP

        mediaSession?.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(stateCode, 0L, 1.0f)
                .build()
        )
        mediaSession?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapterTitle.ifEmpty { "极简听书台" })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, bookTitle.ifEmpty { "有声听书" })
                .build()
        )

        val notif = buildNotification()
        try {
            if (!isForeground && (playing || loading)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                isForeground = true
            } else if (isForeground) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMediaPlayer() {
        resetOrReleasePlayer(destroy = true)
    }

    private fun startPlayAt(bId: String, chIdx: Int, pIdx: Int) {
        val token = playToken.incrementAndGet()
        cancelScheduledAudioTasks()
        synchronized(stateLock) {
            lastError = ""
            bookId = bId
            chapterIndex = maxOf(0, chIdx)
            paraIndex = maxOf(0, pIdx)
            playing = true
            loading = true
            statusSeq += 1
        }
        acquireWakeLock()
        requestAudioFocusOnce()
        updateNotificationAndSession()

        playExecutor.submit {
            if (playToken.get() != token) return@submit
            // 复用同一个 MediaPlayer，只做 reset 而不反复销毁重建底层音轨，消除切段耳机电流/摩擦音
            resetOrReleasePlayer(destroy = false)
            try {
                val data = bookEngine.loadBookData(bId)
                val bTitle = data.optJSONObject("meta")?.optString("title").orEmpty().ifEmpty { "听书" }
                val chapters = data.optJSONArray("chapters")
                if (chapters == null || chapters.length() == 0) {
                    throw BookToolException("该书没有可朗读的正文。")
                }
                if (chIdx < 0 || chIdx >= chapters.length()) {
                    synchronized(stateLock) {
                        playing = false
                        loading = false
                        statusSeq += 1
                    }
                    releaseWakeLock()
                    updateNotificationAndSession()
                    return@submit
                }

                val chObj = chapters.getJSONObject(chIdx)
                val chTitle = chObj.optString("title", "第 ${chIdx + 1} 章")
                val paras = chObj.optJSONArray("paragraphs")
                if (paras == null || paras.length() == 0) {
                    startPlayAt(bId, chIdx + 1, 0)
                    return@submit
                }

                if (pIdx >= paras.length()) {
                    // 本章已播完
                    if (sleepMode == "chapter") {
                        applySleepMode("off")
                        pausePlayback()
                        return@submit
                    }
                    if (chIdx + 1 < chapters.length()) {
                        startPlayAt(bId, chIdx + 1, 0)
                    } else {
                        synchronized(stateLock) {
                            playing = false
                            loading = false
                            statusSeq += 1
                        }
                        releaseWakeLock()
                        updateNotificationAndSession()
                    }
                    return@submit
                }

                val safePara = pIdx.coerceIn(0, paras.length() - 1)
                val paraList = (0 until paras.length()).map { paras.optString(it) }
                val cfg = bookEngine.loadConfig()
                val secrets = bookEngine.loadSecrets()
                val batchChars = cfg.optInt("tts_batch_chars", 300)
                val batch = BookEngine.buildNarrationBatch(paraList, safePara, batchChars)
                    ?: throw BookToolException("该段落没有可朗读的文字。")

                synchronized(stateLock) {
                    bookTitle = bTitle
                    chapterTitle = chTitle
                    chapterIndex = chIdx
                    paraIndex = safePara
                    batchStartIdx = batch.startIdx
                    batchEndIdx = batch.endIdx
                    totalParas = paras.length()
                    totalChapters = chapters.length()
                    statusSeq += 1
                }
                try {
                    bookEngine.saveProgress(bId, chIdx, safePara)
                } catch (_: Exception) {
                }
                updateNotificationAndSession()

                val audioFile = ttsEngine.synthesizeToCachedFile(batch.text, cfg, secrets)
                if (playToken.get() != token) return@submit

                playFileOnMediaPlayer(audioFile, token, bId, chIdx, batch)

                // 后台按批预缓冲：免费离线语音预缓冲 2 批，在线按量接口仅预缓冲下 1 批省额度
                val aheadBatches = if (cfg.optString("provider", "system") == "system") 2 else 1
                var cursor = batch.endIdx + 1
                for (step in 1..aheadBatches) {
                    if (cursor >= paraList.size) break
                    val nextBatch = BookEngine.buildNarrationBatch(paraList, cursor, batchChars) ?: break
                    val nextText = nextBatch.text
                    cursor = nextBatch.endIdx + 1
                    prefetchExecutor.submit {
                        if (playToken.get() == token) {
                            try {
                                ttsEngine.synthesizeToCachedFile(nextText, cfg, secrets)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (playToken.get() != token) return@submit
                synchronized(stateLock) {
                    playing = false
                    loading = false
                    lastError = e.message ?: "语音合成或播放失败"
                    statusSeq += 1
                }
                releaseWakeLock()
                updateNotificationAndSession()
            }
        }
    }

    private fun playFileOnMediaPlayer(file: File, token: Long, bId: String, chIdx: Int, batch: NarrationBatch) {
        val durMs: Int
        synchronized(playerLock) {
            if (playToken.get() != token) return
            val mp = mediaPlayer ?: MediaPlayer().also { mediaPlayer = it }
            mp.reset()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                synchronized(playerLock) {
                    batchTrackFuture?.cancel(false)
                    batchTrackFuture = null
                    try {
                        it.setVolume(0f, 0f)
                    } catch (_: Exception) {
                    }
                    isFadingOut = false
                }
                if (playToken.get() == token && playing) {
                    // 段批之间留出 260ms 自然呼吸停顿，防止连续音轨首尾碰撞产生摩擦音
                    synchronized(playerLock) {
                        nextParaFuture?.cancel(false)
                        nextParaFuture = scheduler.schedule({
                            if (playToken.get() == token && playing) {
                                startPlayAt(bId, chIdx, batch.endIdx + 1)
                            }
                        }, 260L, TimeUnit.MILLISECONDS)
                    }
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                resetOrReleasePlayer(destroy = true)
                if (playToken.get() == token) {
                    synchronized(stateLock) {
                        playing = false
                        loading = false
                        lastError = "音频解码播放失败"
                        statusSeq += 1
                    }
                    abandonAudioFocus()
                    releaseWakeLock()
                    updateNotificationAndSession()
                }
                true
            }
            mp.prepare()
            durMs = mp.duration
            // 0 音量起播，紧接 24ms 平滑淡入，避免开段爆音
            mp.setVolume(0f, 0f)
            if (playToken.get() != token) return
            mp.start()
        }

        synchronized(stateLock) {
            loading = false
            playing = true
            statusSeq += 1
        }
        updateNotificationAndSession()

        // 1. 24ms 淡入（3 步）
        val fadeInSteps = 3
        synchronized(playerLock) {
            for (step in 1..fadeInSteps) {
                val frac = step.toFloat() / fadeInSteps
                val f = scheduler.schedule({
                    if (playToken.get() != token || !playing) return@schedule
                    synchronized(playerLock) {
                        if (!isFadingOut) {
                            val g = effectiveGain() * frac
                            try {
                                mediaPlayer?.setVolume(g, g)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }, (step * 8).toLong(), TimeUnit.MILLISECONDS)
                fadeFutures.add(f)
            }

            // 2. 段尾预淡出：复用统一淡出逻辑，提前 95ms 平滑拉低至 0
            scheduleTailFadeOut(token, durMs.toLong())

            // 3. 合并多段连读时，按字数比例实时推进当前高亮段与阅读进度
            if (batch.endIdx > batch.startIdx && durMs > 400) {
                batchTrackFuture?.cancel(false)
                batchTrackFuture = scheduler.scheduleAtFixedRate({
                    if (playToken.get() != token || !playing) return@scheduleAtFixedRate
                    val posMs = synchronized(playerLock) {
                        try {
                            mediaPlayer?.currentPosition ?: -1
                        } catch (_: Exception) {
                            -1
                        }
                    }
                    if (posMs < 0) return@scheduleAtFixedRate
                    val ratio = (posMs.toDouble() / durMs.toDouble()).coerceIn(0.0, 0.999)
                    val targetChar = ratio * batch.totalChars
                    var acc = 0
                    var estIdx = batch.startIdx
                    for (i in batch.charLengths.indices) {
                        acc += batch.charLengths[i]
                        if (targetChar <= acc) {
                            estIdx = batch.startIdx + i
                            break
                        }
                    }
                    if (estIdx != paraIndex) {
                        synchronized(stateLock) {
                            paraIndex = estIdx
                            statusSeq += 1
                        }
                        try {
                            bookEngine.saveProgress(bId, chIdx, estIdx)
                        } catch (_: Exception) {
                        }
                    }
                }, 450L, 450L, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun scheduleTailFadeOut(token: Long, remainingMs: Long) {
        if (remainingMs <= 220L) return
        val fadeOutStart = maxOf(80L, remainingMs - 95L)
        val fadeOutSteps = 5
        synchronized(playerLock) {
            for (step in 1..fadeOutSteps) {
                val frac = 1f - (step.toFloat() / fadeOutSteps)
                val f = scheduler.schedule({
                    if (playToken.get() != token || !playing) return@schedule
                    synchronized(playerLock) {
                        isFadingOut = true
                        val g = effectiveGain() * frac
                        try {
                            mediaPlayer?.setVolume(g, g)
                        } catch (_: Exception) {
                        }
                    }
                }, fadeOutStart + (step * 14).toLong(), TimeUnit.MILLISECONDS)
                fadeFutures.add(f)
            }
        }
    }

    private fun togglePlayback() {
        if (playing || loading) {
            pausePlayback()
            return
        }
        val token = playToken.incrementAndGet()
        var resumed = false
        var remainingMs = 0L
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    requestAudioFocusOnce()
                    acquireWakeLock()
                    val g = effectiveGain()
                    isFadingOut = false
                    mp.setVolume(g, g)
                    mp.start()
                    remainingMs = maxOf(0L, (mp.duration - mp.currentPosition).toLong())
                    resumed = true
                } catch (_: Exception) {
                    resumed = false
                }
            }
        }
        if (resumed) {
            synchronized(stateLock) {
                playing = true
                lastError = ""
                statusSeq += 1
            }
            scheduleTailFadeOut(token, remainingMs)
            updateNotificationAndSession()
            return
        }
        if (bookId.isNotEmpty()) {
            startPlayAt(bookId, chapterIndex, paraIndex)
        }
    }

    private fun pausePlayback() {
        playToken.incrementAndGet()
        cancelScheduledAudioTasks()
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    if (mp.isPlaying) {
                        mp.setVolume(0f, 0f)
                        mp.pause()
                    }
                } catch (_: Exception) {
                }
            }
        }
        synchronized(stateLock) {
            playing = false
            loading = false
            statusSeq += 1
        }
        abandonAudioFocus()
        releaseWakeLock()
        updateNotificationAndSession()
    }

    private fun stepParagraph(delta: Int) {
        if (bookId.isEmpty()) return
        val nextPara = maxOf(0, paraIndex + delta)
        startPlayAt(bookId, chapterIndex, nextPara)
    }

    private fun stopCompletely() {
        playToken.incrementAndGet()
        releaseMediaPlayer()
        sleepFuture?.cancel(false)
        sleepFuture = null
        synchronized(stateLock) {
            playing = false
            loading = false
            sleepMode = "off"
            sleepDeadlineMs = 0L
            statusSeq += 1
        }
        abandonAudioFocus()
        releaseWakeLock()
        if (isForeground) {
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            isForeground = false
        }
        stopSelf()
    }

    private fun applySleepMode(mode: String) {
        sleepFuture?.cancel(false)
        sleepFuture = null
        synchronized(stateLock) {
            sleepMode = mode
            sleepDeadlineMs = 0L
            statusSeq += 1
        }
        if (mode == "off" || mode == "chapter") return
        val mins = mode.toLongOrNull() ?: return
        val delayMs = mins * 60_000L
        synchronized(stateLock) {
            sleepDeadlineMs = System.currentTimeMillis() + delayMs
            statusSeq += 1
        }
        sleepFuture = scheduler.schedule({
            synchronized(stateLock) {
                sleepMode = "off"
                sleepDeadlineMs = 0L
                statusSeq += 1
            }
            pausePlayback()
        }, delayMs, TimeUnit.MILLISECONDS)
    }
}
