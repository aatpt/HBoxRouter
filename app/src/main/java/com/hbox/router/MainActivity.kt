package com.hbox.router

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val openHboxLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                scope.launch(Dispatchers.IO) {
                    try {
                        val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                        val decoded = CryptoHbox.decryptFromHbox(content)
                        prefs.vlessUri = decoded
                        val parsed = VlessParser.parse(decoded)
                        withContext(Dispatchers.Main) {
                            evalJs("window.onHboxLoaded(${JSONObject.quote(decoded)}, ${JSONObject.quote("✓ تم استيراد الملف بنجاح: " + parsed.remark)})")
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            evalJs("window.appendLog(${JSONObject.quote("✗ خطأ بقراءة الملف: " + e.message)})")
                        }
                    }
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            setBackgroundColor(0xFF090D16.toInt())
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")

        RouterService.onLogUpdated = { log, running ->
            runOnUiThread {
                evalJs("window.onStatusUpdate(${JSONObject.quote(log)}, $running)")
            }
        }

        if (prefs.autoTtlOnOpen) {
            scope.launch(Dispatchers.IO) {
                if (RootEngine.hasRoot()) {
                    val res = RootEngine.applyTtl(prefs.ttlValue)
                    withContext(Dispatchers.Main) {
                        evalJs("window.appendLog(${JSONObject.quote("⚡ تطبيق تلقائي عند الدخول:\n" + res)})")
                    }
                }
            }
        }
    }

    private fun evalJs(js: String) {
        if (::webView.isInitialized) {
            webView.evaluateJavascript(js, null)
        }
    }

    override fun onDestroy() {
        RouterService.onLogUpdated = null
        scope.cancel()
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getStateJson(): String {
            return JSONObject().apply {
                put("ttl", prefs.ttlValue)
                put("ssid", prefs.hotspotSsid)
                put("pass", prefs.hotspotPass)
                put("vless", prefs.vlessUri)
                put("vpnMode", prefs.vpnMode)
                put("autoBoot", prefs.autoStartBoot)
                put("autoUsb", prefs.autoUsbPull)
                put("running", RouterService.isRunning)
                put("lastLog", RouterService.lastLog)
            }.toString()
        }

        @JavascriptInterface
        fun saveSettings(
            ttl: Int,
            ssid: String,
            pass: String,
            vless: String,
            vpnMode: String,
            autoBoot: Boolean,
            autoUsb: Boolean
        ) {
            prefs.ttlValue = ttl.coerceIn(1, 255)
            prefs.hotspotSsid = ssid.trim()
            prefs.hotspotPass = pass.trim()
            prefs.vlessUri = vless.trim()
            prefs.vpnMode = vpnMode
            prefs.autoStartBoot = autoBoot
            prefs.autoUsbPull = autoUsb
        }

        @JavascriptInterface
        fun startRouter() {
            val intent = Intent(this@MainActivity, RouterService::class.java).apply {
                action = RouterService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        @JavascriptInterface
        fun stopRouter() {
            val intent = Intent(this@MainActivity, RouterService::class.java).apply {
                action = RouterService.ACTION_STOP
            }
            startService(intent)
        }

        @JavascriptInterface
        fun applyTtlNow(ttl: Int) {
            prefs.ttlValue = ttl.coerceIn(1, 255)
            scope.launch(Dispatchers.IO) {
                val res = RootEngine.applyTtl(prefs.ttlValue)
                withContext(Dispatchers.Main) {
                    evalJs("window.appendLog(${JSONObject.quote(res)})")
                }
            }
        }

        @JavascriptInterface
        fun pullUsbNow() {
            scope.launch(Dispatchers.IO) {
                val (_, log) = RootEngine.pullUsbInternet()
                withContext(Dispatchers.Main) {
                    evalJs("window.appendLog(${JSONObject.quote(log)})")
                }
            }
        }

        @JavascriptInterface
        fun runDiagnostics() {
            scope.launch(Dispatchers.IO) {
                val report = RootEngine.runDiagnostics(applicationContext)
                withContext(Dispatchers.Main) {
                    evalJs("window.appendLog(${JSONObject.quote(report)})")
                }
            }
        }

        @JavascriptInterface
        fun pickHboxFile() {
            runOnUiThread {
                try {
                    openHboxLauncher.launch(arrayOf("*/*"))
                } catch (_: Exception) {
                    scanDownloadHbox()
                }
            }
        }

        @JavascriptInterface
        fun scanDownloadHbox() {
            scope.launch(Dispatchers.IO) {
                val files = RootEngine.listDownloadHboxFiles()
                if (files.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        evalJs("window.appendLog(${JSONObject.quote("⚠ لم يتم العثور على أي ملف بامتداد .hbox في مجلد Download")})")
                    }
                } else {
                    try {
                        val content = RootEngine.readFileAsRoot(files.first())
                        val decoded = CryptoHbox.decryptFromHbox(content)
                        prefs.vlessUri = decoded
                        val parsed = VlessParser.parse(decoded)
                        withContext(Dispatchers.Main) {
                            evalJs("window.onHboxLoaded(${JSONObject.quote(decoded)}, ${JSONObject.quote("✓ تم سحب ملف ${files.first()} تلقائياً (${parsed.remark})")})")
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            evalJs("window.appendLog(${JSONObject.quote("✗ خطأ بملف .hbox: " + e.message)})")
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun exportHboxFile(rawVless: String, fileName: String) {
            scope.launch(Dispatchers.IO) {
                try {
                    VlessParser.parse(rawVless)
                    val encrypted = CryptoHbox.encryptToHbox(rawVless)
                    val cleanName = (if (fileName.isBlank()) "server" else fileName)
                        .removeSuffix(".hbox") + ".hbox"
                    val savedPath = RootEngine.writeFileToDownloads(cleanName, encrypted)
                    withContext(Dispatchers.Main) {
                        evalJs("window.appendLog(${JSONObject.quote("✓ تم تشفير وتصدير الملف بنجاح إلى:\n$savedPath")})")
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        evalJs("window.appendLog(${JSONObject.quote("✗ فشل التصدير: " + e.message)})")
                    }
                }
            }
        }
    }
}
