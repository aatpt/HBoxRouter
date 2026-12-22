package com.hbox.router

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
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
        webView.setBackgroundColor(0xFF090A0D.toInt())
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
                webView.evaluateJavascript("window.onNativeLog && window.onNativeLog(${JSONObject.quote(line)});", null)
            }
        }
        RouterService.onStateListener = { stateStr ->
            runOnUiThread {
                webView.evaluateJavascript("window.onStateChanged && window.onStateChanged(${JSONObject.quote(stateStr)});", null)
                pushUrls()
            }
        }

        // Sync prefs to DirectBoot & make sure 7-layer AutoBoot is installed immediately
        ioScope.launch {
            Prefs.syncToDirectBoot(this@MainActivity)
            if (Prefs.getAutoBoot(this@MainActivity) && RootEngine.hasRoot()) {
                RootEngine.installAutoStartPersistence(this@MainActivity, true) { RouterService.appendLog(it) }
            }
        }

        triggerAutoStartIfNeeded("HomeLaunch")
    }

    override fun onResume() {
        super.onResume()
        triggerAutoStartIfNeeded("HomeResume")
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        triggerAutoStartIfNeeded("HomeIntent")
    }

    private fun triggerAutoStartIfNeeded(source: String) {
        if (Prefs.getAutoBoot(this) && RouterService.currentState == "stopped" && !RouterService.userStoppedManually) {
            ioScope.launch { RootEngine.recordBootTrace(source) }
            RouterService.startServiceCompat(this, RouterService.ACTION_BOOT_START)
        }
    }

    private fun pushUrls() {
        val cur = RouterService.activeSession
        val apIp = cur?.apIp?.ifBlank { RouterService.standbyApIp } ?: RouterService.standbyApIp.ifBlank { "192.168.43.1" }
        val lanIp = cur?.lanIp.orEmpty()
        val band = cur?.actualBand?.ifBlank { RouterService.standbyBand } ?: RouterService.standbyBand
        val info = JSONObject()
            .put("apUrl", "http://hbox.local  •  http://$apIp:${RootEngine.WEB_PORT}")
            .put("lanUrl", if (lanIp.isNotBlank()) "http://$lanIp:${RootEngine.WEB_PORT}" else "")
            .put("band", band)
        runOnUiThread {
            webView.evaluateJavascript("window.onWebUrls && window.onWebUrls($info);", null)
        }
    }

    private fun pushInitialState() {
        val state = Prefs.exportAllToJson(this)
            .put("serviceState", RouterService.currentState)
            .put("logs", RouterService.getLogsSnapshot())
        webView.evaluateJavascript("window.hydrateState && window.hydrateState($state);", null)
        pushUrls()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMPORT_HBOX && resultCode == Activity.RESULT_OK) {
            val uri: Uri = data?.data ?: return
            ioScope.launch {
                try {
                    val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val dec = CryptoHbox.decrypt(content)
                    Prefs.addOrUpdateServer(this@MainActivity, dec)
                    RouterService.appendLog("✓ تم استيراد وفك تشفير ملف .hbox بنجاح")
                    runOnUiThread {
                        webView.evaluateJavascript("window.setVlessFromNative && window.setVlessFromNative(${JSONObject.quote(dec)});", null)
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
                Prefs.setSsid(this@MainActivity, o.optString("ssid", "HBox-5G"))
                Prefs.setPassword(this@MainActivity, o.optString("password", "12345678"))
                Prefs.setWifiBand(this@MainActivity, o.optString("wifiBand", "5ghz"))
                Prefs.setWifiChannel(this@MainActivity, o.optInt("wifiChannel", 36))
                Prefs.setWifiHidden(this@MainActivity, o.optBoolean("wifiHidden", false))
                Prefs.setTtl(this@MainActivity, o.optInt("ttl", 67))
                Prefs.setAutoLan(this@MainActivity, o.optBoolean("autoLan", true))
                val autoBoot = o.optBoolean("autoBoot", true)
                Prefs.setAutoBoot(this@MainActivity, autoBoot)
                Prefs.setGameUdp(this@MainActivity, o.optBoolean("gameUdp", true))
                Prefs.setVpnMode(this@MainActivity, o.optString("vpnMode", "vless"))
                Prefs.setVlessUri(this@MainActivity, o.optString("vlessUri", ""))
                ioScope.launch {
                    RootEngine.installAutoStartPersistence(this@MainActivity, autoBoot, quiet = true) { RouterService.appendLog(it) }
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun toggleRouter(jsonStr: String) {
            saveSettings(jsonStr)
            val action = when (RouterService.currentState) {
                "stopped" -> RouterService.ACTION_START
                "standby" -> RouterService.ACTION_HOT_RELOAD
                "starting" -> RouterService.ACTION_STOP
                else -> RouterService.ACTION_STOP_VPN_ONLY
            }
            RouterService.startServiceCompat(this@MainActivity, action)
        }

        @JavascriptInterface
        fun fullStopRouter() {
            RouterService.startServiceCompat(this@MainActivity, RouterService.ACTION_STOP)
        }

        @JavascriptInterface
        fun restartRouter(jsonStr: String) {
            saveSettings(jsonStr)
            RouterService.startServiceCompat(this@MainActivity, RouterService.ACTION_RESTART)
        }

        @JavascriptInterface
        fun openTvSettings() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun restoreLauncher() {
            Prefs.setAutoBoot(this@MainActivity, false)
            ioScope.launch {
                RootEngine.restoreOriginalLauncher(this@MainActivity) { RouterService.appendLog(it) }
                runOnUiThread {
                    try {
                        val home = Intent(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        startActivity(home)
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun applyTtlNow(ttl: Int) {
            Prefs.setTtl(this@MainActivity, ttl)
            ioScope.launch { RootEngine.applyTtl(ttl) { RouterService.appendLog(it) } }
        }

        @JavascriptInterface
        fun checkLanNow() {
            ioScope.launch {
                RouterService.appendLog("🔌 جاري فحص منفذ الـ LAN (eth0)...")
                RootEngine.detectAndPrepareLan(true, quiet = false) { RouterService.appendLog(it) }
            }
        }

        @JavascriptInterface
        fun testInternetNow() {
            ioScope.launch {
                RouterService.appendLog("🌐 جاري فحص الإنترنت (TCP + UDP)...")
                RootEngine.testInternet(this@MainActivity) { RouterService.appendLog(it) }
            }
        }

        @JavascriptInterface
        fun runDiagnostics() {
            ioScope.launch {
                RouterService.appendLog(RootEngine.runDiagnostics(this@MainActivity))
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
                } catch (_: Exception) {
                    RouterService.appendLog("⚠ استخدم زر سحب من Download أو لوحة المتصفح")
                }
            }
        }

        @JavascriptInterface
        fun pullFromDownload() {
            ioScope.launch {
                val res = RootEngine.pullHboxFromDownload(this@MainActivity) { RouterService.appendLog(it) }
                if (res.optBoolean("ok")) {
                    val dec = res.optString("uri")
                    runOnUiThread {
                        webView.evaluateJavascript("window.setVlessFromNative && window.setVlessFromNative(${JSONObject.quote(dec)});", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun exportHbox(uriStr: String, name: String) {
            ioScope.launch {
                try {
                    val clean = uriStr.trim()
                    VlessParser.parseMeta(clean)
                    val enc = CryptoHbox.encrypt(clean)
                    val safeName = name.trim().replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "hbox_config" }
                    val dest = "/sdcard/Download/${safeName}.hbox"
                    val tmp = File(cacheDir, "${safeName}.hbox")
                    tmp.writeText(enc, Charsets.UTF_8)
                    RootEngine.su("mkdir -p /sdcard/Download && cp \"${tmp.absolutePath}\" \"$dest\" && chmod 644 \"$dest\"", 8)
                    RouterService.appendLog("🔒 تم تشفير وحفظ الملف: Download/${safeName}.hbox")
                } catch (e: Exception) {
                    RouterService.appendLog("❌ فشل التشفير: ${e.message}")
                }
            }
        }
    }
}
