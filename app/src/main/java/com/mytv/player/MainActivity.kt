package com.mytv.player

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var gridView: GridView
    private lateinit var emptyHint: TextView
    private lateinit var footerHint: TextView
    private val shortcuts = mutableListOf<ShortcutItem>()
    private var webServer: WebConfigServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUi()
        requestStoragePermissions()
    }

    override fun onResume() {
        super.onResume()
        refreshGrid()
    }

    override fun onDestroy() {
        super.onDestroy()
        webServer?.stop()
    }

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_ROOT)
            setPadding(UiKit.dp(this@MainActivity, 32), UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 32), UiKit.dp(this@MainActivity, 18))
        }

        // 顶部栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 18))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "外壳播放器"
            textSize = 26f
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        titleCol.addView(TextView(this).apply {
            text = "原生硬件内核 · 音频直通 · 三档自适应抗 VPN 缓冲"
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
        })
        topBar.addView(titleCol)

        fun addTopBtn(label: String, accent: Boolean = false, action: () -> Unit) {
            val btn = UiKit.tvButton(
                this,
                label,
                normalColor = if (accent) Color.parseColor("#1D3557") else UiKit.BG_CARD,
                onClick = action
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
            }
            topBar.addView(btn)
        }

        addTopBtn("+ 添加 SMB", accent = true) { showAddSmbDialog() }
        addTopBtn("+ 本地 / U盘") { showLocalFolderPicker() }
        addTopBtn("扫码配置") { showQrConfigDialog() }
        addTopBtn("设置") { showSettingsDialog() }
        root.addView(topBar)

        // 快捷文件夹区标题
        root.addView(TextView(this).apply {
            text = "我的快捷文件夹"
            textSize = 17f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 12))
        })

        emptyHint = TextView(this).apply {
            text = "首页还没有快捷文件夹。\n按上方【+ 添加 SMB】、【+ 本地 / U盘】或【扫码配置】，把常用的电影文件夹钉到这里。"
            textSize = 16f
            setTextColor(UiKit.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@MainActivity, 60), 0, UiKit.dp(this@MainActivity, 60))
            visibility = View.GONE
        }
        root.addView(emptyHint)

        gridView = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = UiKit.dp(this@MainActivity, 16)
            verticalSpacing = UiKit.dp(this@MainActivity, 16)
            selector = UiKit.roundedBg(this@MainActivity, Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnItemClickListener { _, _, position, _ ->
                val item = shortcuts.getOrNull(position) ?: return@setOnItemClickListener
                openShortcut(item)
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val item = shortcuts.getOrNull(position) ?: return@setOnItemLongClickListener true
                showShortcutMenu(item)
                true
            }
        }
        root.addView(gridView)

        footerHint = TextView(this).apply {
            text = "提示：选中卡片按【确定键】进入目录，按【菜单键 / 长按确定】可测试连接、重命名或删除"
            textSize = 12f
            setTextColor(UiKit.TEXT_MUTED)
            setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
        }
        root.addView(footerHint)

        setContentView(root)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU && gridView.hasFocus()) {
            val pos = gridView.selectedItemPosition
            val item = shortcuts.getOrNull(pos)
            if (item != null) {
                showShortcutMenu(item)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun requestStoragePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= 29) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 2001)
        }
    }

    private fun refreshGrid() {
        shortcuts.clear()
        shortcuts.addAll(AppStore.getShortcuts(this))
        emptyHint.visibility = if (shortcuts.isEmpty()) View.VISIBLE else View.GONE
        gridView.visibility = if (shortcuts.isEmpty()) View.GONE else View.VISIBLE

        gridView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = shortcuts.size
            override fun getItem(position: Int): Any = shortcuts[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = shortcuts[position]
                val isLocalOnline = item.type != SourceType.LOCAL || File(item.path).exists()

                val card = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = UiKit.focusableCardBg(this@MainActivity, 10)
                    setPadding(
                        UiKit.dp(this@MainActivity, 18),
                        UiKit.dp(this@MainActivity, 16),
                        UiKit.dp(this@MainActivity, 18),
                        UiKit.dp(this@MainActivity, 16)
                    )
                    alpha = if (isLocalOnline) 1.0f else 0.55f
                }

                val badgeText = when (item.type) {
                    SourceType.SMB -> {
                        val ver = item.negotiatedDialect.ifBlank { item.dialect.name }
                        "SMB · $ver"
                    }
                    SourceType.LOCAL -> {
                        val isUsb = !StorageHelper.isInternalPath(item.path)
                        if (isUsb) {
                            if (isLocalOnline) "外接U盘 · 在线" else "外接U盘 · 未连接"
                        } else {
                            "本地文件夹"
                        }
                    }
                }

                val badgeColor = when {
                    !isLocalOnline -> UiKit.TEXT_MUTED
                    item.type == SourceType.SMB -> UiKit.ACCENT_BLUE
                    else -> UiKit.ACCENT_GREEN
                }

                card.addView(TextView(this@MainActivity).apply {
                    text = badgeText
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    background = UiKit.roundedBg(this@MainActivity, badgeColor, 4)
                    setPadding(UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 3), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                })

                card.addView(TextView(this@MainActivity).apply {
                    text = item.name
                    textSize = 19f
                    setTextColor(UiKit.TEXT_PRIMARY)
                    maxLines = 1
                    setPadding(0, UiKit.dp(this@MainActivity, 12), 0, UiKit.dp(this@MainActivity, 6))
                })

                card.addView(TextView(this@MainActivity).apply {
                    text = item.subtitle()
                    textSize = 12f
                    setTextColor(UiKit.TEXT_SECONDARY)
                    maxLines = 2
                })

                return card
            }
        }
    }

    private fun openShortcut(item: ShortcutItem) {
        if (item.type == SourceType.LOCAL && !File(item.path).exists()) {
            Toast.makeText(this, "该目录或 U 盘当前未连接：${item.path}", Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(this, BrowserActivity::class.java).apply {
            putExtra("shortcut_id", item.id)
        }
        startActivity(intent)
    }

    private fun showShortcutMenu(item: ShortcutItem) {
        val options = mutableListOf("打开目录", "重命名快捷方式", "删除快捷方式")
        if (item.type == SourceType.SMB) {
            options.add(1, "测试 SMB 连接")
            options.add(2, "编辑 SMB 配置")
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(item.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "打开目录" -> openShortcut(item)
                    "测试 SMB 连接" -> runQuickSmbTest(item)
                    "编辑 SMB 配置" -> showAddSmbDialog(item)
                    "重命名快捷方式" -> showRenameDialog(item)
                    "删除快捷方式" -> {
                        AppStore.deleteShortcut(this, item.id)
                        refreshGrid()
                        Toast.makeText(this, "已移除快捷方式", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun runQuickSmbTest(item: ShortcutItem) {
        Toast.makeText(this, "正在测试 SMB 连接...", Toast.LENGTH_SHORT).show()
        Thread {
            val res = SmbMediaSource.testConnection(item)
            if (res.success && res.negotiatedDialect != null) {
                AppStore.addOrUpdateShortcut(this, item.copy(negotiatedDialect = res.negotiatedDialect.name))
            }
            runOnUiThread {
                refreshGrid()
                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun showRenameDialog(item: ShortcutItem) {
        val input = UiKit.darkEditText(this, "新名称", item.name)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 8))
            addView(input)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("重命名")
            .setView(box)
            .setPositiveButton("确定") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    AppStore.addOrUpdateShortcut(this, item.copy(name = newName))
                    refreshGrid()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAddSmbDialog(editing: ShortcutItem? = null) {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16))
        }

        val nameInput = UiKit.darkEditText(this, "例如：NAS 电影 / VPN 影库", editing?.name ?: "")
        val hostInput = UiKit.darkEditText(this, "服务器 IP，如 192.168.1.9", editing?.host ?: "")
        val portInput = UiKit.darkEditText(this, "默认 445", (editing?.port ?: 445).toString()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val shareInput = UiKit.darkEditText(this, "共享名（可留空，连接后自动列共享）", editing?.share ?: "")
        val pathInput = UiKit.darkEditText(this, "子目录路径（可选，如 电影/4K）", editing?.path ?: "")
        val userInput = UiKit.darkEditText(this, "用户名（匿名访客可留空）", editing?.username ?: "")
        val passInput = UiKit.darkEditText(this, "密码", editing?.password ?: "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val dialectSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                SmbDialect.values().map { it.label }
            )
            setSelection(SmbDialect.values().indexOf(editing?.dialect ?: SmbDialect.AUTO).coerceAtLeast(0))
        }

        val statusView = TextView(this).apply {
            text = "提示：手机【扫码配置】可免遥控器打字"
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@MainActivity, 8), 0, UiKit.dp(this@MainActivity, 10))
        }

        var negotiatedVer = editing?.negotiatedDialect ?: ""

        fun buildDraft(): ShortcutItem {
            val host = hostInput.text.toString().trim()
            val share = shareInput.text.toString().trim().trim('/')
            val sub = pathInput.text.toString().trim().trim('/')
            val name = nameInput.text.toString().trim().ifBlank {
                if (share.isNotBlank()) "$host/$share" else host
            }
            return ShortcutItem(
                id = editing?.id ?: java.util.UUID.randomUUID().toString(),
                name = name,
                type = SourceType.SMB,
                host = host,
                port = portInput.text.toString().trim().toIntOrNull() ?: 445,
                share = share,
                username = userInput.text.toString().trim(),
                password = passInput.text.toString(),
                dialect = SmbDialect.values()[dialectSpinner.selectedItemPosition],
                negotiatedDialect = negotiatedVer,
                path = sub
            )
        }

        container.addView(UiKit.fieldLabel(this, "快捷名称（可选）"))
        container.addView(nameInput)
        container.addView(UiKit.fieldLabel(this, "主机 IP *"))
        container.addView(hostInput)
        container.addView(UiKit.fieldLabel(this, "端口"))
        container.addView(portInput)
        container.addView(UiKit.fieldLabel(this, "共享目录名（可留空）"))
        container.addView(shareInput)
        container.addView(UiKit.fieldLabel(this, "子目录（可选）"))
        container.addView(pathInput)
        container.addView(UiKit.fieldLabel(this, "用户名"))
        container.addView(userInput)
        container.addView(UiKit.fieldLabel(this, "密码"))
        container.addView(passInput)
        container.addView(UiKit.fieldLabel(this, "SMB 协议版本"))
        container.addView(dialectSpinner)
        container.addView(statusView)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (editing == null) "添加 SMB 网络源" else "编辑 SMB 网络源")
            .setView(scroll.apply { addView(container) })
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val testBtn = UiKit.tvButton(this, "测试连接") {
            val draft = buildDraft()
            statusView.setTextColor(UiKit.ACCENT_ORANGE)
            statusView.text = "正在按 3.0 → 2.0 → 1.0 探测连接..."
            Thread {
                val res = SmbMediaSource.testConnection(draft)
                runOnUiThread {
                    statusView.setTextColor(if (res.success) UiKit.ACCENT_GREEN else Color.parseColor("#EF9A9A"))
                    val extra = if (res.shares.isNotEmpty()) "\n发现共享：${res.shares.joinToString(", ")}" else ""
                    statusView.text = res.message + extra
                    if (res.success && res.negotiatedDialect != null) {
                        negotiatedVer = res.negotiatedDialect.name
                    }
                }
            }.start()
        }

        val saveBtn = UiKit.tvButton(this, "保存并钉到首页", normalColor = UiKit.ACCENT_BLUE) {
            val draft = buildDraft()
            if (draft.host.isBlank()) {
                statusView.setTextColor(Color.parseColor("#EF9A9A"))
                statusView.text = "请先填写服务器 IP 地址"
                return@tvButton
            }
            AppStore.addOrUpdateShortcut(this, draft)
            refreshGrid()
            dialog.dismiss()
            Toast.makeText(this, "已添加至首页", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 12) }
        }

        btnRow.addView(testBtn)
        btnRow.addView(saveBtn)
        container.addView(btnRow)
        dialog.show()
    }

    /**
     * 手动选择本地存储或外接 U 盘文件夹，支持逐级深入后一键钉到首页
     */
    private fun showLocalFolderPicker() {
        val roots = StorageHelper.detectStorageRoots(this)
        if (roots.isEmpty()) {
            Toast.makeText(this, "未检测到可读存储目录，请先授予存储权限", Toast.LENGTH_LONG).show()
            requestStoragePermissions()
            return
        }

        var currentDir: File? = null
        val displayItems = mutableListOf<Pair<String, File?>>()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 14))
        }

        val pathLabel = TextView(this).apply {
            text = "请选择存储设备或进入具体子目录"
            textSize = 14f
            setTextColor(UiKit.ACCENT_BLUE)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 10))
        }
        container.addView(pathLabel)

        val listView = ListView(this).apply {
            selector = UiKit.listSelectorBg(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@MainActivity, 280)
            )
        }
        container.addView(listView)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("添加本地 / U 盘文件夹")
            .setView(container)
            .create()

        val pinBtn = UiKit.tvButton(this, "选定当前目录并钉到首页", normalColor = UiKit.ACCENT_BLUE) {
            val target = currentDir
            if (target == null) {
                Toast.makeText(this, "请先点进一个存储设备或文件夹", Toast.LENGTH_SHORT).show()
                return@tvButton
            }
            val label = target.name.ifBlank { target.absolutePath }
            AppStore.addOrUpdateShortcut(
                this,
                ShortcutItem(name = label, type = SourceType.LOCAL, path = target.absolutePath)
            )
            refreshGrid()
            dialog.dismiss()
            Toast.makeText(this, "已钉到首页：$label", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(this@MainActivity, 12) }
        }
        container.addView(pinBtn)

        fun reloadList() {
            displayItems.clear()
            val dir = currentDir
            if (dir == null) {
                pathLabel.text = "存储设备列表（选一个进入，再选具体文件夹）"
                roots.forEach { r ->
                    displayItems.add("${r.label}  [${r.path}]" to File(r.path))
                }
            } else {
                pathLabel.text = "当前位置：${dir.absolutePath}"
                displayItems.add(".. 返回上一级" to null)
                val subs = dir.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith(".") && it.canRead() }
                    ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                    .orEmpty()
                subs.forEach { sub ->
                    displayItems.add("📁  ${sub.name}" to sub)
                }
            }
            listView.adapter = object : ArrayAdapter<Pair<String, File?>>(this, 0, displayItems) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val tv = (convertView as? TextView) ?: TextView(context).apply {
                        textSize = 16f
                        setTextColor(UiKit.TEXT_PRIMARY)
                        setPadding(UiKit.dp(context, 12), UiKit.dp(context, 10), UiKit.dp(context, 12), UiKit.dp(context, 10))
                    }
                    tv.text = getItem(position)!!.first
                    return tv
                }
            }
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val target = displayItems.getOrNull(position)?.second
            if (target == null) {
                val parent = currentDir?.parentFile
                val isRoot = roots.any { it.path == currentDir?.absolutePath }
                currentDir = if (isRoot) null else parent
            } else {
                currentDir = target
            }
            reloadList()
        }

        reloadList()
        dialog.show()
    }

    private fun showQrConfigDialog() {
        webServer?.stop()
        val server = WebConfigServer(this) {
            runOnUiThread { refreshGrid() }
        }
        val url = server.start()
        if (url == null) {
            Toast.makeText(this, "启动局域网配置服务失败，请检查电视网络连接", Toast.LENGTH_LONG).show()
            return
        }
        webServer = server

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 20))
        }

        val qrSize = UiKit.dp(this, 220)
        val qrView = ImageView(this).apply {
            setImageBitmap(WebConfigServer.generateQrBitmap(url, qrSize))
            setBackgroundColor(Color.WHITE)
            setPadding(UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8))
        }
        box.addView(qrView)

        box.addView(TextView(this).apply {
            text = "手机连同一 Wi-Fi，扫码或浏览器打开：\n$url"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, UiKit.dp(this@MainActivity, 14), 0, UiKit.dp(this@MainActivity, 6))
        })

        box.addView(TextView(this).apply {
            text = "在手机上提交 SMB 配置后，电视首页会自动刷新。\n关闭此窗口后配置服务将自动停止。"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_SECONDARY)
        })

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("手机扫码配置")
            .setView(box)
            .setPositiveButton("完成并关闭") { d, _ -> d.dismiss() }
            .setOnDismissListener {
                webServer?.stop()
                webServer = null
            }
            .show()
    }

    private fun showSettingsDialog() {
        val settings = AppStore.getSettings(this)
        val writableUsbs = StorageHelper.detectWritableUsbCacheDirs(this)

        val usbOptions = mutableListOf("自动探测外接 U 盘（无 U 盘仅用纯内存，不写内置闪存）" to "")
        writableUsbs.forEach { dir ->
            usbOptions.add("指定外接盘：${dir.absolutePath}" to dir.absolutePath)
        }

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16))
        }

        val usbSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                usbOptions.map { it.first }
            )
            val idx = usbOptions.indexOfFirst { it.second == settings.usbCachePath }.coerceAtLeast(0)
            setSelection(idx)
        }

        val tmdbKeyInput = UiKit.darkEditText(this, "输入 TMDB API Key（不内置于源码）", settings.tmdbApiKey)
        val tmdbProxyInput = UiKit.darkEditText(this, "自定义反代域名（可选）", settings.tmdbProxyHost)

        container.addView(UiKit.fieldLabel(this, "第 3 档 300MB 抗 VPN 缓存盘（仅允许外接 U 盘）"))
        container.addView(usbSpinner)
        container.addView(TextView(this).apply {
            text = "缓存策略：默认 20MB 纯内存 → 首次卡顿自动扩容安全纯内存 → 持续卡顿才启用外接 U 盘 300MB 缓存（退出即删）。当前检测到 ${writableUsbs.size} 个可写外接盘。"
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@MainActivity, 6), 0, UiKit.dp(this@MainActivity, 14))
        })

        container.addView(UiKit.fieldLabel(this, "TMDB API Key（V4 按需影片信息）"))
        container.addView(tmdbKeyInput)
        container.addView(UiKit.fieldLabel(this, "TMDB 反代域名（可选）"))
        container.addView(tmdbProxyInput)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("播放器设置")
            .setView(scroll.apply { addView(container) })
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
        }

        btnRow.addView(UiKit.tvButton(this, "一键清理缓存") {
            val n = StorageHelper.cleanAllTempCaches(this)
            Toast.makeText(this, "已清理 $n 个临时缓存文件", Toast.LENGTH_SHORT).show()
        })

        btnRow.addView(UiKit.tvButton(this, "保存设置", normalColor = UiKit.ACCENT_BLUE) {
            val selectedUsb = usbOptions[usbSpinner.selectedItemPosition].second
            AppStore.saveSettings(
                this,
                AppSettings(
                    usbCachePath = selectedUsb,
                    tmdbApiKey = tmdbKeyInput.text.toString(),
                    tmdbProxyHost = tmdbProxyInput.text.toString()
                )
            )
            Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 12) }
        })

        container.addView(btnRow)
        dialog.show()
    }
}
