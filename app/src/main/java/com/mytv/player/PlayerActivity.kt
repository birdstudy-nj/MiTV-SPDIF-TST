package com.mytv.player

import android.app.Activity
import android.content.Context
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
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class PlayerActivity : Activity(), SurfaceHolder.Callback {

    private enum class PanelMode {
        NONE,
        SUB_TRACK,
        SUB_SYNC,
        SUB_STYLE,
        AUDIO,
        RATIO,
        EPISODE
    }

    private data class AudioTrackOption(
        val mediaPlayerIndex: Int,
        val label: String,
        val shortFormat: String,
        val isUnknownFallback: Boolean = false
    )

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    private lateinit var shortcut: ShortcutItem
    private lateinit var filePath: String
    private lateinit var fileName: String
    private var fileSize: Long = 0L

    private val playlist = mutableListOf<PlaylistItem>()
    private var playlistIndex = 0

    // 主视图
    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var subtitleOverlay: SubtitleOverlayView
    private lateinit var topTelemetryBar: TextView
    private lateinit var alertBanner: TextView
    private lateinit var seekPreviewBox: LinearLayout
    private lateinit var seekPreviewDelta: TextView
    private lateinit var seekPreviewTarget: TextView
    private lateinit var seekPreviewHint: TextView

    // 底部精简控制栏
    private lateinit var hudLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var capsuleRow: LinearLayout
    private lateinit var subTrackBtn: Button
    private lateinit var subSyncBtn: Button
    private lateinit var subStyleBtn: Button
    private lateinit var audioBtn: Button
    private lateinit var ratioBtn: Button
    private lateinit var episodeBtn: Button

    // 统一右上角自适应悬浮卡片
    private lateinit var rightPanelCard: LinearLayout
    private lateinit var panelTitleView: TextView
    private lateinit var panelSubTitleView: TextView
    private lateinit var panelScrollView: MaxHeightScrollView
    private lateinit var panelContentBox: LinearLayout
    private lateinit var panelFooterView: TextView

    private var activePanel: PanelMode = PanelMode.NONE
    private var panelSelectedIndex: Int = 0
    private val panelRows = mutableListOf<LinearLayout>()
    private val styleValueViews = mutableListOf<TextView>()
    private var syncStatusTextView: TextView? = null
    private var syncStepTextView: TextView? = null

    // 播放器状态
    private var mediaPlayer: MediaPlayer? = null
    private var surfaceReady = false
    private var isPrepared = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var aspectMode = AspectMode.ORIGINAL

    // 音轨与文件头元数据
    @Volatile private var headerInfo: MediaHeaderInfo = MediaHeaderInfo()
    private val audioTracks = mutableListOf<AudioTrackOption>()
    private var selectedAudioMpIndex: Int = -1
    private var rawTrackSummary: String = ""

    // 字幕引擎状态
    private var subtitleSettings: SubtitleSettings = SubtitleSettings()
    private val subtitleOptions = mutableListOf<SubtitleTrackOption>()
    private var activeSubtitleOption: SubtitleTrackOption =
        SubtitleTrackOption("off", "关闭字幕", SubtitleSourceKind.OFF)
    private var userManuallyPickedSubtitle = false
    private var externalSubEntries: List<MediaEntry> = emptyList()
    @Volatile private var staticSubtitleCues: List<SubtitleCue> = emptyList()
    @Volatile private var liveSniffer: MkvLiveSubtitleSniffer? = null

    // 正值 = 字幕推迟（晚出现），负值 = 字幕提前（早出现）；按影片持久化
    private var subtitleDelayMs: Long = 0L
    private var subtitleLoadingNote: String = ""
    private val subtitleLoadGen = AtomicInteger(0)

    // 同步长按加速状态
    private var syncHoldStartMs: Long = 0L
    private var syncLastStepMs: Long = 0L

    private val previewCues: List<SubtitleCue> by lazy {
        listOf(
            SubtitleCue(
                startMs = 0L,
                endMs = Long.MAX_VALUE,
                lines = listOf(
                    SubtitleLine(listOf(SubtitleSpan("实时字幕预览（中文大）", null, 1.0f))),
                    SubtitleLine(listOf(SubtitleSpan("Real-time Bilingual Subtitle Preview", 0xFFFFE082.toInt(), 0.72f)))
                )
            )
        )
    }

    // 底部胶囊焦点模式
    private var capsuleMode = false

    // 长按左右键加速预览快进/快退
    private var isSeekPreviewing = false
    private var seekBasePosMs = 0
    private var seekAccumDeltaMs = 0
    private var seekHoldStartMs = 0L
    private var seekLastStepTickMs = 0L

    // 自动连播倒计时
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
        if (!autoNextActive) alertBanner.visibility = View.GONE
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

    private val subtitleTickRunnable = object : Runnable {
        override fun run() {
            renderSubtitlesNow()
            handler.postDelayed(this, 150)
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
        subtitleSettings = AppStore.getSubtitleSettings(this)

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
            setOnClickListener {
                if (activePanel != PanelMode.NONE) closeRightPanel() else showHudTemporarily()
            }
        }
        rootLayout.addView(surfaceView)

        subtitleOverlay = SubtitleOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            updateSettings(subtitleSettings)
        }
        rootLayout.addView(subtitleOverlay)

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

        // 底部控制栏（精简为：字幕选择 / 字幕同步 / 字幕样式 / 音轨 / 比例 / 选集）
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
            text = "确定:暂停  左右短/长按:加速快进退  上键:状态条  下/菜单键:播放设置  返回:退出"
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

        subTrackBtn = createCapsuleButton("字幕选择") { openRightPanel(PanelMode.SUB_TRACK) }
        subSyncBtn = createCapsuleButton("字幕同步") { openRightPanel(PanelMode.SUB_SYNC) }
        subStyleBtn = createCapsuleButton("字幕样式") { openRightPanel(PanelMode.SUB_STYLE) }
        audioBtn = createCapsuleButton("音轨") { openRightPanel(PanelMode.AUDIO) }
        ratioBtn = createCapsuleButton("比例：${aspectMode.label}") { openRightPanel(PanelMode.RATIO) }
        episodeBtn = createCapsuleButton("选集 (${playlistIndex + 1}/${playlist.size})") { openRightPanel(PanelMode.EPISODE) }

        capsuleRow.addView(subTrackBtn)
        capsuleRow.addView(subSyncBtn)
        capsuleRow.addView(subStyleBtn)
        capsuleRow.addView(audioBtn)
        capsuleRow.addView(ratioBtn)
        if (playlist.size > 1) capsuleRow.addView(episodeBtn)
        setCapsulesFocusable(false)

        hudLayout.addView(capsuleRow)
        rootLayout.addView(hudLayout)

        setupRightPanelCard()
        rootLayout.addView(rightPanelCard)

        setContentView(rootLayout)
    }

    // ==================== 统一右上角自适应悬浮卡片 ====================

    private fun setupRightPanelCard() {
        val screenH = resources.displayMetrics.heightPixels
        val maxListHeight = (screenH * 0.56f).toInt().coerceAtLeast(UiKit.dp(this, 220))

        rightPanelCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#E8141821"), 12, UiKit.BORDER_NORMAL, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 16),
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 16),
                UiKit.dp(this@PlayerActivity, 12)
            )
            layoutParams = FrameLayout.LayoutParams(
                UiKit.dp(this@PlayerActivity, 320),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = UiKit.dp(this@PlayerActivity, 46)
                rightMargin = UiKit.dp(this@PlayerActivity, 24)
            }
            visibility = View.GONE
        }

        panelTitleView = TextView(this).apply {
            textSize = 18f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@PlayerActivity, 6))
        }
        rightPanelCard.addView(panelTitleView)

        panelSubTitleView = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.ACCENT_GREEN)
            setPadding(0, 0, 0, UiKit.dp(this@PlayerActivity, 8))
            setLineSpacing(UiKit.dp(this@PlayerActivity, 2).toFloat(), 1f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        rightPanelCard.addView(panelSubTitleView)

        panelScrollView = MaxHeightScrollView(this, maxListHeight).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        panelContentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        panelScrollView.addView(panelContentBox)
        rightPanelCard.addView(panelScrollView)

        panelFooterView = TextView(this).apply {
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@PlayerActivity, 8), 0, 0)
        }
        rightPanelCard.addView(panelFooterView)
    }

    private fun openRightPanel(mode: PanelMode) {
        capsuleMode = false
        setCapsulesFocusable(false)
        hudLayout.visibility = View.GONE
        handler.removeCallbacks(hideHudRunnable)

        activePanel = mode
        syncHoldStartMs = 0L

        val screenW = resources.displayMetrics.widthPixels
        val targetWidth = when (mode) {
            PanelMode.SUB_SYNC, PanelMode.RATIO ->
                (screenW * 0.27f).toInt().coerceIn(UiKit.dp(this, 270), UiKit.dp(this, 380))
            PanelMode.SUB_STYLE ->
                (screenW * 0.32f).toInt().coerceIn(UiKit.dp(this, 310), UiKit.dp(this, 440))
            else ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(this, 340), UiKit.dp(this, 500))
        }
        val lp = rightPanelCard.layoutParams as FrameLayout.LayoutParams
        lp.width = targetWidth
        rightPanelCard.layoutParams = lp

        rebuildRightPanelContent()
        rightPanelCard.visibility = View.VISIBLE
        renderSubtitlesNow()
    }

    private fun closeRightPanel() {
        val wasSync = activePanel == PanelMode.SUB_SYNC
        activePanel = PanelMode.NONE
        syncHoldStartMs = 0L
        rightPanelCard.visibility = View.GONE
        if (wasSync) {
            saveCurrentProgressIfPrepared()
        }
        renderSubtitlesNow()
    }

    private fun rebuildRightPanelContent() {
        panelContentBox.removeAllViews()
        panelRows.clear()
        styleValueViews.clear()
        syncStatusTextView = null
        syncStepTextView = null
        panelSubTitleView.visibility = View.GONE

        when (activePanel) {
            PanelMode.SUB_TRACK -> buildSubtitleTrackPanel()
            PanelMode.SUB_SYNC -> buildSubtitleSyncPanel()
            PanelMode.SUB_STYLE -> buildSubtitleStylePanel()
            PanelMode.AUDIO -> buildAudioPanel()
            PanelMode.RATIO -> buildRatioPanel()
            PanelMode.EPISODE -> buildEpisodePanel()
            PanelMode.NONE -> Unit
        }
        if (panelRows.isNotEmpty()) {
            panelSelectedIndex = panelSelectedIndex.coerceIn(0, panelRows.lastIndex)
            updatePanelHighlight()
        }
    }

    private fun buildSubtitleTrackPanel() {
        panelTitleView.text = "字幕选择"
        // 不再显示“当前：...”重复行，直接用列表打钩表明当前选中项
        panelSubTitleView.visibility = View.GONE
        panelSelectedIndex = subtitleOptions.indexOfFirst { it.id == activeSubtitleOption.id }.coerceAtLeast(0)

        subtitleOptions.forEachIndexed { idx, opt ->
            val mark = if (opt.id == activeSubtitleOption.id) "✓ " else "   "
            // 外挂字幕名通常很长且仅结尾不同：强制单行中间省略（头 + ... + 完整结尾）
            val row = createSimplePanelRow(
                label = mark + opt.label,
                isActive = opt.id == activeSubtitleOption.id,
                singleLineMiddle = true
            ) {
                panelSelectedIndex = idx
                selectSubtitleOption(opt, manual = true)
                closeRightPanel()
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }
        panelFooterView.text = "上下选择 · 确定生效 · 返回关闭"
    }

    private fun buildSubtitleSyncPanel() {
        panelTitleView.text = "字幕同步"
        // 去掉“当前：...”提示行，保持极简紧凑
        panelSubTitleView.visibility = View.GONE

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(this@PlayerActivity, UiKit.BG_CARD, 8, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 14)
            )
        }

        val statusTv = TextView(this).apply {
            text = formatSyncLabel(subtitleDelayMs)
            textSize = 20f
            setTextColor(UiKit.ACCENT_BLUE)
            gravity = Gravity.CENTER
        }
        syncStatusTextView = statusTv
        box.addView(statusTv)

        val stepTv = TextView(this).apply {
            text = "◀ 左键提前(字慢了)    右键推迟(字快了) ▶"
            textSize = 12f
            setTextColor(UiKit.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@PlayerActivity, 8), 0, UiKit.dp(this@PlayerActivity, 10))
        }
        syncStepTextView = stepTv
        box.addView(stepTv)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun miniBtn(txt: String, action: () -> Unit): Button = Button(this).apply {
            text = txt
            textSize = 12f
            isAllCaps = false
            isFocusable = false
            setTextColor(UiKit.TEXT_PRIMARY)
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#26354D"), 6, UiKit.BORDER_NORMAL, 1)
            setPadding(UiKit.dp(this@PlayerActivity, 10), UiKit.dp(this@PlayerActivity, 6), UiKit.dp(this@PlayerActivity, 10), UiKit.dp(this@PlayerActivity, 6))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = UiKit.dp(this@PlayerActivity, 4)
                rightMargin = UiKit.dp(this@PlayerActivity, 4)
            }
            setOnClickListener { action() }
        }
        btnRow.addView(miniBtn("◀ 提前0.1s") { stepSyncBy(-100L) })
        btnRow.addView(miniBtn("归零") { resetSyncOffset() })
        btnRow.addView(miniBtn("推迟0.1s ▶") { stepSyncBy(+100L) })
        box.addView(btnRow)

        panelContentBox.addView(box)
        panelFooterView.text = "短按0.1s · 长按加速 · 确定归零 · 关闭自动记住"
    }

    private fun buildSubtitleStylePanel() {
        panelTitleView.text = "字幕样式"
        updateStylePanelSubtitleTip()

        val labels = listOf("文字大小", "垂直位置", "文字颜色", "文字描边", "文字背景", "ASS 样式")
        labels.forEachIndexed { idx, label ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    UiKit.dp(this@PlayerActivity, 12),
                    UiKit.dp(this@PlayerActivity, 10),
                    UiKit.dp(this@PlayerActivity, 12),
                    UiKit.dp(this@PlayerActivity, 10)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiKit.dp(this@PlayerActivity, 6) }
                setOnClickListener {
                    panelSelectedIndex = idx
                    updatePanelHighlight()
                    adjustStyleRow(idx, +1)
                }
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(UiKit.TEXT_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val valTv = TextView(this).apply {
                textSize = 14f
                setTextColor(UiKit.ACCENT_BLUE)
                gravity = Gravity.END
            }
            row.addView(valTv)
            panelRows.add(row)
            styleValueViews.add(valTv)
            panelContentBox.addView(row)
        }
        refreshStyleRowValues()
        panelFooterView.text = "上下选项 · 左右实时调节 · 返回关闭"
    }

    private fun isCurrentSubtitleAss(): Boolean {
        return when (activeSubtitleOption.kind) {
            SubtitleSourceKind.EXTERNAL -> {
                val ext = MediaFormats.extOf(activeSubtitleOption.externalName)
                ext == "ass" || ext == "ssa"
            }
            SubtitleSourceKind.EMBEDDED_LOCAL, SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                val codec = activeSubtitleOption.embeddedTrack?.codec ?: ""
                codec.equals("ASS", ignoreCase = true) || codec.equals("SSA", ignoreCase = true)
            }
            else -> false
        }
    }

    private fun updateStylePanelSubtitleTip() {
        panelSubTitleView.visibility = View.VISIBLE
        if (isCurrentSubtitleAss()) {
            if (subtitleSettings.preserveAssStyle) {
                panelSubTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                panelSubTitleView.text = "当前为 ASS 字幕（保留自带样式）：文字颜色等部分选项暂不生效，如需覆盖请将“ASS 样式”改为“统一覆盖”。调节后全局保存。"
            } else {
                panelSubTitleView.setTextColor(UiKit.ACCENT_GREEN)
                panelSubTitleView.text = "当前为 ASS 字幕（已统一覆盖）：所有样式选项均生效，调节后全局保存。"
            }
        } else {
            panelSubTitleView.setTextColor(UiKit.ACCENT_GREEN)
            panelSubTitleView.text = "左侧字幕实时预览，调节后全局保存。"
        }
    }

    private fun buildAudioPanel() {
        refreshAudioTracks()
        panelTitleView.text = "选择音轨（音频直通）"

        if (audioTracks.isEmpty()) {
            panelSubTitleView.visibility = View.VISIBLE
            panelSubTitleView.setTextColor(UiKit.TEXT_SECONDARY)
            panelSubTitleView.text = "当前视频仅检测到默认音轨"
            panelFooterView.text = "按返回键关闭"
            return
        }

        panelSelectedIndex = audioTracks
            .indexOfFirst { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }
            .coerceAtLeast(0)

        audioTracks.forEachIndexed { idx, opt ->
            val isSel = opt.mediaPlayerIndex >= 0 && opt.mediaPlayerIndex == selectedAudioMpIndex
            val mark = when {
                opt.mediaPlayerIndex < 0 -> "× "
                isSel -> "✓ "
                else -> "   "
            }
            val row = createSimplePanelRow(mark + opt.label, isActive = isSel, isDisabled = opt.mediaPlayerIndex < 0) {
                panelSelectedIndex = idx
                commitAudioSelection(opt)
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }

        val hasMissing = audioTracks.any { it.mediaPlayerIndex < 0 }
        panelFooterView.text = if (hasMissing) {
            "上下选择 · 确定切换 | $rawTrackSummary"
        } else {
            "上下选择 · 确定切换并保持音频直通 · 返回关闭"
        }
    }

    private fun buildRatioPanel() {
        panelTitleView.text = "画面比例"
        val all = AspectMode.values()
        panelSelectedIndex = aspectMode.ordinal

        all.forEachIndexed { idx, mode ->
            val isSel = mode == aspectMode
            val mark = if (isSel) "✓ " else "   "
            val row = createSimplePanelRow(mark + mode.label, isActive = isSel) {
                panelSelectedIndex = idx
                applyRatioSelection(mode, closeAfter = true)
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }
        panelFooterView.text = "上下实时切换对比 · 确定/返回关闭"
    }

    private fun buildEpisodePanel() {
        panelTitleView.text = "选集（共 ${playlist.size} 集）"
        panelSelectedIndex = playlistIndex

        playlist.forEachIndexed { idx, item ->
            val isCur = idx == playlistIndex
            val prefix = if (isCur) "▶ " else "${idx + 1}. "
            val row = createSimplePanelRow(prefix + item.name, isActive = isCur, singleLineMiddle = true) {
                panelSelectedIndex = idx
                closeRightPanel()
                if (idx != playlistIndex) switchToEpisode(idx)
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }
        panelFooterView.text = "上下选集 · 确定播放 · 返回关闭"
    }

    private fun createSimplePanelRow(
        label: String,
        isActive: Boolean = false,
        isDisabled: Boolean = false,
        singleLineMiddle: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@PlayerActivity, 6) }
            addView(TextView(this@PlayerActivity).apply {
                text = label
                textSize = 14f
                if (singleLineMiddle) {
                    isSingleLine = true
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                } else {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setTextColor(
                    when {
                        isDisabled -> UiKit.TEXT_MUTED
                        isActive -> Color.parseColor("#80D8FF")
                        else -> UiKit.TEXT_PRIMARY
                    }
                )
            })
            setOnClickListener { onClick() }
        }
    }

    private fun updatePanelHighlight() {
        panelRows.forEachIndexed { idx, row ->
            val selected = idx == panelSelectedIndex
            row.background = if (selected) {
                UiKit.roundedBg(this, Color.parseColor("#26354D"), 6, UiKit.ACCENT_BLUE, 2)
            } else {
                UiKit.roundedBg(this, UiKit.BG_CARD, 6, UiKit.BORDER_NORMAL, 1)
            }
        }
        val targetRow = panelRows.getOrNull(panelSelectedIndex) ?: return
        panelScrollView.post {
            val top = targetRow.top
            val bottom = targetRow.bottom
            val scrollY = panelScrollView.scrollY
            val visH = panelScrollView.height
            if (visH <= 0) return@post
            if (top < scrollY) {
                panelScrollView.smoothScrollTo(0, top)
            } else if (bottom > scrollY + visH) {
                panelScrollView.smoothScrollTo(0, bottom - visH)
            }
        }
    }

    private fun refreshStyleRowValues() {
        val values = listOf(
            "◀ ${subtitleSettings.scalePercent}% ▶",
            "◀ 距底 ${subtitleSettings.bottomMarginPercent}% ▶",
            "◀ ${subtitleSettings.colorLabel()} ▶",
            "◀ ${subtitleSettings.strokeLabel()} ▶",
            "◀ ${subtitleSettings.bgLabel()} ▶",
            if (subtitleSettings.preserveAssStyle) "◀ 保留大小颜色 ▶" else "◀ 统一覆盖 ▶"
        )
        values.forEachIndexed { i, v -> styleValueViews.getOrNull(i)?.text = v }
    }

    private fun adjustStyleRow(rowIdx: Int, delta: Int) {
        when (rowIdx) {
            0 -> applySubtitleSettings(
                subtitleSettings.copy(scalePercent = (subtitleSettings.scalePercent + delta * 10).coerceIn(60, 200))
            )
            1 -> applySubtitleSettings(
                subtitleSettings.copy(bottomMarginPercent = (subtitleSettings.bottomMarginPercent + delta * 2).coerceIn(2, 45))
            )
            2 -> {
                val len = SubtitleSettings.COLOR_VALUES.size
                applySubtitleSettings(subtitleSettings.copy(colorIndex = (subtitleSettings.colorIndex + delta + len) % len))
            }
            3 -> {
                val len = SubtitleSettings.STROKE_LABELS.size
                applySubtitleSettings(subtitleSettings.copy(strokeMode = (subtitleSettings.strokeMode + delta + len) % len))
            }
            4 -> {
                val len = SubtitleSettings.BG_LABELS.size
                applySubtitleSettings(subtitleSettings.copy(bgMode = (subtitleSettings.bgMode + delta + len) % len))
            }
            5 -> applySubtitleSettings(subtitleSettings.copy(preserveAssStyle = !subtitleSettings.preserveAssStyle))
        }
        refreshStyleRowValues()
        if (activePanel == PanelMode.SUB_STYLE) {
            updateStylePanelSubtitleTip()
        }
        renderSubtitlesNow()
    }

    private fun handleSyncKeyStep(direction: Int, repeatCount: Int) {
        val now = System.currentTimeMillis()
        if (repeatCount == 0 || syncHoldStartMs == 0L) {
            syncHoldStartMs = now
            syncLastStepMs = 0L
        }
        if (repeatCount > 0 && now - syncLastStepMs < 130L) return
        syncLastStepMs = now

        val held = now - syncHoldStartMs
        val stepMs = when {
            held >= 2000L -> 1000L
            held >= 800L -> 500L
            else -> 100L
        }
        stepSyncBy(direction * stepMs)
        syncStepTextView?.text = if (stepMs > 100L) {
            "加速微调中：当前步进 ${String.format(Locale.US, "%.1fs", stepMs / 1000.0)}"
        } else {
            "◀ 左键提前(字慢了)    右键推迟(字快了) ▶"
        }
    }

    private fun stepSyncBy(deltaMs: Long) {
        subtitleDelayMs = (subtitleDelayMs + deltaMs).coerceIn(-180_000L, 180_000L)
        syncStatusTextView?.text = formatSyncLabel(subtitleDelayMs)
        updateSyncButtonLabel()
        renderSubtitlesNow()
        updateTelemetryText()
    }

    private fun resetSyncOffset() {
        subtitleDelayMs = 0L
        syncStatusTextView?.text = formatSyncLabel(0L)
        syncStepTextView?.text = "已归零（正常 0.0s）"
        updateSyncButtonLabel()
        renderSubtitlesNow()
        updateTelemetryText()
        saveCurrentProgressIfPrepared()
    }

    private fun commitAudioSelection(chosen: AudioTrackOption) {
        if (chosen.mediaPlayerIndex < 0) {
            Toast.makeText(this, "当前设备内核未暴露该音轨", Toast.LENGTH_LONG).show()
            return
        }
        try {
            mediaPlayer?.selectTrack(chosen.mediaPlayerIndex)
            selectedAudioMpIndex = chosen.mediaPlayerIndex
            refreshAudioTracks()
            showAlertBanner("已切换音轨：${chosen.label}")
            closeRightPanel()
        } catch (e: Exception) {
            Toast.makeText(this, "切换音轨失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun applyRatioSelection(mode: AspectMode, closeAfter: Boolean) {
        aspectMode = mode
        ratioBtn.text = "比例：${aspectMode.label}"
        applyAspectRatio()
        if (closeAfter) {
            showAlertBanner("画面比例：${aspectMode.label}")
            closeRightPanel()
        } else {
            val all = AspectMode.values()
            panelRows.forEachIndexed { idx, row ->
                val tv = row.getChildAt(0) as? TextView ?: return@forEachIndexed
                val m = all[idx]
                val isSel = m == aspectMode
                tv.text = (if (isSel) "✓ " else "   ") + m.label
                tv.setTextColor(if (isSel) Color.parseColor("#80D8FF") else UiKit.TEXT_PRIMARY)
            }
        }
    }

    private fun applySubtitleSettings(updated: SubtitleSettings) {
        subtitleSettings = updated
        subtitleOverlay.updateSettings(updated)
        AppStore.saveSubtitleSettings(this, updated)
    }

    private fun formatSyncLabel(delayMs: Long): String {
        val absSec = kotlin.math.abs(delayMs) / 1000.0
        return when {
            delayMs > 0L -> String.format(Locale.US, "字幕推迟 %.1fs", absSec)
            delayMs < 0L -> String.format(Locale.US, "字幕提前 %.1fs", absSec)
            else -> "正常 0.0s"
        }
    }

    private fun updateSyncButtonLabel() {
        subSyncBtn.text = if (subtitleDelayMs == 0L) {
            "字幕同步"
        } else {
            val absSec = kotlin.math.abs(subtitleDelayMs) / 1000.0
            if (subtitleDelayMs < 0L) String.format(Locale.US, "同步:提前%.1fs", absSec)
            else String.format(Locale.US, "同步:推迟%.1fs", absSec)
        }
    }

    // ==================== 底部胶囊模式 ====================

    private fun createCapsuleButton(label: String, onClick: () -> Unit): Button {
        return UiKit.tvButton(this, label, onClick = onClick).apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = UiKit.dp(this@PlayerActivity, 10)
            }
        }
    }

    private fun setCapsulesFocusable(enabled: Boolean) {
        val all = listOf(subTrackBtn, subSyncBtn, subStyleBtn, audioBtn, ratioBtn, episodeBtn)
        all.forEach { btn ->
            btn.isFocusable = enabled
            btn.isFocusableInTouchMode = false
        }
    }

    private fun enterCapsuleMode() {
        if (activePanel != PanelMode.NONE) closeRightPanel()
        capsuleMode = true
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        setCapsulesFocusable(true)
        hintText.text = "设置栏：左右选择项目，确定展开右上角面板，上键/菜单/返回关闭"
        subTrackBtn.requestFocus()
    }

    private fun exitCapsuleMode() {
        capsuleMode = false
        setCapsulesFocusable(false)
        hintText.text = "确定:暂停  左右短/长按:加速快进退  上键:状态条  下/菜单键:播放设置  返回:退出"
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
        closeRightPanel()
        headerInfo = MediaHeaderInfo()
        audioTracks.clear()
        selectedAudioMpIndex = -1
        rawTrackSummary = ""

        subtitleLoadGen.incrementAndGet()
        externalSubEntries = emptyList()
        subtitleOptions.clear()
        subtitleOptions.add(SubtitleTrackOption("off", "关闭字幕", SubtitleSourceKind.OFF))
        activeSubtitleOption = subtitleOptions.first()
        userManuallyPickedSubtitle = false
        staticSubtitleCues = emptyList()
        liveSniffer = null
        subtitleDelayMs = 0L
        subtitleLoadingNote = ""
        subtitleOverlay.updateCues(emptyList())

        titleText.text = fileName
        subTrackBtn.text = "字幕选择"
        updateSyncButtonLabel()
        audioBtn.text = "音轨：探测中"
        episodeBtn.text = "选集 (${playlistIndex + 1}/${playlist.size})"

        val curPath = filePath
        val curName = fileName

        // 1. 后台扫描同目录外挂字幕
        Thread {
            try {
                val src: MediaSource = when (shortcut.type) {
                    SourceType.LOCAL -> LocalMediaSource()
                    SourceType.SMB -> SmbMediaSource(shortcut)
                }
                val parent = MediaPathHelper.parentDir(shortcut.type, curPath)
                val subs = src.listSubtitles(parent)
                if (curPath == filePath) {
                    runOnUiThread {
                        externalSubEntries = subs
                        rebuildSubtitleOptionsAndAutoSelect()
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()

        // 2. 后台解析 MKV/MP4 文件头
        Thread {
            try {
                val src: MediaSource = when (shortcut.type) {
                    SourceType.LOCAL -> LocalMediaSource()
                    SourceType.SMB -> SmbMediaSource(shortcut)
                }
                val parsed = MediaHeaderParser.parse(src, curPath, curName)
                if (curPath == filePath) {
                    headerInfo = parsed
                    val isMkv = MediaFormats.extOf(curName) in setOf("mkv", "webm")
                    if (shortcut.type == SourceType.SMB && isMkv && parsed.subtitleTracks.any { !it.isGraphic }) {
                        val sniffer = MkvLiveSubtitleSniffer(parsed.timecodeScale, parsed.subtitleTracks)
                        liveSniffer = sniffer
                        AdaptiveCacheProxy.setLiveSubtitleSniffer(sniffer, replayCached = true)
                    }
                    runOnUiThread {
                        if (isPrepared) refreshAudioTracks()
                        rebuildSubtitleOptionsAndAutoSelect()
                        if (activePanel == PanelMode.AUDIO) rebuildRightPanelContent()
                        updateTelemetryText()
                    }
                }
            } catch (_: Throwable) {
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
                    fileLength = exactLen,
                    sniffer = liveSniffer
                ) { alertMsg ->
                    runOnUiThread { showAlertBanner(alertMsg) }
                }
                runOnUiThread {
                    if (!isFinishing && surfaceReady) {
                        prepareMediaPlayer(holder, localFile = null, httpUrl = proxyUrl)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "打开 SMB 视频失败：${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }

    // ==================== 字幕轨发现、加载与渲染 ====================

    private fun rebuildSubtitleOptionsAndAutoSelect() {
        val list = mutableListOf<SubtitleTrackOption>()
        list.add(SubtitleTrackOption("off", "关闭字幕", SubtitleSourceKind.OFF))

        val videoBase = MediaFormats.baseNameOf(fileName).lowercase(Locale.ROOT)
        val matchedExternals = externalSubEntries.filter {
            val sb = MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT)
            sb == videoBase || sb.startsWith("$videoBase.")
        }
        val otherExternals = externalSubEntries.filterNot { it in matchedExternals }

        matchedExternals.forEach { e ->
            list.add(
                SubtitleTrackOption(
                    id = "ext:${e.path}",
                    label = "外挂 · ${e.name}",
                    kind = SubtitleSourceKind.EXTERNAL,
                    externalPath = e.path,
                    externalName = e.name
                )
            )
        }

        val isMp4 = MediaFormats.extOf(fileName) in setOf("mp4", "m4v", "mov")
        headerInfo.subtitleTracks.forEachIndexed { idx, t ->
            val kind = when {
                t.isGraphic -> SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
                isMp4 || shortcut.type == SourceType.LOCAL -> SubtitleSourceKind.EMBEDDED_LOCAL
                else -> SubtitleSourceKind.EMBEDDED_SMB_LIVE
            }
            val prefix = when (kind) {
                SubtitleSourceKind.EMBEDDED_SMB_LIVE -> "内嵌(流式) · "
                SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED -> "内嵌(图形暂不支持) · "
                else -> "内嵌 · "
            }
            list.add(
                SubtitleTrackOption(
                    id = "emb:${t.trackNumber}:${t.index}",
                    label = prefix + t.displayLabel(idx + 1),
                    kind = kind,
                    embeddedTrack = t
                )
            )
        }

        otherExternals.forEach { e ->
            list.add(
                SubtitleTrackOption(
                    id = "ext:${e.path}",
                    label = "同目录 · ${e.name}",
                    kind = SubtitleSourceKind.EXTERNAL,
                    externalPath = e.path,
                    externalName = e.name
                )
            )
        }

        subtitleOptions.clear()
        subtitleOptions.addAll(list)

        if (!userManuallyPickedSubtitle) {
            val bestExt = list.firstOrNull { it.kind == SubtitleSourceKind.EXTERNAL && it.label.startsWith("外挂 ·") }
            val bestEmb = pickPreferredEmbedded(list)
            val candidate = bestExt ?: bestEmb
            if (candidate != null && candidate.id != activeSubtitleOption.id) {
                val alreadyHasMatchedExt = activeSubtitleOption.kind == SubtitleSourceKind.EXTERNAL &&
                    activeSubtitleOption.label.startsWith("外挂 ·")
                if (!alreadyHasMatchedExt) {
                    selectSubtitleOption(candidate, manual = false)
                    if (activePanel == PanelMode.SUB_TRACK) rebuildRightPanelContent()
                    return
                }
            }
        }
        updateSubtitleButtonLabel()
        if (activePanel == PanelMode.SUB_TRACK) rebuildRightPanelContent()
    }

    private fun pickPreferredEmbedded(list: List<SubtitleTrackOption>): SubtitleTrackOption? {
        val textEmbedded = list.filter {
            it.kind == SubtitleSourceKind.EMBEDDED_LOCAL || it.kind == SubtitleSourceKind.EMBEDDED_SMB_LIVE
        }
        if (textEmbedded.isEmpty()) return null
        val chinese = textEmbedded.firstOrNull { opt ->
            val t = opt.embeddedTrack ?: return@firstOrNull false
            val hay = "${t.language} ${t.name}".lowercase(Locale.ROOT)
            hay.contains("chi") || hay.contains("zho") || hay.contains("zh") ||
                hay.contains("chs") || hay.contains("cht") || hay.contains("中") || hay.contains("简") || hay.contains("繁")
        }
        return chinese ?: textEmbedded.first()
    }

    private fun selectSubtitleOption(option: SubtitleTrackOption, manual: Boolean) {
        if (manual) userManuallyPickedSubtitle = true
        if (option.kind == SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED) {
            Toast.makeText(this, "该轨道为 PGS/VobSub 图形字幕，暂不支持文字自绘，请改选文本或外挂字幕。", Toast.LENGTH_LONG).show()
            return
        }

        activeSubtitleOption = option
        subtitleLoadingNote = ""
        val gen = subtitleLoadGen.incrementAndGet()
        updateSubtitleButtonLabel()
        if (activePanel == PanelMode.SUB_STYLE) updateStylePanelSubtitleTip()

        when (option.kind) {
            SubtitleSourceKind.OFF -> {
                staticSubtitleCues = emptyList()
                subtitleOverlay.updateCues(emptyList())
            }
            SubtitleSourceKind.EXTERNAL -> {
                staticSubtitleCues = emptyList()
                subtitleLoadingNote = "加载外挂字幕..."
                val path = option.externalPath
                val name = option.externalName
                Thread {
                    try {
                        val src: MediaSource = when (shortcut.type) {
                            SourceType.LOCAL -> LocalMediaSource()
                            SourceType.SMB -> SmbMediaSource(shortcut)
                        }
                        val bytes = src.readSmallFile(path)
                        val text = SmartCharsetDecoder.decode(bytes)
                        val ext = MediaFormats.extOf(name)
                        val cues = if (ext == "ass" || ext == "ssa") {
                            AssParser.parseFullFile(text)
                        } else {
                            SrtParser.parse(text)
                        }
                        if (subtitleLoadGen.get() == gen) {
                            staticSubtitleCues = cues
                            runOnUiThread {
                                subtitleLoadingNote = ""
                                updateSubtitleButtonLabel()
                                if (manual) showAlertBanner("已加载外挂字幕（${cues.size} 条）")
                                renderSubtitlesNow()
                            }
                        }
                    } catch (e: Throwable) {
                        if (subtitleLoadGen.get() == gen) {
                            runOnUiThread {
                                subtitleLoadingNote = "加载失败"
                                Toast.makeText(this, "读取外挂字幕失败：${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }.start()
            }
            SubtitleSourceKind.EMBEDDED_LOCAL -> {
                val track = option.embeddedTrack ?: return
                staticSubtitleCues = emptyList()
                subtitleLoadingNote = "高速提取内嵌字幕..."
                val curPath = filePath
                val curName = fileName
                val curHeader = headerInfo
                Thread {
                    try {
                        val isMp4 = MediaFormats.extOf(curName) in setOf("mp4", "m4v", "mov")
                        val cues = if (isMp4) {
                            val src: MediaSource = when (shortcut.type) {
                                SourceType.LOCAL -> LocalMediaSource()
                                SourceType.SMB -> SmbMediaSource(shortcut)
                            }
                            LocalSubtitleExtractor.extractMp4Track(src, curPath, track.trackNumber)
                        } else {
                            LocalSubtitleExtractor.extractLocalMkvTrack(
                                context = applicationContext,
                                filePath = curPath,
                                headerInfo = curHeader,
                                targetTrack = track,
                                isCancelled = { subtitleLoadGen.get() != gen || isFinishing }
                            )
                        }
                        if (subtitleLoadGen.get() == gen) {
                            staticSubtitleCues = cues
                            runOnUiThread {
                                subtitleLoadingNote = ""
                                updateSubtitleButtonLabel()
                                if (cues.isNotEmpty()) {
                                    showAlertBanner("内嵌字幕提取完成（${cues.size} 条）")
                                }
                                renderSubtitlesNow()
                            }
                        }
                    } catch (e: Throwable) {
                        if (subtitleLoadGen.get() == gen) {
                            runOnUiThread {
                                subtitleLoadingNote = "提取失败"
                                Toast.makeText(this, "提取内嵌字幕失败：${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }.start()
            }
            SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                staticSubtitleCues = emptyList()
                if (manual) showAlertBanner("已切换流式内嵌字幕（随缓冲实时提取）")
                renderSubtitlesNow()
            }
            SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED -> Unit
        }
    }

    private fun updateSubtitleButtonLabel() {
        val textAvailCount = subtitleOptions.count {
            it.kind != SubtitleSourceKind.OFF && it.kind != SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
        }
        val graphicCount = subtitleOptions.count {
            it.kind == SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
        }
        subTrackBtn.text = when {
            activeSubtitleOption.kind == SubtitleSourceKind.OFF -> when {
                textAvailCount > 0 -> "字幕选择(关/$textAvailCount)"
                graphicCount > 0 -> "字幕(仅图形$graphicCount)"
                else -> "字幕选择(无)"
            }
            subtitleLoadingNote.isNotBlank() -> "字幕(提取中)"
            else -> "字幕选择($textAvailCount)"
        }
    }

    private fun renderSubtitlesNow() {
        val allowPreview = activePanel == PanelMode.SUB_STYLE

        if (activeSubtitleOption.kind == SubtitleSourceKind.OFF) {
            subtitleOverlay.updateCues(if (allowPreview) previewCues else emptyList())
            return
        }

        val mp = mediaPlayer
        val posMs = if (isPrepared && mp != null) {
            try { mp.currentPosition.toLong() } catch (_: Exception) { 0L }
        } else 0L

        val queryMs = posMs - subtitleDelayMs

        val active: List<SubtitleCue> = when (activeSubtitleOption.kind) {
            SubtitleSourceKind.EXTERNAL, SubtitleSourceKind.EMBEDDED_LOCAL -> {
                queryStaticCues(staticSubtitleCues, queryMs)
            }
            SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                val tn = activeSubtitleOption.embeddedTrack?.trackNumber ?: -1
                if (tn > 0) liveSniffer?.queryActiveCues(tn, queryMs).orEmpty() else emptyList()
            }
            else -> emptyList()
        }

        if (active.isEmpty() && allowPreview) {
            subtitleOverlay.updateCues(previewCues)
        } else {
            subtitleOverlay.updateCues(active)
        }
    }

    private fun queryStaticCues(cues: List<SubtitleCue>, timeMs: Long): List<SubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= timeMs) lo = mid + 1 else hi = mid
        }
        val result = mutableListOf<SubtitleCue>()
        var i = lo - 1
        while (i >= 0) {
            val c = cues[i]
            if (timeMs - c.startMs > 30_000L && c.endMs < timeMs) break
            if (timeMs in c.startMs..c.endMs) {
                result.add(c)
            }
            i--
        }
        return if (result.size <= 1) result else result.reversed()
    }

    // ==================== 播放内核初始化 ====================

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
                disableSystemSubtitles(player)

                val dur = player.duration.coerceAtLeast(0)
                seekBar.max = dur
                totalTimeText.text = MediaFormats.formatDuration(dur.toLong())
                hintText.text = "确定:暂停  左右短/长按:加速快进退  上键:状态条  下/菜单键:播放设置  返回:退出"

                refreshAudioTracks()
                player.start()

                val saved = AppStore.getProgress(this, AppStore.videoKeyOf(shortcut, filePath))
                val notes = mutableListOf<String>()
                if (saved != null) {
                    if (saved.subtitleDelayMs != 0L) {
                        subtitleDelayMs = saved.subtitleDelayMs
                        updateSyncButtonLabel()
                        notes.add("已沿用${formatSyncLabel(subtitleDelayMs)}")
                    }
                    if (saved.positionMs > 5_000L && dur > 20_000 && saved.positionMs < dur - 15_000L) {
                        seekToPos(saved.positionMs.toInt())
                        notes.add("已续播至 ${MediaFormats.formatDuration(saved.positionMs)}")
                    }
                }
                if (notes.isNotEmpty()) {
                    showAlertBanner(notes.joinToString(" · "))
                }

                lastProgressSaveMs = System.currentTimeMillis()
                handler.post(tickRunnable)
                handler.post(subtitleTickRunnable)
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

    private fun disableSystemSubtitles(player: MediaPlayer) {
        try {
            val subIdx = player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE)
            if (subIdx >= 0) player.deselectTrack(subIdx)
        } catch (_: Exception) {
        }
        try {
            val txtIdx = player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT)
            if (txtIdx >= 0) player.deselectTrack(txtIdx)
        } catch (_: Exception) {
        }
    }

    // ==================== 音轨识别 ====================

    private fun refreshAudioTracks() {
        val mp = mediaPlayer ?: return
        audioTracks.clear()
        val tracks = try { mp.trackInfo } catch (_: Exception) { emptyArray() }

        val parsedAudios = headerInfo.audioTracks
        val audioMpCandidates = mutableListOf<Pair<Int, Boolean>>()
        val unknownCandidates = mutableListOf<Int>()
        val diagParts = mutableListOf<String>()

        for (i in tracks.indices) {
            val t = tracks[i]
            val mime = try { t.format?.getString(MediaFormat.KEY_MIME) ?: "" } catch (_: Exception) { "" }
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

        if (parsedAudios.size > audioMpCandidates.size && unknownCandidates.isNotEmpty()) {
            val need = parsedAudios.size - audioMpCandidates.size
            unknownCandidates.take(need).forEach { idx -> audioMpCandidates.add(idx to true) }
        }

        rawTrackSummary = "内核上报(${tracks.size}): ${diagParts.joinToString(" ")} | 文件头音轨: ${parsedAudios.size}条"

        val validIndices = audioMpCandidates.map { it.first }
        val sysSelected = try { mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) } catch (_: Exception) { -1 }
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
            selectableCount == totalCount -> "(${curOrder.coerceAtLeast(0) + 1}/$totalCount)"
            else -> "(可选$selectableCount/共$totalCount)"
        }

        audioBtn.text = if (currentOpt != null) "音轨$badge:${currentOpt.shortFormat}" else "音轨"
        updateTelemetryText()
    }

    // ==================== 画面比例与连播 ====================

    private fun applyAspectRatio() {
        val screenW = rootLayout.width
        val screenH = rootLayout.height
        if (screenW <= 0 || screenH <= 0) return

        val screenRatio = screenW.toFloat() / screenH
        val targetW: Int
        val targetH: Int

        when (aspectMode) {
            AspectMode.FILL -> {
                targetW = screenW; targetH = screenH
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
        if (surfaceReady) startPlayback(surfaceView.holder)
    }

    // ==================== 遥控器按键分发 ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (activePanel != PanelMode.NONE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                closeRightPanel()
                return true
            }
            return when (activePanel) {
                PanelMode.SUB_SYNC -> {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            handleSyncKeyStep(-1, event?.repeatCount ?: 0); true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            handleSyncKeyStep(+1, event?.repeatCount ?: 0); true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            resetSyncOffset(); true
                        }
                        else -> true
                    }
                }
                PanelMode.SUB_STYLE -> {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex - 1 + panelRows.size) % panelRows.size
                                updatePanelHighlight()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex + 1) % panelRows.size
                                updatePanelHighlight()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            adjustStyleRow(panelSelectedIndex, -1); true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            adjustStyleRow(panelSelectedIndex, +1); true
                        }
                        else -> true
                    }
                }
                PanelMode.SUB_TRACK, PanelMode.AUDIO, PanelMode.RATIO, PanelMode.EPISODE -> {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex - 1 + panelRows.size) % panelRows.size
                                updatePanelHighlight()
                                if (activePanel == PanelMode.RATIO) {
                                    applyRatioSelection(AspectMode.values()[panelSelectedIndex], closeAfter = false)
                                }
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex + 1) % panelRows.size
                                updatePanelHighlight()
                                if (activePanel == PanelMode.RATIO) {
                                    applyRatioSelection(AspectMode.values()[panelSelectedIndex], closeAfter = false)
                                }
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            when (activePanel) {
                                PanelMode.SUB_TRACK -> {
                                    subtitleOptions.getOrNull(panelSelectedIndex)?.let {
                                        selectSubtitleOption(it, manual = true)
                                        closeRightPanel()
                                    }
                                }
                                PanelMode.AUDIO -> {
                                    audioTracks.getOrNull(panelSelectedIndex)?.let { commitAudioSelection(it) }
                                }
                                PanelMode.RATIO -> {
                                    applyRatioSelection(AspectMode.values()[panelSelectedIndex], closeAfter = true)
                                }
                                PanelMode.EPISODE -> {
                                    val targetIdx = panelSelectedIndex
                                    closeRightPanel()
                                    if (targetIdx != playlistIndex) switchToEpisode(targetIdx)
                                }
                                else -> Unit
                            }
                            true
                        }
                        else -> true
                    }
                }
                PanelMode.NONE -> false
            }
        }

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
                if (isSeekPreviewing) cancelSeekPreview() else finish()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (activePanel == PanelMode.SUB_SYNC &&
            (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            syncHoldStartMs = 0L
            syncStepTextView?.text = "◀ 左键提前(字慢了)    右键推迟(字快了) ▶"
            return true
        }
        if (activePanel == PanelMode.NONE && !capsuleMode && isSeekPreviewing && (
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

        if (repeatCount > 0 && now - seekLastStepTickMs < 150) return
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

        val subSyncTag = if (activeSubtitleOption.kind != SubtitleSourceKind.OFF && subtitleDelayMs != 0L) {
            " | ${formatSyncLabel(subtitleDelayMs)}"
        } else ""

        if (shortcut.type == SourceType.LOCAL) {
            topTelemetryBar.text = "本地直读 | $vCodec $resPart | 音轨: $audioLabel$subSyncTag"
            return
        }

        val stats = AdaptiveCacheProxy.currentStats()
        if (stats == null) {
            topTelemetryBar.text = "SMB 代理连接中... | $vCodec $resPart | 音轨: $audioLabel$subSyncTag"
        } else {
            val bufMb = stats.bufferedBytes / (1024.0 * 1024.0)
            val maxMb = stats.maxBytes / (1024.0 * 1024.0)
            val speedStr = MediaFormats.formatSpeed(stats.speedBytesPerSec)
            topTelemetryBar.text = String.format(
                Locale.US,
                "%s %s | 音轨: %s | 网速: %s | 缓存: %.1f/%.0fMB (%s)%s",
                vCodec, resPart, audioLabel, speedStr, bufMb, maxMb, stats.tierLabel, subSyncTag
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
        if (durationMs <= 0L && subtitleDelayMs == 0L) return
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
                shortcutJson = shortcut.toJson().toString(),
                subtitleDelayMs = subtitleDelayMs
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
        if (activePanel != PanelMode.NONE) return
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        if (!capsuleMode && !isSeekPreviewing) {
            handler.postDelayed(hideHudRunnable, 4000)
        }
    }

    private fun releaseAll(saveProgress: Boolean) {
        if (saveProgress) saveCurrentProgressIfPrepared()
        subtitleLoadGen.incrementAndGet()
        isPrepared = false
        isSeekPreviewing = false
        autoNextActive = false
        liveSniffer = null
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
