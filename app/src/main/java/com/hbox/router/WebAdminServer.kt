package com.hbox.router

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

class WebAdminServer(private val ctx: Context, private val port: Int = RootEngine.WEB_PORT) {

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private var cachedHtmlBytes: ByteArray? = null

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                val ss = ServerSocket(port, 32, InetAddress.getByName("0.0.0.0"))
                ss.reuseAddress = true
                serverSocket = ss
                RouterService.appendLog("🌐 لوحة التحكم بالمتصفح (PRO MAX v5) شغالة على المنفذ $port")
                while (running) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running) {
                    RouterService.appendLog("⚠ تعذر تشغيل خادم الويب ($port): ${e.message}")
                }
                running = false
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun loadDashboardHtml(): ByteArray {
        cachedHtmlBytes?.let { return it }
        val bytes = ctx.assets.open("web_admin.html").use { it.readBytes() }
        cachedHtmlBytes = bytes
        return bytes
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val inp = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            val requestLine = readLineCrLf(inp) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore("?")

            val headers = mutableMapOf<String, String>()
            var line = readLineCrLf(inp)
            while (!line.isNullOrEmpty()) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                line = readLineCrLf(inp)
            }

            if (method == "OPTIONS") {
                sendResponse(out, "204 No Content", "text/plain", ByteArray(0))
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 524_288) ?: 0
            val bodyBytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = inp.read(bodyBytes, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            val bodyStr = String(bodyBytes, 0, readTotal, Charsets.UTF_8)

            if (method == "GET" && (rawPath == "/" || rawPath == "/index.html")) {
                sendResponse(out, "200 OK", "text/html; charset=utf-8", loadDashboardHtml())
                return
            }

            val configuredPin = Prefs.getWebPin(ctx)
            if (rawPath.startsWith("/api/") && configuredPin.isNotEmpty()) {
                val providedPin = headers["x-hbox-pin"].orEmpty()
                if (providedPin != configuredPin) {
                    val err = JSONObject().put("ok", false).put("authRequired", true).put("error", "رمز الحماية غير صحيح")
                    sendResponse(out, "401 Unauthorized", "application/json; charset=utf-8", err.toString().toByteArray())
                    return
                }
            }

            val jsonResp = routeApi(method, rawPath, bodyStr)
            sendResponse(out, "200 OK", "application/json; charset=utf-8", jsonResp.toString().toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun routeApi(method: String, path: String, body: String): JSONObject {
        return when {
            method == "GET" && path == "/api/state" -> {
                val telemetry = RootEngine.getSystemTelemetry(ctx)
                val autoBootInfo = RootEngine.getAutoBootStatus(ctx)
                JSONObject()
                    .put("ok", true)
                    .put("version", "5.0-PRO-MAX")
                    .put("serviceState", RouterService.currentState)
                    .put("settings", Prefs.exportAllToJson(ctx))
                    .put("telemetry", telemetry)
                    .put("autoBootStatus", autoBootInfo)
                    .put("logs", RouterService.getLogsSnapshot())
            }

            method == "GET" && path == "/api/boot_trace" -> {
                JSONObject()
                    .put("ok", true)
                    .put("autoBootStatus", RootEngine.getAutoBootStatus(ctx))
                    .put("trace", RootEngine.getBootTraceLog())
            }

            method == "POST" && path == "/api/settings" -> {
                val o = JSONObject(body)
                if (o.has("ssid")) Prefs.setSsid(ctx, o.optString("ssid"))
                if (o.has("password")) Prefs.setPassword(ctx, o.optString("password"))
                if (o.has("wifiBand")) Prefs.setWifiBand(ctx, o.optString("wifiBand", "5ghz"))
                if (o.has("wifiChannel")) Prefs.setWifiChannel(ctx, o.optInt("wifiChannel", 36))
                if (o.has("wifiHidden")) Prefs.setWifiHidden(ctx, o.optBoolean("wifiHidden", false))
                if (o.has("ttl")) Prefs.setTtl(ctx, o.optInt("ttl", 67))
                if (o.has("autoLan")) Prefs.setAutoLan(ctx, o.optBoolean("autoLan", true))
                if (o.has("autoBoot")) {
                    val ab = o.optBoolean("autoBoot", true)
                    Prefs.setAutoBoot(ctx, ab)
                    RootEngine.installAutoStartPersistence(ctx, ab) { RouterService.appendLog(it) }
                }
                if (o.has("gameUdp")) Prefs.setGameUdp(ctx, o.optBoolean("gameUdp", true))
                if (o.has("vpnMode")) Prefs.setVpnMode(ctx, o.optString("vpnMode", "vless"))
                if (o.has("vlessUri")) Prefs.setVlessUri(ctx, o.optString("vlessUri"))
                if (o.has("webPin")) Prefs.setWebPin(ctx, o.optString("webPin"))
                Prefs.syncToDirectBoot(ctx)
                RouterService.appendLog("🌐 تم حفظ الإعدادات من متصفح الموبايل")
                JSONObject().put("ok", true).put("message", "تم حفظ الإعدادات بنجاح")
            }

            method == "POST" && path == "/api/servers/add" -> {
                val o = JSONObject(body)
                val raw = o.optString("uri").trim()
                val name = o.optString("name").trim()
                val hotApply = o.optBoolean("applyNow", true)
                try {
                    val item = Prefs.addOrUpdateServer(ctx, raw, name)
                    RouterService.appendLog("🌐 تم إضافة سيرفر من المتصفح: ${item.optString("name")}")
                    if (hotApply && (RouterService.currentState == "running" || RouterService.currentState == "standby" || RouterService.currentState == "waiting_lan")) {
                        RouterService.startServiceCompat(ctx, RouterService.ACTION_HOT_RELOAD)
                    }
                    JSONObject().put("ok", true).put("server", item).put("message", "تمت الإضافة والتفعيل بدون قطع الواي فاي ⚡")
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", e.message ?: "رابط غير صالح")
                }
            }

            method == "POST" && path == "/api/servers/select" -> {
                val o = JSONObject(body)
                val uri = o.optString("uri").trim()
                if (uri.isBlank()) {
                    JSONObject().put("ok", false).put("error", "الرابط فارغ")
                } else {
                    Prefs.setVlessUri(ctx, uri)
                    if (RouterService.currentState == "running" || RouterService.currentState == "standby" || RouterService.currentState == "waiting_lan") {
                        RouterService.startServiceCompat(ctx, RouterService.ACTION_HOT_RELOAD)
                        JSONObject().put("ok", true).put("message", "⚡ تم تبديل وتفعيل السيرفر فوراً بدون قطع الواي فاي!")
                    } else {
                        JSONObject().put("ok", true).put("message", "تم تحديد السيرفر")
                    }
                }
            }

            method == "POST" && path == "/api/servers/delete" -> {
                val o = JSONObject(body)
                Prefs.deleteServerById(ctx, o.optString("id"))
                JSONObject().put("ok", true).put("message", "تم حذف السيرفر")
            }

            method == "POST" && path == "/api/devices/block" -> {
                val o = JSONObject(body)
                val mac = o.optString("mac").trim().lowercase()
                val block = o.optBoolean("block", true)
                if (mac.length < 11) {
                    JSONObject().put("ok", false).put("error", "عنوان MAC غير صالح")
                } else {
                    Prefs.setMacBlocked(ctx, mac, block)
                    val apIf = RouterService.activeSession?.apIf?.ifBlank { RouterService.standbyApIf } ?: RouterService.standbyApIf.ifBlank { "wlan0" }
                    RootEngine.applyBlockedDevicesRules(ctx, apIf)
                    val msg = if (block) "🚫 تم حظر الإنترنت عن الجهاز ($mac)" else "✅ تم فك الحظر عن الجهاز ($mac)"
                    RouterService.appendLog(msg)
                    JSONObject().put("ok", true).put("message", msg)
                }
            }

            method == "POST" && path == "/api/action" -> {
                val o = JSONObject(body)
                when (o.optString("cmd")) {
                    "start" -> {
                        val action = if (RouterService.currentState == "standby") {
                            RouterService.ACTION_HOT_RELOAD
                        } else {
                            RouterService.ACTION_START
                        }
                        RouterService.startServiceCompat(ctx, action)
                        JSONObject().put("ok", true).put("message", "▶ جاري تشغيل الراوتر والنواة...")
                    }
                    "stop_vpn" -> {
                        RouterService.startServiceCompat(ctx, RouterService.ACTION_STOP_VPN_ONLY)
                        JSONObject().put("ok", true).put("message", "⏸ تم إيقاف الـ VPN فقط — الواي فاي واللوحة ما زالتا شغالتين!")
                    }
                    "stop", "stop_all" -> {
                        RouterService.startServiceCompat(ctx, RouterService.ACTION_STOP)
                        JSONObject().put("ok", true).put("message", "🛑 جاري الإيقاف الشامل للراوتر والواي فاي...")
                    }
                    "restart" -> {
                        RouterService.startServiceCompat(ctx, RouterService.ACTION_RESTART)
                        JSONObject().put("ok", true).put("message", "🔄 جاري إعادة تشغيل البث والراوتر بالكامل...")
                    }
                    "hot_reload" -> {
                        RouterService.startServiceCompat(ctx, RouterService.ACTION_HOT_RELOAD)
                        JSONObject().put("ok", true).put("message", "⚡ جاري تحديث النواة بدون قطع الواي فاي...")
                    }
                    "apply_ttl" -> {
                        val ttl = o.optInt("ttl", Prefs.getTtl(ctx))
                        Prefs.setTtl(ctx, ttl)
                        RootEngine.applyTtl(ttl) { RouterService.appendLog(it) }
                        JSONObject().put("ok", true).put("message", "🛡 تم تثبيت TTL على $ttl فوراً")
                    }
                    "test_net" -> {
                        val res = RootEngine.testInternet(ctx) { RouterService.appendLog(it) }
                        JSONObject().put("ok", true).put("result", res)
                    }
                    "check_lan" -> {
                        val lan = RootEngine.detectAndPrepareLan(true, quiet = false) { RouterService.appendLog(it) }
                        JSONObject().put("ok", true).put("ip", lan.ip).put("gw", lan.gateway)
                            .put("message", if (lan.ip.isNotBlank()) "✓ LAN متصل: ${lan.ip}" else "⚠ منفذ LAN غير متصل")
                    }
                    "pull_download" -> {
                        val res = RootEngine.pullHboxFromDownload(ctx) { RouterService.appendLog(it) }
                        if (res.optBoolean("ok") && (RouterService.currentState == "running" || RouterService.currentState == "standby" || RouterService.currentState == "waiting_lan")) {
                            RouterService.startServiceCompat(ctx, RouterService.ACTION_HOT_RELOAD)
                        }
                        res.put("message", if (res.optBoolean("ok")) "📥 تم سحب وتفعيل ${res.optString("file")} بدون قطع الواي فاي!" else res.optString("error"))
                    }
                    "install_autoboot" -> {
                        Prefs.setAutoBoot(ctx, true)
                        RootEngine.installAutoStartPersistence(ctx, true) { RouterService.appendLog(it) }
                        val st = RootEngine.getAutoBootStatus(ctx)
                        JSONObject().put("ok", true).put("autoBootStatus", st)
                            .put("message", "🚀 تم تفعيل طبقات الإقلاع الذاتي: ${st.optString("layersText")}")
                    }
                    "restore_launcher" -> {
                        Prefs.setAutoBoot(ctx, false)
                        RootEngine.restoreOriginalLauncher(ctx) { RouterService.appendLog(it) }
                        JSONObject().put("ok", true).put("message", "🏠 تمت استعادة واجهة التيفي بوكس الأصلية")
                    }
                    "clear_ram" -> {
                        RootEngine.clearSystemRam { RouterService.appendLog(it) }
                        JSONObject().put("ok", true).put("message", "🧹 تم تنظيف رام التيفي بوكس بنجاح")
                    }
                    "clear_logs" -> {
                        RouterService.clearLogs()
                        JSONObject().put("ok", true).put("message", "تم مسح السجل")
                    }
                    "diagnostics" -> {
                        val rep = RootEngine.runDiagnostics(ctx)
                        RouterService.appendLog(rep)
                        JSONObject().put("ok", true).put("report", rep).put("message", "✓ اكتمل فحص PRO MAX — راجع السجل")
                    }
                    "export_hbox" -> {
                        val uri = o.optString("uri").ifBlank { Prefs.getVlessUri(ctx) }
                        val enc = CryptoHbox.encrypt(uri)
                        JSONObject().put("ok", true).put("hbox", enc)
                    }
                    "reboot_box" -> {
                        RootEngine.rebootTvBox { RouterService.appendLog(it) }
                        JSONObject().put("ok", true).put("message", "⚠ جاري إعادة تشغيل التيفي بوكس...")
                    }
                    else -> JSONObject().put("ok", false).put("error", "أمر غير معروف")
                }
            }

            else -> JSONObject().put("ok", false).put("error", "Not Found")
        }
    }

    private fun readLineCrLf(inp: BufferedInputStream): String? {
        val sb = StringBuilder()
        var b = inp.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            b = inp.read()
        }
        return sb.toString()
    }

    private fun sendResponse(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Content-Type, X-HBox-Pin\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}
