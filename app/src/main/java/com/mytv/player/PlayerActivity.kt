package com.mytv.player

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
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

    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var hudLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var playPauseBtn: Button

    private var mediaPlayer: MediaPlayer? = null
    private var videoUri: Uri? = null
    private var isPrepared = false
    private val seekStepMs = 10_000 // 每次快进/快退 10 秒

    private val handler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true) {
            hudLayout.visibility = View.GONE
        }
    }
    private val progressRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (isPrepared && mp != null) {
                val pos = mp.currentPosition
                seekBar.progress = pos
                currentTimeText.text = formatTime(pos)
                if (mp.isPlaying) {
                    handler.postDelayed(this, 500)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val uriStr = intent.getStringExtra("video_uri")
        val title = intent.getStringExtra("video_title") ?: "视频播放"
        if (uriStr.isNullOrBlank()) {
            finish()
            return
        }
        videoUri = Uri.parse(uriStr)

        setupUi(title)
        surfaceView.holder.addCallback(this)
    }

    private fun setupUi(title: String) {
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

        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(dp(36), dp(20), dp(36), dp(24))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        titleText = TextView(this).apply {
            text = title
            textSize = 20f
            setTextColor(Color.WHITE)
        }
        hudLayout.addView(titleText)

        hintText = TextView(this).apply {
            text = "系统原生引擎（音频直通需在电视声音设置开启“源码/透传”） | 确定:暂停  左右:快退/快进10秒  返回:退出"
            textSize = 13f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(0, dp(4), 0, dp(12))
        }
        hudLayout.addView(hintText)

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        currentTimeText = TextView(this).apply {
            text = "00:00"
            textSize = 15f
            setTextColor(Color.WHITE)
        }

        seekBar = SeekBar(this).apply {
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(14), 0, dp(14), 0)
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
            textSize = 15f
            setTextColor(Color.WHITE)
        }

        seekRow.addView(currentTimeText)
        seekRow.addView(seekBar)
        seekRow.addView(totalTimeText)
        hudLayout.addView(seekRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }

        val rewindBtn = createHudButton("<< 快退 10秒") { seekBy(-seekStepMs) }
        playPauseBtn = createHudButton("暂停") { togglePlayPause() }
        val forwardBtn = createHudButton("快进 10秒 >>") { seekBy(seekStepMs) }

        btnRow.addView(rewindBtn)
        btnRow.addView(playPauseBtn)
        btnRow.addView(forwardBtn)
        hudLayout.addView(btnRow)

        rootLayout.addView(hudLayout)
        setContentView(rootLayout)
    }

    private fun createHudButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            isFocusable = false
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(Color.parseColor("#1E88E5")))
                addState(intArrayOf(), ColorDrawable(Color.parseColor("#333333")))
            }
            setPadding(dp(22), dp(10), dp(22), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(12), 0, dp(12), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        initPlayer(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releasePlayer()
    }

    private fun initPlayer(holder: SurfaceHolder) {
        releasePlayer()
        val uri = videoUri ?: return
        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            // Android 6/7 老款小米电视芯片优先使用传统 STREAM_MUSIC，避免源码直通不触发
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

            // 本地与 U 盘文件改用 FileDescriptor 传入，绕开 Android 6 mediaserver 权限限制
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                val file = File(uri.path!!)
                FileInputStream(file).use { fis ->
                    mp.setDataSource(fis.fd)
                }
            } else {
                mp.setDataSource(this, uri)
            }

            mp.setOnVideoSizeChangedListener { _, width, height ->
                adjustAspectRatio(width, height)
            }

            mp.setOnPreparedListener { player ->
                isPrepared = true
                adjustAspectRatio(player.videoWidth, player.videoHeight)
                val duration = player.duration.coerceAtLeast(0)
                seekBar.max = duration
                totalTimeText.text = formatTime(duration)
                player.start()
                playPauseBtn.text = "暂停"
                handler.post(progressRunnable)
                showHudTemporarily()
            }

            mp.setOnCompletionListener {
                playPauseBtn.text = "重播"
                hudLayout.visibility = View.VISIBLE
            }

            mp.setOnErrorListener { _, what, extra ->
                Toast.makeText(
                    this,
                    "系统原生引擎无法播放该格式 (错误码: $what/$extra)",
                    Toast.LENGTH_LONG
                ).show()
                true
            }

            mp.prepareAsync()
        } catch (e: Exception) {
            Toast.makeText(this, "打开视频失败: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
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
            KeyEvent.KEYCODE_DPAD_UP,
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
            handler.post(progressRunnable)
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

    private fun releasePlayer() {
        isPrepared = false
        handler.removeCallbacksAndMessages(null)
        mediaPlayer?.apply {
            try {
                stop()
            } catch (_: Exception) {
            }
            release()
        }
        mediaPlayer = null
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
        releasePlayer()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
