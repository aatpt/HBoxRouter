package com.hbox.router

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val ioScope = CoroutineScope(Dispatchers.IO)

    companion object {
        private const val REQ_IMPORT_HBOX = 2026
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pushInitialState()
            }
        }
        webView.addJavascriptInterface(Bridge(), "HBox")
        webView.loadUrl("file:///android_asset/index.html")

        RouterService.onLogListener = { line ->
            runOnUiThread {
                val escaped = JSONObject.quote(line)
                webView.evaluateJavascript("window.onNativeLog && window.onNativeLog($escaped);", null)
            }
        }
        RouterService.onStateListener = { running ->
            runOnUiThread {
                webView.evaluateJavascript("window.onRunningChanged && window.onRunningChanged($running);", null)
            }
        }
    }

    private fun pushInitialState() {
        val state = JSONObject()
            .put("ssid", Prefs.getSsid(this))
            .put("password", Prefs.getPassword(this))
            .put("ttl", Prefs.getTtl(this))
            .put("autoLan", Prefs.getAutoLan(this))
            .put("autoBoot", Prefs.getAutoBoot(this))
            .put("vpnMode", Prefs.getVpnMode(this))
            .put("vlessUri", Prefs.getVlessUri(this))
            .put("running", Prefs.isRunning(this))
            .put("logs", RouterService.getLogsSnapshot())

        webView.evaluateJavascript("window.hydrateState && window.hydrateState($state);", null)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMPORT_HBOX && resultCode == Activity.RESULT_OK) {
            val uri: Uri = data?.data ?: return
            ioScope.launch {
                try {
                    val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val vless = CryptoHbox.decrypt(content)
                    Prefs.setVlessUri(this@MainActivity, vless)
                    RouterService.appendLog("✓ تم استيراد وفك تشفير ملف .hbox بنجاح")
                    runOnUiThread {
                        webView.evaluateJavascript("window.setVlessFromNative && window.setVlessFromNative(${JSONObject.quote(vless)});", null)
                    }
                } catch (e: Exception) {
                    RouterService.appendLog("❌ فشل استيراد الملف: ${e.message}")
                }
            }
        }
    }

    override fun onDestroy() {
        RouterService.onLogListener = null
        RouterService.onStateListener = null
        super.onDestroy()
    }

    inner class Bridge {

        @JavascriptInterface
        fun saveSettings(jsonStr: String) {
            try {
                val o = JSONObject(jsonStr)
                Prefs.setSsid(this@MainActivity, o.optString("ssid", "HBox-WiFi"))
                Prefs.setPassword(this@MainActivity, o.optString("password", "12345678"))
                Prefs.setTtl(this@MainActivity, o.optInt("ttl", 67))
                Prefs.setAutoLan(this@MainActivity, o.optBoolean("autoLan", true))
                Prefs.setAutoBoot(this@MainActivity, o.optBoolean("autoBoot", true))
                Prefs.setVpnMode(this@MainActivity, o.optString("vpnMode", "vless"))
                Prefs.setVlessUri(this@MainActivity, o.optString("vlessUri", ""))
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun toggleRouter(jsonStr: String) {
            saveSettings(jsonStr)
            val intent = Intent(this@MainActivity, RouterService::class.java).apply {
                action = if (Prefs.isRunning(this@MainActivity)) {
                    RouterService.ACTION_STOP
                } else {
                    RouterService.ACTION_START
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        @JavascriptInterface
        fun applyTtlNow(ttl: Int) {
            Prefs.setTtl(this@MainActivity, ttl)
            ioScope.launch {
                RootEngine.applyTtl(ttl) { RouterService.appendLog(it) }
            }
        }

        @JavascriptInterface
        fun checkLanNow() {
            ioScope.launch {
                RouterService.appendLog("🔌 جاري فحص وتنشيط منفذ الـ LAN (eth0)...")
                RootEngine.detectAndPrepareLan(true) { RouterService.appendLog(it) }
            }
        }

        @JavascriptInterface
        fun testInternetNow() {
            ioScope.launch {
                RouterService.appendLog("🌐 جاري فحص اتصال الإنترنت...")
                RootEngine.testInternet { RouterService.appendLog(it) }
            }
        }

        @JavascriptInterface
        fun runDiagnostics() {
            ioScope.launch {
                val report = RootEngine.runDiagnostics(this@MainActivity)
                RouterService.appendLog(report)
            }
        }

        @JavascriptInterface
        fun clearLogs() {
            RouterService.clearLogs()
        }

        @JavascriptInterface
        fun openFilePicker() {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    startActivityForResult(intent, REQ_IMPORT_HBOX)
                } catch (e: Exception) {
                    RouterService.appendLog("⚠ استخدم زر سحب من Download إذا لم يتوفر متصفح ملفات بالتيفي بوكس")
                }
            }
        }

        @JavascriptInterface
        fun pullFromDownload() {
            ioScope.launch {
                val findRes = RootEngine.su("ls -t /sdcard/Download/*.hbox /storage/emulated/0/Download/*.hbox 2>/dev/null | head -n1")
                val path = findRes.output.trim()
                if (path.isEmpty()) {
                    RouterService.appendLog("⚠ لا يوجد أي ملف .hbox داخل مجلد Download")
                    return@launch
                }
                val content = RootEngine.su("cat \"$path\"").output.trim()
                try {
                    val vless = CryptoHbox.decrypt(content)
                    Prefs.setVlessUri(this@MainActivity, vless)
                    val fileName = File(path).name
                    RouterService.appendLog("✓ تم سحب وفك تشفير الملف: $fileName")
                    runOnUiThread {
                        webView.evaluateJavascript("window.setVlessFromNative && window.setVlessFromNative(${JSONObject.quote(vless)});", null)
                    }
                } catch (e: Exception) {
                    RouterService.appendLog("❌ خطأ بفك تشفير $path: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun exportHbox(vlessUri: String, name: String) {
            ioScope.launch {
                try {
                    val cleanVless = vlessUri.trim()
                    require(cleanVless.startsWith("vless://", ignoreCase = true)) { "أدخل رابط vless:// صالح أولاً" }
                    val enc = CryptoHbox.encrypt(cleanVless)
                    val safeName = name.trim().replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "hbox_config" }
                    val dest = "/sdcard/Download/${safeName}.hbox"
                    val tmp = File(cacheDir, "${safeName}.hbox")
                    tmp.writeText(enc, Charsets.UTF_8)
                    RootEngine.su("mkdir -p /sdcard/Download && cp \"${tmp.absolutePath}\" \"$dest\" && chmod 644 \"$dest\"")
                    RouterService.appendLog("🔒 تم تشفير وحفظ الملف بنجاح: Download/${safeName}.hbox")
                } catch (e: Exception) {
                    RouterService.appendLog("❌ فشل التشفير والحفظ: ${e.message}")
                }
            }
        }
    }
}
