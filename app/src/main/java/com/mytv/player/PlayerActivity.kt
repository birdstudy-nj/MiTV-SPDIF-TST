package com.mytv.player

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class PlayerActivity : Activity(), SurfaceHolder.Callback {

    private data class AudioTrackOption(
        val mediaPlayerIndex: Int, // -1 表示文件头解析到了，但当前设备系统内核未暴露该轨道
        val label: String,
        val shortFormat: String,
        val isUnknownFallback: Boolean = false
    )

    private lateinit var shortcut: ShortcutItem
    private lateinit var filePath: String
    private lateinit var fileName: String
    private var fileSize: Long = 0L

    private val playlist = mutableListOf<PlaylistItem>()
    private var playlistIndex = 0

    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var topTelemetryBar: TextView
    private lateinit var alertBanner: TextView
    private lateinit var seekPreviewBox: LinearLayout
    private lateinit var seekPreviewDelta: TextView
    private lateinit var seekPreviewTarget: TextView
    private lateinit var seekPreviewHint: TextView

    private lateinit var hudLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var capsuleRow: LinearLayout
    private lateinit var audioBtn: Button
    private lateinit var ratioBtn: Button
    private lateinit var episodeBtn: Button
    private lateinit var restartBtn: Button

    private var mediaPlayer: MediaPlayer? = null
    private var surfaceReady = false
    private var isPrepared = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var aspectMode = AspectMode.ORIGINAL

    @Volatile
    private var headerInfo: MediaHeaderInfo = MediaHeaderInfo()
    private val audioTracks = mutableListOf<AudioTrackOption>()
    private var selectedAudioMpIndex: Int = -1
    private var rawTrackSummary: String = ""

    private var capsuleMode = false

    private var isSeekPreviewing = false
    private var seekBasePosMs = 0
    private var seekAccumDeltaMs = 0
    private var seekHoldStartMs = 0L
    private var seekLastStepTickMs = 0L

    private var autoNextRemainingSec = 0
    private var autoNextActive = false

    private var lastProgressSaveMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val hideHudRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true && !capsuleMode && !isSeekPreviewing) {
            hudLayout.visibility = View.GONE
        }
    }

    private val hideAlertRunnable = Runnable {
        if (!autoNextActive) {
            alertBanner.visibility = View.GONE
        }
    }

    private val commitSeekFallbackRunnable = Runnable {
        if (isSeekPreviewing) commitSeekPreview()
    }

    private val autoNextTickRunnable = object : Runnable {
        override fun run() {
            if (!autoNextActive) return
            val nextIdx = playlistIndex + 1
            if (nextIdx >= playlist.size) {
                cancelAutoNext()
                return
            }
            if (autoNextRemainingSec <= 0) {
                cancelAutoNext()
                switchToEpisode(nextIdx)
            } else {
                val nextName = playlist[nextIdx].name
                alertBanner.text = "${autoNextRemainingSec} 秒后自动连播下一集：$nextName（确定立即播 / 返回取消）"
                alertBanner.visibility = View.VISIBLE
                autoNextRemainingSec--
                handler.postDelayed(this, 1000)
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (isPrepared && mp != null) {
                val pos = mp.currentPosition
                val dur = mp.duration.coerceAtLeast(1)

                if (!isSeekPreviewing) {
                    seekBar.progress = pos
                    currentTimeText.text = MediaFormats.formatDuration(pos.toLong())
                }

                val stats = AdaptiveCacheProxy.currentStats()
                if (stats != null && stats.totalLength > 0) {
                    val bufMs = ((stats.bufferedPosition.toDouble() / stats.totalLength) * dur).toInt()
                    seekBar.secondaryProgress = bufMs.coerceIn(pos, dur)
                }

                val now = System.currentTimeMillis()
                if (mp.isPlaying && now - lastProgressSaveMs >= 10_000) {
                    saveCurrentProgress(pos.toLong(), dur.toLong())
                    lastProgressSaveMs = now
                }
            }
            updateTelemetryText()
            handler.postDelayed(this, 600)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val id = intent.getStringExtra("shortcut_id")
        val jsonStr = intent.getStringExtra("shortcut_json")
        val resolved = when {
            !id.isNullOrBlank() -> AppStore.findShortcut(this, id)
            !jsonStr.isNullOrBlank() -> try {
                ShortcutItem.fromJson(JSONObject(jsonStr))
            } catch (_: Exception) {
                null
            }
            else -> null
        }

        filePath = intent.getStringExtra("file_path") ?: ""
        fileName = intent.getStringExtra("file_name") ?: "视频播放"
        fileSize = intent.getLongExtra("file_size", 0L)

        if (resolved == null || filePath.isBlank()) {
            finish()
            return
        }
        shortcut = resolved

        val plJson = intent.getStringExtra("playlist_json")
        if (!plJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(plJson)
                for (i in 0 until arr.length()) {
                    playlist.add(PlaylistItem.fromJson(arr.getJSONObject(i)))
                }
            } catch (_: Exception) {
            }
        }
        if (playlist.isEmpty()) {
            playlist.add(PlaylistItem(fileName, filePath, fileSize))
            playlistIndex = 0
        } else {
            playlistIndex = intent.getIntExtra("playlist_index", 0).coerceIn(0, playlist.lastIndex)
        }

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

        topTelemetryBar = TextView(this).apply {
            text = "正在准备播放..."
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(
                UiKit.dp(this@PlayerActivity, 20),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 20),
                UiKit.dp(this@PlayerActivity, 10)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
            visibility = if (shortcut.type == SourceType.SMB) View.VISIBLE else View.GONE
        }
        rootLayout.addView(topTelemetryBar)

        alertBanner = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#DD1E3A5F"), 6, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 18),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 18),
                UiKit.dp(this@PlayerActivity, 10)
            )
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

        seekPreviewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#D910141C"), 12, UiKit.ACCENT_BLUE, 2)
            setPadding(
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 20),
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 20)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            visibility = View.GONE
        }
        seekPreviewDelta = TextView(this).apply {
            textSize = 28f
            setTextColor(UiKit.ACCENT_BLUE)
            gravity = Gravity.CENTER
        }
        seekPreviewTarget = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@PlayerActivity, 6), 0, UiKit.dp(this@PlayerActivity, 4))
        }
        seekPreviewHint = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            gravity = Gravity.CENTER
        }
        seekPreviewBox.addView(seekPreviewDelta)
        seekPreviewBox.addView(seekPreviewTarget)
        seekPreviewBox.addView(seekPreviewHint)
        rootLayout.addView(seekPreviewBox)

        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC0F1115"))
            setPadding(
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 16),
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 20)
            )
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
            ellipsize = TextUtils.TruncateAt.END
        }
        hudLayout.addView(titleText)

        hintText = TextView(this).apply {
            text = "确定:暂停  左右短/长按:加速快进退  上键:状态条  下/菜单键:音轨与设置  返回:退出"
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

        capsuleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@PlayerActivity, 12), 0, 0)
        }

        audioBtn = createCapsuleButton("音轨：探测中") { showAudioTrackDialog() }
        ratioBtn = createCapsuleButton("比例：${aspectMode.label}") { cycleAspectRatio() }
        episodeBtn = createCapsuleButton("选集 (${playlistIndex + 1}/${playlist.size})") { showEpisodeDialog() }
        restartBtn = createCapsuleButton("从头播放") {
            seekToPos(0)
            exitCapsuleMode()
            showAlertBanner("已从头开始播放")
        }

        capsuleRow.addView(audioBtn)
        capsuleRow.addView(ratioBtn)
        if (playlist.size > 1) capsuleRow.addView(episodeBtn)
        capsuleRow.addView(restartBtn)
        setCapsulesFocusable(false)

        hudLayout.addView(capsuleRow)
        rootLayout.addView(hudLayout)
        setContentView(rootLayout)
    }

    private fun createCapsuleButton(label: String, onClick: () -> Unit): Button {
        return UiKit.tvButton(this, label, onClick = onClick).apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = UiKit.dp(this@PlayerActivity, 12)
            }
        }
    }

    private fun setCapsulesFocusable(enabled: Boolean) {
        val all = listOf(audioBtn, ratioBtn, episodeBtn, restartBtn)
        all.forEach { btn ->
            btn.isFocusable = enabled
            btn.isFocusableInTouchMode = false
        }
    }

    private fun enterCapsuleMode() {
        capsuleMode = true
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        setCapsulesFocusable(true)
        hintText.text = "当前为菜单操作：左右选择按钮，确定执行，上键或返回键退出菜单"
        audioBtn.requestFocus()
    }

    private fun exitCapsuleMode() {
        capsuleMode = false
        setCapsulesFocusable(false)
        hintText.text = "确定:暂停  左右短/长按:加速快进退  上键:状态条  下/菜单键:音轨与设置  返回:退出"
        showHudTemporarily()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        startPlayback(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        releaseAll(saveProgress = true)
    }

    private fun startPlayback(holder: SurfaceHolder) {
        releaseAll(saveProgress = false)
        cancelAutoNext()
        headerInfo = MediaHeaderInfo()
        audioTracks.clear()
        selectedAudioMpIndex = -1
        rawTrackSummary = ""
        titleText.text = fileName
        audioBtn.text = "音轨：探测中"
        episodeBtn.text = "选集 (${playlistIndex + 1}/${playlist.size})"

        val parsePath = filePath
        val parseName = fileName
        Thread {
            val src: MediaSource = when (shortcut.type) {
                SourceType.LOCAL -> LocalMediaSource()
                SourceType.SMB -> SmbMediaSource(shortcut)
            }
            val parsed = MediaHeaderParser.parse(src, parsePath, parseName)
            if (parsePath == filePath) {
                headerInfo = parsed
                runOnUiThread {
                    if (isPrepared) refreshAudioTracks()
                    updateTelemetryText()
                }
            }
        }.start()

        if (shortcut.type == SourceType.LOCAL) {
            prepareMediaPlayer(holder, localFile = File(filePath), httpUrl = null)
            return
        }

        hintText.text = "正在连接 SMB 并启动自适应缓冲代理..."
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
                    if (!isFinishing && surfaceReady) {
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
                applyAspectRatio()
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
                applyAspectRatio()

                val dur = player.duration.coerceAtLeast(0)
                seekBar.max = dur
                totalTimeText.text = MediaFormats.formatDuration(dur.toLong())
                hintText.text = "确定:暂停  左右短/长按:加速快进退  上键:状态条  下/菜单键:音轨与设置  返回:退出"

                refreshAudioTracks()
                player.start()

                val saved = AppStore.getProgress(this, AppStore.videoKeyOf(shortcut, filePath))
                if (saved != null && saved.positionMs > 5_000L && dur > 20_000 && saved.positionMs < dur - 15_000L) {
                    seekToPos(saved.positionMs.toInt())
                    showAlertBanner("已自动续播至 ${MediaFormats.formatDuration(saved.positionMs)}（下键可从头播放）")
                }

                lastProgressSaveMs = System.currentTimeMillis()
                handler.post(tickRunnable)
                showHudTemporarily()
            }

            mp.setOnCompletionListener {
                val dur = mp.duration.coerceAtLeast(0).toLong()
                saveCurrentProgress(0L, dur)
                if (playlistIndex + 1 < playlist.size) {
                    startAutoNextCountdown()
                } else {
                    hudLayout.visibility = View.VISIBLE
                    showAlertBanner("当前目录已全部播放完毕")
                }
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

    // ==================== 音轨识别（含 UNKNOWN 兜底与内核诊断） ====================

    private fun refreshAudioTracks() {
        val mp = mediaPlayer ?: return
        audioTracks.clear()
        val tracks = try {
            mp.trackInfo
        } catch (_: Exception) {
            emptyArray()
        }

        val parsedAudios = headerInfo.audioTracks
        val audioMpCandidates = mutableListOf<Pair<Int, Boolean>>() // (mpIndex, isUnknownFallback)
        val unknownCandidates = mutableListOf<Int>()
        val diagParts = mutableListOf<String>()

        for (i in tracks.indices) {
            val t = tracks[i]
            val mime = try {
                t.format?.getString(MediaFormat.KEY_MIME) ?: ""
            } catch (_: Exception) {
                ""
            }
            val typeTag = when (t.trackType) {
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO -> "VID"
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO -> "AUD"
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT -> "TXT"
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE -> "SUB"
                else -> "UNK(${t.trackType})"
            }
            diagParts.add("#$i:$typeTag" + if (mime.isNotBlank()) "($mime)" else "")

            val isStandardAudio = t.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO ||
                mime.startsWith("audio/", ignoreCase = true)
            if (isStandardAudio) {
                audioMpCandidates.add(i to (t.trackType != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO))
            } else if (t.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_UNKNOWN &&
                !mime.startsWith("video/", ignoreCase = true) &&
                !mime.startsWith("text/", ignoreCase = true) &&
                !mime.contains("sub", ignoreCase = true)
            ) {
                unknownCandidates.add(i)
            }
        }

        // 若文件头解析出的音轨数多于标准 AUDIO 轨，把内核标为 UNKNOWN 的音轨也捞回来尝试切换
        if (parsedAudios.size > audioMpCandidates.size && unknownCandidates.isNotEmpty()) {
            val need = parsedAudios.size - audioMpCandidates.size
            unknownCandidates.take(need).forEach { idx ->
                audioMpCandidates.add(idx to true)
            }
        }

        rawTrackSummary = "内核上报(${tracks.size}): ${diagParts.joinToString(" ")} | 文件头音轨: ${parsedAudios.size}条"

        val validIndices = audioMpCandidates.map { it.first }
        val sysSelected = try {
            mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO)
        } catch (_: Exception) {
            -1
        }
        if (sysSelected >= 0 && sysSelected in validIndices) {
            selectedAudioMpIndex = sysSelected
        } else if (selectedAudioMpIndex !in validIndices) {
            selectedAudioMpIndex = validIndices.firstOrNull() ?: -1
        }

        val totalSlots = maxOf(audioMpCandidates.size, parsedAudios.size)
        for (ordinal in 0 until totalSlots) {
            val cand = audioMpCandidates.getOrNull(ordinal)
            val mpIdx = cand?.first ?: -1
            val isFallback = cand?.second ?: false
            val parsed = parsedAudios.getOrNull(ordinal)

            val baseLabel: String
            val shortFmt: String
            if (parsed != null) {
                baseLabel = parsed.displayLabel(ordinal + 1)
                shortFmt = listOf(parsed.codec, MediaHeaderParser.friendlyChannels(parsed.channels))
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { baseLabel }
            } else {
                val sysLang = if (mpIdx >= 0) {
                    try { tracks[mpIdx].language } catch (_: Exception) { "" }
                } else ""
                val friendly = MediaHeaderParser.friendlyLanguage(sysLang)
                baseLabel = if (friendly.isNotBlank()) "音轨 ${ordinal + 1} · $friendly" else "音轨 ${ordinal + 1}"
                shortFmt = baseLabel
            }

            val finalLabel = when {
                mpIdx < 0 -> "$baseLabel [当前内核未暴露]"
                isFallback -> "$baseLabel [兼容轨]"
                else -> baseLabel
            }
            audioTracks.add(AudioTrackOption(mpIdx, finalLabel, shortFmt, isFallback))
        }

        val currentOpt = audioTracks.firstOrNull { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }
            ?: audioTracks.firstOrNull()
        val selectableCount = audioTracks.count { it.mediaPlayerIndex >= 0 }
        val totalCount = audioTracks.size
        val curOrder = audioTracks.indexOfFirst { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }

        val badge = when {
            totalCount == 0 -> ""
            selectableCount == totalCount -> "(${(curOrder.coerceAtLeast(0)) + 1}/$totalCount)"
            else -> "(可选$selectableCount/共$totalCount)"
        }

        audioBtn.text = if (currentOpt != null) {
            "音轨 $badge：${currentOpt.shortFormat}"
        } else {
            "音轨：默认"
        }
        updateTelemetryText()
    }

    private fun showAudioTrackDialog() {
        refreshAudioTracks()
        if (audioTracks.isEmpty()) {
            Toast.makeText(this, "当前视频仅检测到默认音轨 ($rawTrackSummary)", Toast.LENGTH_LONG).show()
            return
        }

        val items = mutableListOf<String>()
        audioTracks.forEach { opt ->
            val mark = when {
                opt.mediaPlayerIndex < 0 -> "× "
                opt.mediaPlayerIndex == selectedAudioMpIndex -> "✓ "
                else -> "   "
            }
            items.add(mark + opt.label)
        }
        // 底部附带内核原始轨道诊断行，便于区分模拟器限制与真机表现
        items.add("ℹ $rawTrackSummary")

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("选择音轨（切换后保持音频直通）")
            .setItems(items.toTypedArray()) { _, which ->
                if (which >= audioTracks.size) {
                    Toast.makeText(this, rawTrackSummary, Toast.LENGTH_LONG).show()
                    return@setItems
                }
                val chosen = audioTracks[which]
                if (chosen.mediaPlayerIndex < 0) {
                    Toast.makeText(
                        this,
                        "文件包含此音轨，但当前设备/模拟器的系统 MediaPlayer 未暴露它，请在小米电视真机上实测。",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setItems
                }
                try {
                    mediaPlayer?.selectTrack(chosen.mediaPlayerIndex)
                    selectedAudioMpIndex = chosen.mediaPlayerIndex
                    refreshAudioTracks()
                    showAlertBanner("已切换音轨：${chosen.label}")
                } catch (e: Exception) {
                    Toast.makeText(this, "系统内核拒绝切换该音轨：${e.message}", Toast.LENGTH_LONG).show()
                }
                exitCapsuleMode()
            }
            .show()
    }

    // ==================== 画面比例与选集 ====================

    private fun cycleAspectRatio() {
        aspectMode = aspectMode.next()
        ratioBtn.text = "比例：${aspectMode.label}"
        applyAspectRatio()
        showAlertBanner("画面比例：${aspectMode.label}")
    }

    private fun applyAspectRatio() {
        val screenW = rootLayout.width
        val screenH = rootLayout.height
        if (screenW <= 0 || screenH <= 0) return

        val screenRatio = screenW.toFloat() / screenH
        val targetW: Int
        val targetH: Int

        when (aspectMode) {
            AspectMode.FILL -> {
                targetW = screenW
                targetH = screenH
            }
            AspectMode.RATIO_16_9 -> {
                val r = 16f / 9f
                if (r > screenRatio) {
                    targetW = screenW; targetH = (screenW / r).toInt()
                } else {
                    targetH = screenH; targetW = (screenH * r).toInt()
                }
            }
            AspectMode.RATIO_4_3 -> {
                val r = 4f / 3f
                if (r > screenRatio) {
                    targetW = screenW; targetH = (screenW / r).toInt()
                } else {
                    targetH = screenH; targetW = (screenH * r).toInt()
                }
            }
            AspectMode.ORIGINAL -> {
                if (videoWidth <= 0 || videoHeight <= 0) return
                val r = videoWidth.toFloat() / videoHeight
                if (r > screenRatio) {
                    targetW = screenW; targetH = (screenW / r).toInt()
                } else {
                    targetH = screenH; targetW = (screenH * r).toInt()
                }
            }
        }
        surfaceView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
    }

    private fun showEpisodeDialog() {
        val labels = playlist.mapIndexed { idx, item ->
            val mark = if (idx == playlistIndex) "▶ " else "${idx + 1}. "
            mark + item.name
        }.toTypedArray()

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("选集（共 ${playlist.size} 集）")
            .setItems(labels) { _, which ->
                exitCapsuleMode()
                if (which != playlistIndex) {
                    switchToEpisode(which)
                }
            }
            .show()
    }

    private fun startAutoNextCountdown() {
        autoNextActive = true
        autoNextRemainingSec = 3
        handler.removeCallbacks(hideAlertRunnable)
        handler.removeCallbacks(autoNextTickRunnable)
        handler.post(autoNextTickRunnable)
    }

    private fun cancelAutoNext() {
        autoNextActive = false
        handler.removeCallbacks(autoNextTickRunnable)
        alertBanner.visibility = View.GONE
    }

    private fun switchToEpisode(index: Int) {
        if (index !in playlist.indices) return
        saveCurrentProgressIfPrepared()
        val next = playlist[index]
        playlistIndex = index
        filePath = next.path
        fileName = next.name
        fileSize = next.size
        if (surfaceReady) {
            startPlayback(surfaceView.holder)
        }
    }

    // ==================== 遥控器按键 + 长按加速预览快进/快退 ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (autoNextActive) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                cancelAutoNext()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                cancelAutoNext()
                switchToEpisode(playlistIndex + 1)
                return true
            }
        }

        if (capsuleMode) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_MENU) {
                exitCapsuleMode()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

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
                handleSeekKeyStep(-1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                handleSeekKeyStep(+1, event?.repeatCount ?: 0)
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
                enterCapsuleMode()
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (isSeekPreviewing) {
                    cancelSeekPreview()
                } else {
                    finish()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (!capsuleMode && isSeekPreviewing && (
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
                keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            )
        ) {
            commitSeekPreview()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun handleSeekKeyStep(direction: Int, repeatCount: Int) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val dur = mp.duration.coerceAtLeast(0)
        if (dur <= 0) return

        val now = System.currentTimeMillis()
        if (!isSeekPreviewing) {
            isSeekPreviewing = true
            seekBasePosMs = mp.currentPosition
            seekAccumDeltaMs = 0
            seekHoldStartMs = now
            seekLastStepTickMs = 0L
        }

        if (repeatCount > 0 && now - seekLastStepTickMs < 150) {
            return
        }
        seekLastStepTickMs = now

        val heldMs = now - seekHoldStartMs
        val stepMs = when {
            heldMs >= 3000L -> 60_000
            heldMs >= 1200L -> 30_000
            else -> 10_000
        }

        val proposedTarget = (seekBasePosMs + seekAccumDeltaMs + direction * stepMs).coerceIn(0, dur)
        seekAccumDeltaMs = proposedTarget - seekBasePosMs

        val absDelta = kotlin.math.abs(seekAccumDeltaMs)
        val signLabel = if (seekAccumDeltaMs >= 0) "快进 +" else "快退 -"
        seekPreviewDelta.text = "$signLabel${MediaFormats.formatDuration(absDelta.toLong())}"
        seekPreviewTarget.text = "${MediaFormats.formatDuration(proposedTarget.toLong())} / ${MediaFormats.formatDuration(dur.toLong())}"
        seekPreviewHint.text = "松手立即跳转 · 当前步进 ${stepMs / 1000}秒（按返回取消）"
        seekPreviewBox.visibility = View.VISIBLE

        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        seekBar.progress = proposedTarget
        currentTimeText.text = MediaFormats.formatDuration(proposedTarget.toLong())

        handler.removeCallbacks(commitSeekFallbackRunnable)
        handler.postDelayed(commitSeekFallbackRunnable, 1500)
    }

    private fun commitSeekPreview() {
        handler.removeCallbacks(commitSeekFallbackRunnable)
        val mp = mediaPlayer
        val dur = mp?.duration?.coerceAtLeast(0) ?: 0
        val target = (seekBasePosMs + seekAccumDeltaMs).coerceIn(0, dur)
        isSeekPreviewing = false
        seekPreviewBox.visibility = View.GONE
        if (isPrepared && mp != null) {
            seekToPos(target)
        }
        showHudTemporarily()
    }

    private fun cancelSeekPreview() {
        handler.removeCallbacks(commitSeekFallbackRunnable)
        isSeekPreviewing = false
        seekPreviewBox.visibility = View.GONE
        showHudTemporarily()
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        if (mp.isPlaying) {
            mp.pause()
            saveCurrentProgressIfPrepared()
            handler.removeCallbacks(hideHudRunnable)
            hudLayout.visibility = View.VISIBLE
            showAlertBanner("已暂停")
        } else {
            mp.start()
            showHudTemporarily()
        }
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
        currentTimeText.text = MediaFormats.formatDuration(targetMs.toLong())
    }

    private fun updateTelemetryText() {
        if (topTelemetryBar.visibility != View.VISIBLE) return
        val w = if (videoWidth > 0) videoWidth else headerInfo.width
        val h = if (videoHeight > 0) videoHeight else headerInfo.height
        val resPart = if (w > 0 && h > 0) "${w}×${h}" else "探测中"
        val vCodec = headerInfo.videoCodec.ifBlank { "硬解" }

        val audioLabel = audioTracks.firstOrNull { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }?.label
            ?: audioTracks.firstOrNull()?.label
            ?: "系统直通"

        if (shortcut.type == SourceType.LOCAL) {
            topTelemetryBar.text = "本地直读 | $vCodec $resPart | 音轨: $audioLabel"
            return
        }

        val stats = AdaptiveCacheProxy.currentStats()
        if (stats == null) {
            topTelemetryBar.text = "SMB 代理连接中... | $vCodec $resPart | 音轨: $audioLabel"
        } else {
            val bufMb = stats.bufferedBytes / (1024.0 * 1024.0)
            val maxMb = stats.maxBytes / (1024.0 * 1024.0)
            val speedStr = MediaFormats.formatSpeed(stats.speedBytesPerSec)
            topTelemetryBar.text = String.format(
                Locale.US,
                "%s %s | 音轨: %s | 网速: %s | 缓存: %.1f/%.0fMB (%s)",
                vCodec, resPart, audioLabel, speedStr, bufMb, maxMb, stats.tierLabel
            )
        }
    }

    private fun saveCurrentProgressIfPrepared() {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        try {
            val pos = mp.currentPosition.toLong()
            val dur = mp.duration.coerceAtLeast(0).toLong()
            if (dur > 0L) {
                val savePos = if (pos >= dur - 10_000L) 0L else pos
                saveCurrentProgress(savePos, dur)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveCurrentProgress(positionMs: Long, durationMs: Long) {
        if (durationMs <= 0L) return
        AppStore.saveProgress(
            this,
            PlaybackRecord(
                videoKey = AppStore.videoKeyOf(shortcut, filePath),
                fileName = fileName,
                filePath = filePath,
                fileSize = fileSize,
                positionMs = positionMs,
                durationMs = durationMs,
                updatedAt = System.currentTimeMillis(),
                shortcutJson = shortcut.toJson().toString()
            )
        )
    }

    private fun showAlertBanner(msg: String) {
        if (autoNextActive) return
        alertBanner.text = msg
        alertBanner.visibility = View.VISIBLE
        handler.removeCallbacks(hideAlertRunnable)
        handler.postDelayed(hideAlertRunnable, 4500)
    }

    private fun showHudTemporarily() {
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        if (!capsuleMode && !isSeekPreviewing) {
            handler.postDelayed(hideHudRunnable, 4000)
        }
    }

    private fun releaseAll(saveProgress: Boolean) {
        if (saveProgress) saveCurrentProgressIfPrepared()
        isPrepared = false
        isSeekPreviewing = false
        autoNextActive = false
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
        saveCurrentProgressIfPrepared()
        if (isPrepared && mediaPlayer?.isPlaying == true) {
            mediaPlayer?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseAll(saveProgress = true)
    }
}
