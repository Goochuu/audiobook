package com.duokanaudio.reader

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var bookEngine: BookEngine
    private lateinit var ttsEngine: TtsEngine
    private lateinit var appUpdater: AppUpdater
    private var bridgeServer: LocalBridgeServer? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var lastBackPressMs = 0L
    private var pendingInstallApk: File? = null

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = pendingInstallApk
        if (apk != null && apk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = null
                launchApkInstaller(apk)
            } else {
                Toast.makeText(this, "未开启未知来源安装权限，开启后可在「更新」页再点安装", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 无论允许与否均可正常使用，允许后锁屏通知栏可显示播控 */ }

    private val openBookLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importUriInBackground(uri)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bookEngine = AppCore.getBookEngine(this)
        ttsEngine = AppCore.getTtsEngine(this)
        appUpdater = AppUpdater(
            context = this,
            bookEngine = bookEngine,
            onRequestInstallApk = { apkFile ->
                runOnUiThread { installDownloadedApk(apkFile) }
            },
        )

        applySystemBarsForTheme(bookEngine.loadConfig().optString("theme", "obsidian"))
        requestNotificationPermissionIfNeeded()

        bridgeServer = LocalBridgeServer(
            context = this,
            bookEngine = bookEngine,
            ttsEngine = ttsEngine,
            appUpdater = appUpdater,
            onPickBook = {
                runOnUiThread {
                    openBookLauncher.launch(
                        arrayOf(
                            "text/plain",
                            "application/epub+zip",
                            "application/octet-stream",
                            "*/*",
                        )
                    )
                }
            },
            onExportNotes = { bookId ->
                ioExecutor.submit { exportAndShareNotes(bookId) }
            },
            onThemeChanged = { theme ->
                runOnUiThread { applySystemBarsForTheme(theme) }
            },
        )
        val port = bridgeServer!!.start()

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0d0f15"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
        setContentView(webView)
        webView.loadUrl("http://127.0.0.1:$port/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(window.__onAndroidBack && window.__onAndroidBack()) ? 'handled' : 'exit'") { result ->
                    if (result != null && result.contains("handled")) return@evaluateJavascript
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs < 1800L) {
                        // 正在后台听书时只退到后台，不打断朗读
                        if (AudioPlaybackService.playing) {
                            moveTaskToBack(true)
                        } else {
                            finish()
                        }
                    } else {
                        lastBackPressMs = now
                        val tip = if (AudioPlaybackService.playing) "再按一次切到后台继续听书" else "再按一次退出听书台"
                        Toast.makeText(this@MainActivity, tip, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
    }

    override fun onDestroy() {
        bridgeServer?.stop()
        appUpdater.shutdown()
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!apkFile.exists()) {
            Toast.makeText(this, "安装包不存在，请重新下载", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            Toast.makeText(this, "请允许「极简听书台」安装应用，返回后会自动继续安装", Toast.LENGTH_LONG).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName"),
            )
            unknownSourcesLauncher.launch(settingsIntent)
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "唤起系统安装器失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun applySystemBarsForTheme(theme: String) {
        val (barColorHex, lightIcons) = when (theme) {
            "oled" -> "#050507" to false
            "paper" -> "#e8e0cf" to true
            "sage" -> "#cddcca" to true
            "parchment" -> "#ddcba9" to true
            else -> "#151822" to false
        }
        val color = Color.parseColor(barColorHex)
        window.statusBarColor = color
        window.navigationBarColor = color
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.isAppearanceLightStatusBars = lightIcons
        ctrl.isAppearanceLightNavigationBars = lightIcons
    }

    private fun queryDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "imported.txt"
    }

    private fun importUriInBackground(uri: Uri) {
        val filename = queryDisplayName(uri)
        runOnUiThread {
            Toast.makeText(this, "正在导入《$filename》…", Toast.LENGTH_SHORT).show()
        }
        ioExecutor.submit {
            val tmpFile = File(cacheDir, "pick_${System.nanoTime()}_${BookEngine.sanitizeFilename(filename, "book.txt")}")
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    tmpFile.outputStream().use { output -> input.copyTo(output) }
                } ?: throw BookToolException("无法读取所选文件。")
                val meta = bookEngine.importBookFile(filename, tmpFile)
                val payload = JSONObject()
                    .put("ok", true)
                    .put("book", meta)
                    .put("books", bookEngine.listBooks())
                    .toString()
                runOnUiThread {
                    val escaped = JSONObject.quote(payload)
                    webView.evaluateJavascript("window.__onNativeBookImported && window.__onNativeBookImported(JSON.parse($escaped));", null)
                }
            } catch (e: Exception) {
                val msg = e.message ?: "导入失败"
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            } finally {
                tmpFile.delete()
            }
        }
    }

    private fun exportAndShareNotes(bookId: String) {
        try {
            val (fname, md) = bookEngine.exportNotesMarkdown(bookId)
            runOnUiThread {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, fname)
                    putExtra(Intent.EXTRA_TEXT, md)
                }
                startActivity(Intent.createChooser(share, "分享或保存读书笔记（$fname）"))
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, e.message ?: "导出笔记失败", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
