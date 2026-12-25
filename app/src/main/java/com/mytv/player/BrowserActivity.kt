package com.mytv.player

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class BrowserActivity : Activity() {

    private lateinit var shortcut: ShortcutItem
    private lateinit var mediaSource: MediaSource

    private lateinit var pathText: TextView
    private lateinit var statusText: TextView
    private lateinit var listView: ListView
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView

    // 右栏按需 TMDB 影片卡片
    private lateinit var tmdbCardBox: LinearLayout
    private lateinit var tmdbPosterView: ImageView
    private lateinit var tmdbTitleView: TextView
    private lateinit var tmdbScoreView: TextView
    private lateinit var tmdbOverviewView: TextView

    private val pathStack = mutableListOf<String>()
    private var currentPath: String = ""
    private var progressMap: Map<String, PlaybackRecord> = emptyMap()

    private val displayedEntries = mutableListOf<MediaEntry?>()
    private val currentVideos = mutableListOf<MediaEntry>()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private val handler = Handler(Looper.getMainLooper())
    private val tmdbLookupGen = AtomicInteger(0)
    private var pendingTmdbRunnable: Runnable? = null
    private val folderYearRegex = Regex("""(?:^|[^0-9])(19\d{2}|20[0-3]\d)(?:[^0-9]|$)""")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        if (resolved == null) {
            finish()
            return
        }
        shortcut = resolved
        mediaSource = MediaSourceFactory.create(shortcut)
        currentPath = shortcut.path

        setupUi()
        loadDirectory(currentPath)
    }

    override fun onResume() {
        super.onResume()
        progressMap = AppStore.getProgressMap(this)
        (listView.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
        val sel = listView.selectedItemPosition
        if (sel in displayedEntries.indices) {
            updateRightPane(displayedEntries[sel])
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelPendingTmdb()
    }

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_ROOT)
            setPadding(
                UiKit.dp(this@BrowserActivity, 28),
                UiKit.dp(this@BrowserActivity, 20),
                UiKit.dp(this@BrowserActivity, 28),
                UiKit.dp(this@BrowserActivity, 18)
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@BrowserActivity, 14))
        }

        val leftTitle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        leftTitle.addView(TextView(this).apply {
            text = shortcut.name
            textSize = 22f
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        pathText = TextView(this).apply {
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        leftTitle.addView(pathText)
        topBar.addView(leftTitle)

        val pinBtn = UiKit.tvButton(this, "保存并钉到首页", normalColor = Color.parseColor("#1D3557")) {
            pinCurrentFolderToHome()
        }
        topBar.addView(pinBtn)
        root.addView(topBar)

        statusText = TextView(this).apply {
            text = "正在加载目录..."
            textSize = 13f
            setTextColor(UiKit.ACCENT_ORANGE)
            setPadding(0, 0, 0, UiKit.dp(this@BrowserActivity, 8))
        }
        root.addView(statusText)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        listView = ListView(this).apply {
            divider = null
            selector = UiKit.listSelectorBg(this@BrowserActivity)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.63f).apply {
                rightMargin = UiKit.dp(this@BrowserActivity, 18)
            }
            setOnItemClickListener { _, _, position, _ ->
                handleItemClick(position)
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    updateRightPane(displayedEntries.getOrNull(position))
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        body.addView(listView)

        val rightScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            background = UiKit.roundedBg(this@BrowserActivity, UiKit.BG_CARD, 10, UiKit.BORDER_NORMAL, 1)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.37f)
        }

        val rightPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                UiKit.dp(this@BrowserActivity, 16),
                UiKit.dp(this@BrowserActivity, 16),
                UiKit.dp(this@BrowserActivity, 16),
                UiKit.dp(this@BrowserActivity, 16)
            )
        }

        // 按需 TMDB 影片信息区（仅在成功匹配电影后展示，查不到保持隐藏）
        tmdbCardBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(this@BrowserActivity, Color.parseColor("#131822"), 8, UiKit.BORDER_NORMAL, 1)
            setPadding(
                UiKit.dp(this@BrowserActivity, 12),
                UiKit.dp(this@BrowserActivity, 12),
                UiKit.dp(this@BrowserActivity, 12),
                UiKit.dp(this@BrowserActivity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@BrowserActivity, 12) }
            visibility = View.GONE
        }

        val tmdbHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        tmdbPosterView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#232B3A"))
            layoutParams = LinearLayout.LayoutParams(
                UiKit.dp(this@BrowserActivity, 82),
                UiKit.dp(this@BrowserActivity, 122)
            ).apply { rightMargin = UiKit.dp(this@BrowserActivity, 12) }
            visibility = View.GONE
        }
        tmdbHeaderRow.addView(tmdbPosterView)

        val tmdbMetaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tmdbTitleView = TextView(this).apply {
            textSize = 17f
            setTextColor(UiKit.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        tmdbScoreView = TextView(this).apply {
            textSize = 13f
            setTextColor(UiKit.ACCENT_ORANGE)
            setPadding(0, UiKit.dp(this@BrowserActivity, 5), 0, UiKit.dp(this@BrowserActivity, 4))
        }
        tmdbMetaCol.addView(tmdbTitleView)
        tmdbMetaCol.addView(tmdbScoreView)
        tmdbMetaCol.addView(TextView(this).apply {
            text = "数据来源：TMDB"
            textSize = 10f
            setTextColor(UiKit.TEXT_MUTED)
        })
        tmdbHeaderRow.addView(tmdbMetaCol)
        tmdbCardBox.addView(tmdbHeaderRow)

        tmdbOverviewView = TextView(this).apply {
            textSize = 13f
            setLineSpacing(UiKit.dp(this@BrowserActivity, 3).toFloat(), 1f)
            setTextColor(Color.parseColor("#CBD5E1"))
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, UiKit.dp(this@BrowserActivity, 10), 0, 0)
        }
        tmdbCardBox.addView(tmdbOverviewView)
        rightPane.addView(tmdbCardBox)

        detailTitle = TextView(this).apply {
            text = "文件详情"
            textSize = 16f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@BrowserActivity, 8))
        }
        detailMeta = TextView(this).apply {
            text = "遥控器上下键浏览，确定键进入文件夹或直接播放。"
            textSize = 13f
            setLineSpacing(UiKit.dp(this@BrowserActivity, 4).toFloat(), 1f)
            setTextColor(UiKit.TEXT_SECONDARY)
        }
        rightPane.addView(detailTitle)
        rightPane.addView(detailMeta)

        rightScroll.addView(rightPane)
        body.addView(rightScroll)
        root.addView(body)
        setContentView(root)
    }

    private fun loadDirectory(path: String) {
        currentPath = path
        pathText.text = formatBreadcrumb(path)
        statusText.setTextColor(UiKit.ACCENT_ORANGE)
        statusText.text = "正在读取目录..."
        progressMap = AppStore.getProgressMap(this)
        cancelPendingTmdb()
        tmdbCardBox.visibility = View.GONE

        Thread {
            try {
                val raw = mediaSource.listDirectory(path)
                val dirs = raw.filter { it.isDirectory }
                    .sortedWith(compareBy(NaturalOrderComparator) { it.name })
                val files = raw.filter { !it.isDirectory }
                    .sortedWith(compareBy(NaturalOrderComparator) { it.name })

                runOnUiThread {
                    displayedEntries.clear()
                    currentVideos.clear()
                    if (pathStack.isNotEmpty()) {
                        displayedEntries.add(null)
                    }
                    displayedEntries.addAll(dirs)
                    displayedEntries.addAll(files)
                    currentVideos.addAll(files)

                    statusText.setTextColor(UiKit.TEXT_SECONDARY)
                    statusText.text = if (shortcut.type == SourceType.FTP && dirs.isEmpty() && files.isEmpty() && FtpMediaSource.lastDiag.isNotBlank()) {
                        "共 0 个文件夹，0 个视频 | ${FtpMediaSource.lastDiag}"
                    } else {
                        "共 ${dirs.size} 个文件夹，${files.size} 个视频"
                    }
                    bindList()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.setTextColor(Color.parseColor("#EF9A9A"))
                    statusText.text = "读取失败：${e.message}"
                }
            }
        }.start()
    }

    private fun bindList() {
        val folderIcon = UiKit.createFolderIcon(this, 22)
        val videoIcon = UiKit.createVideoIcon(this, 22)
        val backIcon = UiKit.createBackIcon(this, 22)
        val iconPx = UiKit.dp(this, 22)

        listView.adapter = object : ArrayAdapter<MediaEntry?>(this, 0, displayedEntries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val entry = getItem(position)
                val outer = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        UiKit.dp(context, 14),
                        UiKit.dp(context, 11),
                        UiKit.dp(context, 14),
                        UiKit.dp(context, 11)
                    )
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val iconView = ImageView(context).apply {
                    setImageDrawable(
                        when {
                            entry == null -> backIcon
                            entry.isDirectory -> folderIcon
                            else -> videoIcon
                        }
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                        rightMargin = UiKit.dp(context, 12)
                    }
                }
                row.addView(iconView)

                val nameTv = TextView(context).apply {
                    textSize = 17f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(if (entry == null || entry.isDirectory) UiKit.TEXT_PRIMARY else Color.parseColor("#E3F2FD"))
                    text = entry?.name ?: "返回上一级"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(nameTv)

                if (entry != null && !entry.isDirectory && entry.hasSubtitle) {
                    row.addView(TextView(context).apply {
                        text = "SUB"
                        textSize = 11f
                        setTextColor(Color.WHITE)
                        background = UiKit.roundedBg(context, UiKit.ACCENT_GREEN, 4)
                        setPadding(UiKit.dp(context, 6), UiKit.dp(context, 2), UiKit.dp(context, 6), UiKit.dp(context, 2))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = UiKit.dp(context, 8) }
                    })
                }

                if (entry != null && !entry.isDirectory) {
                    row.addView(TextView(context).apply {
                        text = MediaFormats.formatSize(entry.size)
                        textSize = 13f
                        setTextColor(UiKit.TEXT_MUTED)
                    })
                }
                outer.addView(row)

                if (entry != null && !entry.isDirectory) {
                    val rec = progressMap[AppStore.videoKeyOf(shortcut, entry.path)]
                    if (rec != null && rec.positionMs > 3000L && rec.durationMs > 0L) {
                        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                            max = 100
                            progress = rec.progressPercent()
                            progressDrawable = UiKit.createThreeColorSeekDrawable(context)
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                UiKit.dp(context, 3)
                            ).apply { topMargin = UiKit.dp(context, 6) }
                        }
                        outer.addView(bar)
                    }
                }

                return outer
            }
        }
        if (displayedEntries.isNotEmpty()) {
            listView.requestFocus()
            updateRightPane(displayedEntries.firstOrNull())
        }
    }

    private fun handleItemClick(position: Int) {
        val entry = displayedEntries.getOrNull(position)
        if (entry == null) {
            goBackOneLevel()
            return
        }
        if (entry.isDirectory) {
            pathStack.add(currentPath)
            loadDirectory(entry.path)
        } else {
            launchPlayer(entry)
        }
    }

    private fun launchPlayer(entry: MediaEntry) {
        val idxInVideos = currentVideos.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)
        val start = (idxInVideos - 50).coerceAtLeast(0)
        val end = (start + 200).coerceAtMost(currentVideos.size)
        val slice = currentVideos.subList(start, end)
        val playlistArr = JSONArray()
        slice.forEach { v -> playlistArr.put(PlaylistItem(v.name, v.path, v.size).toJson()) }

        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra("shortcut_json", shortcut.toJson().toString())
            putExtra("file_path", entry.path)
            putExtra("file_name", entry.name)
            putExtra("file_size", entry.size)
            putExtra("playlist_json", playlistArr.toString())
            putExtra("playlist_index", idxInVideos - start)
        }
        startActivity(intent)
    }

    private fun updateRightPane(entry: MediaEntry?) {
        cancelPendingTmdb()
        tmdbCardBox.visibility = View.GONE
        tmdbPosterView.visibility = View.GONE
        tmdbPosterView.setImageDrawable(null)

        if (entry == null) {
            detailTitle.text = "返回上一级"
            detailMeta.text = "按确定键或遥控器返回键回到上级目录。"
            return
        }
        detailTitle.text = entry.name
        val sb = StringBuilder()
        sb.append("类型：").append(if (entry.isDirectory) "文件夹" else MediaFormats.extOf(entry.name).uppercase()).append("\n")
        if (!entry.isDirectory) {
            sb.append("大小：").append(MediaFormats.formatSize(entry.size)).append("\n")
            sb.append("外挂字幕：").append(if (entry.hasSubtitle) "同目录检测到外挂字幕" else "无").append("\n")
            val rec = progressMap[AppStore.videoKeyOf(shortcut, entry.path)]
            if (rec != null && rec.positionMs > 3000L && rec.durationMs > 0L) {
                sb.append("上次观看到：")
                    .append(MediaFormats.formatDuration(rec.positionMs))
                    .append(" / ")
                    .append(MediaFormats.formatDuration(rec.durationMs))
                    .append(" (${rec.progressPercent()}%)\n")
            }
        }
        if (entry.lastModified > 0) {
            sb.append("修改时间：").append(dateFmt.format(Date(entry.lastModified))).append("\n")
        }
        sb.append("来源：").append(shortcut.type.displayName).append("\n")
        sb.append("路径：").append(entry.path)
        detailMeta.text = sb.toString()

        // 按需防抖查询 TMDB：针对视频文件，以及命名带年份的电影文件夹（快速连按遥控器时不发请求）
        val shouldLookup = !entry.isDirectory ||
            (folderYearRegex.containsMatchIn(entry.name) && !MovieNameCleaner.isLikelySeries(entry.name))
        if (shouldLookup && AppStore.effectiveTmdbApiKey(this).isNotBlank()) {
            scheduleTmdbLookup(entry)
        }
    }

    private fun cancelPendingTmdb() {
        tmdbLookupGen.incrementAndGet()
        pendingTmdbRunnable?.let { handler.removeCallbacks(it) }
        pendingTmdbRunnable = null
    }

    private fun scheduleTmdbLookup(entry: MediaEntry) {
        val gen = tmdbLookupGen.incrementAndGet()
        val parentFolderName = currentPath.trim('/').substringAfterLast('/')
        val task = Runnable {
            Thread {
                val info = TmdbClient.lookupMovie(
                    context = applicationContext,
                    fileName = entry.name,
                    parentFolderName = if (entry.isDirectory) "" else parentFolderName
                )
                if (tmdbLookupGen.get() != gen || info == null || !info.matched || isFinishing) return@Thread

                runOnUiThread {
                    if (tmdbLookupGen.get() != gen || isFinishing) return@runOnUiThread
                    bindTmdbCard(info)
                }

                if (info.posterPath.isNotBlank()) {
                    val bmp = TmdbClient.loadPosterBitmap(applicationContext, info.posterPath)
                    if (bmp != null && tmdbLookupGen.get() == gen && !isFinishing) {
                        runOnUiThread {
                            if (tmdbLookupGen.get() == gen && !isFinishing) {
                                tmdbPosterView.setImageBitmap(bmp)
                                tmdbPosterView.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }.start()
        }
        pendingTmdbRunnable = task
        handler.postDelayed(task, 420L)
    }

    private fun bindTmdbCard(info: TmdbMovieInfo) {
        tmdbTitleView.text = if (info.originalTitle.isNotBlank() &&
            !info.originalTitle.equals(info.title, ignoreCase = true)
        ) {
            "${info.title} (${info.originalTitle})"
        } else {
            info.title
        }

        val scoreParts = mutableListOf<String>()
        if (info.year.isNotBlank()) scoreParts.add(info.year)
        if (info.rating > 0.0) scoreParts.add(String.format(Locale.US, "★ %.1f", info.rating))
        tmdbScoreView.text = scoreParts.joinToString("  ·  ").ifBlank { "电影" }

        tmdbOverviewView.text = info.overview.ifBlank { "暂无中文简介。" }
        tmdbCardBox.visibility = View.VISIBLE
    }

    private fun pinCurrentFolderToHome() {
        val pinnedName = when (shortcut.type) {
            SourceType.LOCAL -> File(currentPath).name.ifBlank { shortcut.name }
            SourceType.SMB, SourceType.FTP -> {
                val tail = currentPath.trim('/').substringAfterLast('/')
                if (tail.isNotBlank()) tail else shortcut.host.ifBlank { shortcut.name }
            }
            SourceType.WEBDAV -> {
                val tail = currentPath.trim('/').substringAfterLast('/')
                if (tail.isNotBlank()) tail else shortcut.name
            }
        }
        val newShortcut = shortcut.copy(
            id = java.util.UUID.randomUUID().toString(),
            name = pinnedName,
            path = currentPath
        )
        AppStore.addOrUpdateShortcut(this, newShortcut)
        Toast.makeText(this, "已保存并将「$pinnedName」钉到首页！", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun formatBreadcrumb(path: String): String {
        return when (shortcut.type) {
            SourceType.LOCAL -> path
            SourceType.SMB -> {
                val base = "//${shortcut.host}" + if (shortcut.share.isNotBlank()) "/${shortcut.share}" else ""
                if (path.isBlank()) base else "$base/${path.trim('/')}"
            }
            SourceType.FTP -> {
                val portPart = if (shortcut.port != 21 && shortcut.port > 0) ":${shortcut.port}" else ""
                val base = "ftp://${shortcut.host}$portPart"
                if (path.isBlank()) "$base/" else "$base/${path.trim('/')}"
            }
            SourceType.WEBDAV -> {
                val base = shortcut.host.trimEnd('/')
                if (path.isBlank()) base else "$base/${path.trim('/')}"
            }
        }
    }

    private fun goBackOneLevel(): Boolean {
        if (pathStack.isNotEmpty()) {
            val prev = pathStack.removeAt(pathStack.size - 1)
            loadDirectory(prev)
            return true
        }
        return false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && goBackOneLevel()) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
