package com.mytv.player

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale

data class VideoItem(
    val title: String,
    val uriString: String,
    val subInfo: String
)

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var listView: ListView
    private val videoList = mutableListOf<VideoItem>()
    private val videoExtensions = setOf(
        "mp4", "mkv", "ts", "m2ts", "avi", "mov", "flv", "webm", "wmv", "mpg", "mpeg", "rmvb"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUi()
        checkPermissionAndLoad()
    }

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(dp(36), dp(24), dp(36), dp(24))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "本地视频列表"
            textSize = 24f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val refreshBtn = Button(this).apply {
            text = "刷新视频 / U盘"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = createFocusDrawable(Color.parseColor("#2E2E2E"), Color.parseColor("#1E88E5"))
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener { checkPermissionAndLoad() }
        }

        topBar.addView(titleView)
        topBar.addView(refreshBtn)
        root.addView(topBar)

        statusText = TextView(this).apply {
            text = "正在扫描本地与 U 盘视频..."
            textSize = 14f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, dp(8), 0, dp(16))
        }
        root.addView(statusText)

        listView = ListView(this).apply {
            divider = ColorDrawable(Color.parseColor("#2A2A2A"))
            dividerHeight = 1
            selector = createFocusDrawable(Color.TRANSPARENT, Color.parseColor("#1E88E5"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setOnItemClickListener { _, _, position, _ ->
                val item = videoList.getOrNull(position) ?: return@setOnItemClickListener
                val intent = Intent(this@MainActivity, PlayerActivity::class.java).apply {
                    putExtra("video_uri", item.uriString)
                    putExtra("video_title", item.title)
                }
                startActivity(intent)
            }
        }
        root.addView(listView)
        setContentView(root)
    }

    private fun checkPermissionAndLoad() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val permission = if (Build.VERSION.SDK_INT >= 33) {
                Manifest.permission.READ_MEDIA_VIDEO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(permission), 1001)
                return
            }
        }
        loadVideosAsync()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            loadVideosAsync()
        } else {
            statusText.text = "未获得存储权限，请在电视【设置 → 应用 → 权限】中允许读取存储，然后点刷新。"
            Toast.makeText(this, "需要存储权限才能读取本地视频", Toast.LENGTH_LONG).show()
        }
    }

    private fun loadVideosAsync() {
        statusText.text = "正在扫描内置存储与外接 U 盘..."
        Thread {
            val found = mutableListOf<VideoItem>()
            val seenPaths = mutableSetOf<String>()

            // 1. 从系统 MediaStore 扫描
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DATA
            )
            try {
                contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val dataIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIdx)
                        val name = cursor.getString(nameIdx) ?: "未命名视频"
                        val path = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                        val contentUri = ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                        if (!path.isNullOrBlank()) {
                            seenPaths.add(canonicalKey(File(path)))
                        }
                        found.add(VideoItem(name, contentUri.toString(), path ?: "媒体库视频"))
                    }
                }
            } catch (_: Exception) {
            }

            // 2. 收集所有可能的内置存储与小米电视 Android 6 U 盘挂载点
            val roots = linkedMapOf<String, File>()
            fun addRoot(dir: File?) {
                if (dir == null || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
                roots[canonicalKey(dir)] = dir
            }

            addRoot(Environment.getExternalStorageDirectory())

            // 通过系统接口反推外置 U 盘 / SD 卡根目录
            getExternalFilesDirs(null)?.forEach { appDir ->
                val path = appDir?.absolutePath ?: return@forEach
                val idx = path.indexOf("/Android/")
                if (idx > 0) addRoot(File(path.substring(0, idx)))
            }

            // 常规 /storage 挂载点
            File("/storage").listFiles()?.forEach { dir ->
                if (dir.isDirectory && dir.name != "self" && dir.name != "emulated") {
                    addRoot(dir)
                }
            }

            // 小米电视 Android 6 常见 U 盘路径（/mnt/usb/sda1、/mnt/udisk 等）
            listOf("/mnt/usb", "/mnt/udisk", "/mnt/usbotg", "/mnt/media_rw").forEach { base ->
                val baseDir = File(base)
                addRoot(baseDir)
                baseDir.listFiles()?.forEach { sub ->
                    if (sub.isDirectory) addRoot(sub)
                }
            }
            File("/mnt").listFiles()?.forEach { dir ->
                val lower = dir.name.lowercase(Locale.ROOT)
                if (dir.isDirectory && (lower.startsWith("usb") || lower.startsWith("sd") || lower.startsWith("udisk"))) {
                    addRoot(dir)
                }
            }

            roots.values.forEach { scanDir(it, 0, found, seenPaths) }

            runOnUiThread {
                videoList.clear()
                videoList.addAll(found)
                statusText.text = if (videoList.isEmpty()) {
                    "未找到视频文件。请把视频放到电视存储或 U 盘根目录后，点击右上角【刷新】。"
                } else {
                    "共找到 ${videoList.size} 个视频（遥控器上下选择，确定键播放）"
                }
                bindAdapter()
            }
        }.start()
    }

    private fun scanDir(
        dir: File,
        depth: Int,
        out: MutableList<VideoItem>,
        seenPaths: MutableSet<String>
    ) {
        if (depth > 4 || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.name.startsWith(".")) continue
            if (file.isDirectory) {
                if (file.name.equals("Android", ignoreCase = true)) continue
                scanDir(file, depth + 1, out, seenPaths)
            } else {
                val ext = file.extension.lowercase(Locale.ROOT)
                if (ext in videoExtensions && seenPaths.add(canonicalKey(file))) {
                    out.add(VideoItem(file.name, Uri.fromFile(file).toString(), file.absolutePath))
                }
            }
        }
    }

    private fun canonicalKey(file: File): String {
        return try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
    }

    private fun bindAdapter() {
        listView.adapter = object : ArrayAdapter<VideoItem>(this, 0, videoList) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val container = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(14), dp(18), dp(14))
                    addView(TextView(context).apply {
                        id = android.R.id.text1
                        textSize = 20f
                        setTextColor(Color.WHITE)
                    })
                    addView(TextView(context).apply {
                        id = android.R.id.text2
                        textSize = 13f
                        setTextColor(Color.parseColor("#BDBDBD"))
                    })
                }
                val item = getItem(position)!!
                container.findViewById<TextView>(android.R.id.text1).text = item.title
                container.findViewById<TextView>(android.R.id.text2).text = item.subInfo
                return container
            }
        }
        if (videoList.isNotEmpty()) {
            listView.requestFocus()
        }
    }

    private fun createFocusDrawable(normalColor: Int, focusedColor: Int): StateListDrawable {
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(focusedColor))
            addState(intArrayOf(android.R.attr.state_selected), ColorDrawable(focusedColor))
            addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(focusedColor))
            addState(intArrayOf(), ColorDrawable(normalColor))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
