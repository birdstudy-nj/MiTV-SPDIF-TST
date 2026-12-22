package com.mytv.player

import android.app.Activity
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class PlayerActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var shortcut: ShortcutItem
    private lateinit var filePath: String
    private lateinit var fileName: String
    private var fileSize: Long = 0L

    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var topTelemetryBar: TextView
    private lateinit var alertBanner: TextView
    private lateinit var hudLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var playPauseBtn: Button

    private var mediaPlayer: MediaPlayer? = null
    private var isPrepared = false
    private var videoWidth = 0
    private var videoHeight = 0
    private val seekStepMs = 10_000

    private val handler = Handler(Looper.getMainLooper())

    private val hideHudRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true) {
            hudLayout.visibility = View.GONE
        }
    }

    private val hideAlertRunnable = Runnable {
        alertBanner.visibility = View.GONE
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (isPrepared && mp != null) {
                val pos = mp.currentPosition
                val dur = mp.duration.coerceAtLeast(1)
                seekBar.progress = pos
                currentTimeText.text = formatTime(pos)

                val stats = AdaptiveCacheProxy.currentStats()
                if (stats != null && stats.totalLength > 0) {
                    val bufMs = ((stats.bufferedPosition.toDouble() / stats.totalLength) * dur).toInt()
                    seekBar.secondaryProgress = bufMs.coerceIn(pos, dur)
                }
            }
            updateTelemetryText()
            handler.postDelayed(this, 600)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val shortcutId = intent.getStringExtra("shortcut_id")
        val found = if (shortcutId != null) AppStore.findShortcut(this, shortcutId) else null
        filePath = intent.getStringExtra("file_path") ?: ""
        fileName = intent.getStringExtra("file_name") ?: "视频播放"
        fileSize = intent.getLongExtra("file_size", 0L)

        if (found == null || filePath.isBlank()) {
            finish()
            return
        }
        shortcut = found

        setupUi()
        surfaceView.holder.addCallback(this)
    }

    private fun setupUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            setOnClickListener { showHudTemporarily() }
        }
        rootLayout.addView(surfaceView)

        // 顶部极简状态条（按上键开关，查看分辨率、网速与缓存档位）
        topTelemetryBar = TextView(this).apply {
            text = "正在准备播放..."
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(UiKit.dp(this@PlayerActivity, 20), UiKit.dp(this@PlayerActivity, 10), UiKit.dp(this@PlayerActivity, 20), UiKit.dp(this@PlayerActivity, 10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
            visibility = if (shortcut.type == SourceType.SMB) View.VISIBLE else View.GONE
        }
        rootLayout.addView(topTelemetryBar)

        // 自适应缓存升档轻量横幅
        alertBanner = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#DD1E3A5F"), 6, UiKit.ACCENT_BLUE, 1)
            setPadding(UiKit.dp(this@PlayerActivity, 18), UiKit.dp(this@PlayerActivity, 10), UiKit.dp(this@PlayerActivity, 18), UiKit.dp(this@PlayerActivity, 10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = UiKit.dp(this@PlayerActivity, 46)
            }
            visibility = View.GONE
        }
        rootLayout.addView(alertBanner)

        // 底部自绘控制栏
        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC0F1115"))
            setPadding(UiKit.dp(this@PlayerActivity, 32), UiKit.dp(this@PlayerActivity, 18), UiKit.dp(this@PlayerActivity, 32), UiKit.dp(this@PlayerActivity, 22))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        titleText = TextView(this).apply {
            text = fileName
            textSize = 19f
            setTextColor(UiKit.TEXT_PRIMARY)
            maxLines = 1
        }
        hudLayout.addView(titleText)

        hintText = TextView(this).apply {
            text = "确定:暂停  左右:快退/快进10秒  上键:状态条  下键:进度条  返回:退出"
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@PlayerActivity, 4), 0, UiKit.dp(this@PlayerActivity, 10))
        }
        hudLayout.addView(hintText)

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        currentTimeText = TextView(this).apply {
            text = "00:00"
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
        }

        seekBar = SeekBar(this).apply {
            isFocusable = false
            progressDrawable = UiKit.createThreeColorSeekDrawable(this@PlayerActivity)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(UiKit.dp(this@PlayerActivity, 14), 0, UiKit.dp(this@PlayerActivity, 14), 0)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) seekToPos(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        totalTimeText = TextView(this).apply {
            text = "00:00"
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
        }

        seekRow.addView(currentTimeText)
        seekRow.addView(seekBar)
        seekRow.addView(totalTimeText)
        hudLayout.addView(seekRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@PlayerActivity, 12), 0, 0)
        }

        val rewindBtn = createHudBtn("<< 快退 10秒") { seekBy(-seekStepMs) }
        playPauseBtn = createHudBtn("暂停") { togglePlayPause() }
        val forwardBtn = createHudBtn("快进 10秒 >>") { seekBy(seekStepMs) }

        btnRow.addView(rewindBtn)
        btnRow.addView(playPauseBtn)
        btnRow.addView(forwardBtn)
        hudLayout.addView(btnRow)

        rootLayout.addView(hudLayout)
        setContentView(rootLayout)
    }

    private fun createHudBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            setTextColor(UiKit.TEXT_PRIMARY)
            isFocusable = false
            background = UiKit.roundedBg(this@PlayerActivity, UiKit.BG_CARD, 6, UiKit.BORDER_NORMAL, 1)
            setPadding(UiKit.dp(this@PlayerActivity, 20), UiKit.dp(this@PlayerActivity, 8), UiKit.dp(this@PlayerActivity, 20), UiKit.dp(this@PlayerActivity, 8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(UiKit.dp(this@PlayerActivity, 10), 0, UiKit.dp(this@PlayerActivity, 10), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        startPlayback(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseAll()
    }

    private fun startPlayback(holder: SurfaceHolder) {
        releaseAll()
        if (shortcut.type == SourceType.LOCAL) {
            prepareMediaPlayer(holder, localFile = File(filePath), httpUrl = null)
            return
        }

        // SMB 模式：后台获取精确长度并启动本地 HTTP 代理（含三档自适应缓存）
        hintText.text = "正在连接 SMB 并启动本地缓冲代理..."
        Thread {
            try {
                val smbSource = SmbMediaSource(shortcut)
                val exactLen = if (fileSize > 0) fileSize else smbSource.getFileLength(filePath)
                if (exactLen <= 0) throw IllegalStateException("无法获取 SMB 文件大小")
                val proxyUrl = AdaptiveCacheProxy.startSession(
                    context = this,
                    source = smbSource,
                    filePath = filePath,
                    fileName = fileName,
                    fileLength = exactLen
                ) { alertMsg ->
                    runOnUiThread { showAlertBanner(alertMsg) }
                }
                runOnUiThread {
                    if (!isFinishing) {
                        prepareMediaPlayer(holder, localFile = null, httpUrl = proxyUrl)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "打开 SMB 视频失败：${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }

    private fun prepareMediaPlayer(holder: SurfaceHolder, localFile: File?, httpUrl: String?) {
        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            // Android 6/7 走传统 STREAM_MUSIC 确保光纤/HDMI 源码直通生效
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            }

            mp.setDisplay(holder)

            if (localFile != null) {
                FileInputStream(localFile).use { fis -> mp.setDataSource(fis.fd) }
            } else if (httpUrl != null) {
                mp.setDataSource(httpUrl)
            }

            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoWidth = w
                videoHeight = h
                adjustAspectRatio(w, h)
            }

            mp.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START && shortcut.type == SourceType.SMB) {
                    AdaptiveCacheProxy.reportPlayerBufferingStall()
                }
                false
            }

            mp.setOnPreparedListener { player ->
                isPrepared = true
                videoWidth = player.videoWidth
                videoHeight = player.videoHeight
                adjustAspectRatio(videoWidth, videoHeight)
                val dur = player.duration.coerceAtLeast(0)
                seekBar.max = dur
                totalTimeText.text = formatTime(dur)
                hintText.text = "确定:暂停  左右:快退/快进10秒  上键:状态条  下键:进度条  返回:退出"
                player.start()
                playPauseBtn.text = "暂停"
                handler.post(tickRunnable)
                showHudTemporarily()
            }

            mp.setOnCompletionListener {
                playPauseBtn.text = "重播"
                hudLayout.visibility = View.VISIBLE
            }

            mp.setOnErrorListener { _, what, extra ->
                Toast.makeText(
                    this,
                    "电视原生内核无法播放该视频格式 (错误码: $what/$extra)",
                    Toast.LENGTH_LONG
                ).show()
                true
            }

            mp.prepareAsync()
        } catch (e: Exception) {
            Toast.makeText(this, "播放器初始化失败：${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun updateTelemetryText() {
        if (topTelemetryBar.visibility != View.VISIBLE) return
        val resPart = if (videoWidth > 0 && videoHeight > 0) "${videoWidth}×${videoHeight}" else "探测中"
        if (shortcut.type == SourceType.LOCAL) {
            topTelemetryBar.text = "本地直读 | 分辨率: $resPart | 系统原生内核 (音频直通)"
            return
        }
        val stats = AdaptiveCacheProxy.currentStats()
        if (stats == null) {
            topTelemetryBar.text = "SMB 代理连接中..."
        } else {
            val bufMb = stats.bufferedBytes / (1024.0 * 1024.0)
            val maxMb = stats.maxBytes / (1024.0 * 1024.0)
            val speedStr = MediaFormats.formatSpeed(stats.speedBytesPerSec)
            topTelemetryBar.text = String.format(
                Locale.US,
                "SMB 代理 | %s | 网速: %s | 缓存: %.1f / %.0f MB (%s)",
                resPart, speedStr, bufMb, maxMb, stats.tierLabel
            )
        }
    }

    private fun showAlertBanner(msg: String) {
        alertBanner.text = msg
        alertBanner.visibility = View.VISIBLE
        handler.removeCallbacks(hideAlertRunnable)
        handler.postDelayed(hideAlertRunnable, 5000)
    }

    private fun adjustAspectRatio(videoW: Int, videoH: Int) {
        val screenW = rootLayout.width
        val screenH = rootLayout.height
        if (videoW <= 0 || videoH <= 0 || screenW <= 0 || screenH <= 0) return

        val videoRatio = videoW.toFloat() / videoH
        val screenRatio = screenW.toFloat() / screenH
        val targetW: Int
        val targetH: Int
        if (videoRatio > screenRatio) {
            targetW = screenW
            targetH = (screenW / videoRatio).toInt()
        } else {
            targetH = screenH
            targetW = (screenH * videoRatio).toInt()
        }
        surfaceView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE -> {
                togglePlayPause()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekBy(-seekStepMs)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekBy(seekStepMs)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                topTelemetryBar.visibility =
                    if (topTelemetryBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                updateTelemetryText()
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_MENU -> {
                showHudTemporarily()
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                finish()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        if (mp.isPlaying) {
            mp.pause()
            playPauseBtn.text = "播放"
            handler.removeCallbacks(hideHudRunnable)
            hudLayout.visibility = View.VISIBLE
        } else {
            mp.start()
            playPauseBtn.text = "暂停"
            showHudTemporarily()
        }
    }

    private fun seekBy(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val duration = mp.duration.coerceAtLeast(0)
        val target = (mp.currentPosition + deltaMs).coerceIn(0, duration)
        seekToPos(target)
        hintText.text = if (deltaMs > 0) "快进 10 秒 → ${formatTime(target)}" else "快退 10 秒 ← ${formatTime(target)}"
        showHudTemporarily()
    }

    private fun seekToPos(targetMs: Int) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mp.seekTo(targetMs.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC)
        } else {
            mp.seekTo(targetMs)
        }
        seekBar.progress = targetMs
        currentTimeText.text = formatTime(targetMs)
    }

    private fun showHudTemporarily() {
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        handler.postDelayed(hideHudRunnable, 4000)
    }

    private fun formatTime(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun releaseAll() {
        isPrepared = false
        handler.removeCallbacksAndMessages(null)
        mediaPlayer?.apply {
            try { stop() } catch (_: Exception) {}
            release()
        }
        mediaPlayer = null
        AdaptiveCacheProxy.stopCurrentSession()
    }

    override fun onPause() {
        super.onPause()
        if (isPrepared && mediaPlayer?.isPlaying == true) {
            mediaPlayer?.pause()
            playPauseBtn.text = "播放"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseAll()
    }
}
