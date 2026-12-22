package com.hbox.router

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

data class ProxyMeta(
    val protocol: String, // "vless", "vmess", "trojan"
    val address: String,
    val port: Int,
    val security: String,
    val type: String,
    val remark: String
)

object VlessParser {

    private fun decodeUrl(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }

    private fun decodeBase64(input: String): String {
        val cleaned = input.trim().replace("-", "+").replace("_", "/")
        val pad = (4 - cleaned.length % 4) % 4
        val padded = cleaned + "=".repeat(pad)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (rawQuery.isNullOrBlank()) return map
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = decodeUrl(pair.substring(0, idx)).lowercase()
                val v = decodeUrl(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    fun parseMeta(rawUri: String): ProxyMeta {
        val clean = rawUri.trim()
        return when {
            clean.startsWith("vless://", true) -> {
                val uri = URI(clean)
                val addr = uri.host?.trim('[', ']').orEmpty()
                require(addr.isNotEmpty()) { "الرابط لا يحتوي على عنوان السيرفر" }
                val port = if (uri.port > 0) uri.port else 443
                val q = parseQuery(uri.rawQuery)
                val sec = q["security"].orEmpty().lowercase().ifBlank {
                    if (port == 80 || port == 8080 || port == 8880) "none" else "tls"
                }
                val type = q["type"].orEmpty().lowercase().ifBlank { "tcp" }
                val remark = uri.rawFragment?.let { decodeUrl(it) }.orEmpty()
                ProxyMeta("vless", addr, port, sec, type, remark)
            }
            clean.startsWith("vmess://", true) -> {
                val o = JSONObject(decodeBase64(clean.substring(8)))
                val addr = o.optString("add").trim()
                require(addr.isNotEmpty()) { "رابط VMess لا يحتوي على عنوان السيرفر" }
                val port = o.optString("port", "443").toIntOrNull() ?: o.optInt("port", 443)
                val sec = o.optString("tls", "").lowercase().ifBlank { "none" }
                val type = o.optString("net", "tcp").lowercase().ifBlank { "tcp" }
                val remark = o.optString("ps").trim()
                ProxyMeta("vmess", addr, port, sec, type, remark)
            }
            clean.startsWith("trojan://", true) -> {
                val uri = URI(clean)
                val addr = uri.host?.trim('[', ']').orEmpty()
                require(addr.isNotEmpty()) { "رابط Trojan لا يحتوي على عنوان السيرفر" }
                val port = if (uri.port > 0) uri.port else 443
                val q = parseQuery(uri.rawQuery)
                val sec = q["security"].orEmpty().lowercase().ifBlank { "tls" }
                val type = q["type"].orEmpty().lowercase().ifBlank { "tcp" }
                val remark = uri.rawFragment?.let { decodeUrl(it) }.orEmpty()
                ProxyMeta("trojan", addr, port, sec, type, remark)
            }
            else -> throw IllegalArgumentException("الرابط يجب أن يبدأ بـ vless:// أو vmess:// أو trojan://")
        }
    }

    fun buildXrayConfig(
        rawUri: String,
        resolvedServerIp: String? = null,
        apIp: String = "192.168.43.1",
        enableUdpTproxy: Boolean = false
    ): String {
        val meta = parseMeta(rawUri)
        val root = JSONObject()
        root.put("log", JSONObject().put("loglevel", "warning"))

        // DNS over TCP routed through proxy + hbox.local & hbox.router mapped to TV Box Web Panel!
        val hosts = JSONObject()
            .put("hbox.local", apIp)
            .put("hbox.router", apIp)
            .put("hbox.lan", apIp)
        if (!resolvedServerIp.isNullOrBlank() && resolvedServerIp != meta.address) {
            hosts.put(meta.address, resolvedServerIp)
        }
        val dnsObj = JSONObject()
            .put("hosts", hosts)
            .put("queryStrategy", "UseIPv4")
            .put("disableCache", false)
            .put("servers", JSONArray().put("tcp://1.1.1.1").put("tcp://8.8.8.8"))
        root.put("dns", dnsObj)

        val inbounds = JSONArray()

        // 1. Transparent TCP redirect inbound (Fast path)
        inbounds.put(JSONObject()
            .put("tag", "redir-in")
            .put("port", 12345)
            .put("listen", "0.0.0.0")
            .put("protocol", "dokodemo-door")
            .put("settings", JSONObject()
                .put("network", "tcp")
                .put("followRedirect", true)
            )
            .put("sniffing", JSONObject()
                .put("enabled", true)
                .put("destOverride", JSONArray().put("http").put("tls"))
            )
        )

        // 2. Transparent DNS inbound -> resolves via DNS-over-TCP inside VPN + serves hbox.local!
        inbounds.put(JSONObject()
            .put("tag", "dns-in")
            .put("port", 1053)
            .put("listen", "0.0.0.0")
            .put("protocol", "dokodemo-door")
            .put("settings", JSONObject()
                .put("address", "1.1.1.1")
                .put("port", 53)
                .put("network", "tcp,udp")
            )
        )

        // 3. Local SOCKS5 inbound with FULL UDP enabled (for tun2socks gaming tunnel hbox0)
        inbounds.put(JSONObject()
            .put("tag", "socks-in")
            .put("port", 10808)
            .put("listen", "127.0.0.1")
            .put("protocol", "socks")
            .put("settings", JSONObject()
                .put("auth", "noauth")
                .put("udp", true)
                .put("ip", "127.0.0.1")
            )
        )

        if (enableUdpTproxy) {
            inbounds.put(JSONObject()
                .put("tag", "tproxy-udp-in")
                .put("port", 12346)
                .put("listen", "0.0.0.0")
                .put("protocol", "dokodemo-door")
                .put("settings", JSONObject()
                    .put("network", "udp")
                    .put("followRedirect", true)
                )
                .put("streamSettings", JSONObject()
                    .put("sockopt", JSONObject().put("tproxy", "tproxy"))
                )
            )
        }

        root.put("inbounds", inbounds)

        // Build Outbound for VLESS / VMess / Trojan
        val proxyOutbound = when (meta.protocol) {
            "vless" -> buildVlessOutbound(rawUri, resolvedServerIp)
            "vmess" -> buildVmessOutbound(rawUri, resolvedServerIp)
            "trojan" -> buildTrojanOutbound(rawUri, resolvedServerIp)
            else -> throw IllegalArgumentException("بروتوكول غير مدعوم")
        }

        val outbounds = JSONArray()
            .put(proxyOutbound)
            .put(JSONObject().put("tag", "dns-out").put("protocol", "dns"))
            .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        root.put("outbounds", outbounds)

        val privateCidrs = JSONArray()
            .put("127.0.0.0/8")
            .put("10.0.0.0/8")
            .put("172.16.0.0/12")
            .put("192.168.0.0/16")
            .put("169.254.0.0/16")

        val rules = JSONArray()
            .put(JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put("dns-in"))
                .put("outboundTag", "dns-out")
            )
            .put(JSONObject()
                .put("type", "field")
                .put("ip", privateCidrs)
                .put("outboundTag", "direct")
            )

        root.put("routing", JSONObject()
            .put("domainStrategy", "AsIs")
            .put("rules", rules)
        )

        // Stability policy for multi-device T6G usage
        root.put("policy", JSONObject()
            .put("levels", JSONObject()
                .put("0", JSONObject()
                    .put("handshake", 4)
                    .put("connIdle", 180)
                    .put("uplinkOnly", 2)
                    .put("downlinkOnly", 5)
                    .put("bufferSize", 512)
                )
            )
        )

        return root.toString(2)
    }

    private fun buildStreamSettings(
        network: String,
        security: String,
        origAddr: String,
        host: String,
        path: String,
        sni: String,
        fp: String,
        alpnRaw: String,
        pbk: String,
        sid: String,
        spx: String,
        serviceName: String,
        headerType: String
    ): JSONObject {
        val net = network.lowercase().ifBlank { "tcp" }
        val sec = security.lowercase().ifBlank { "none" }
        val effectiveSni = sni.ifBlank { host.ifBlank { origAddr } }

        // NO sockopt.mark so Android netd never blackholes! Keep tcpNoDelay + keepalive for zero stalls.
        val stream = JSONObject()
            .put("network", net)
            .put("security", sec)
            .put("sockopt", JSONObject()
                .put("tcpNoDelay", true)
                .put("tcpKeepAliveIdle", 45)
                .put("tcpKeepAliveInterval", 10)
            )

        when (sec) {
            "tls" -> {
                val tlsObj = JSONObject()
                    .put("serverName", effectiveSni)
                    .put("allowInsecure", true)
                    .put("fingerprint", fp.ifBlank { "chrome" })
                val alpnList = alpnRaw.split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .let { list ->
                        if (net == "ws") {
                            val filtered = list.filterNot { it.equals("h2", true) }
                            if (filtered.isEmpty()) listOf("http/1.1") else filtered
                        } else list
                    }
                if (alpnList.isNotEmpty()) {
                    val arr = JSONArray()
                    alpnList.forEach { arr.put(it) }
                    tlsObj.put("alpn", arr)
                }
                stream.put("tlsSettings", tlsObj)
            }
            "reality" -> {
                stream.put("realitySettings", JSONObject()
                    .put("serverName", effectiveSni)
                    .put("fingerprint", fp.ifBlank { "chrome" })
                    .put("publicKey", pbk)
                    .put("shortId", sid)
                    .put("spiderX", spx.ifBlank { "/" })
                )
            }
        }

        when (net) {
            "ws" -> {
                val wsObj = JSONObject().put("path", path.ifBlank { "/" })
                val wsHost = host.ifBlank { effectiveSni }
                if (wsHost.isNotBlank()) wsObj.put("host", wsHost)
                stream.put("wsSettings", wsObj)
            }
            "httpupgrade" -> {
                val huObj = JSONObject().put("path", path.ifBlank { "/" })
                if (host.isNotBlank()) huObj.put("host", host)
                stream.put("httpupgradeSettings", huObj)
            }
            "xhttp", "splithttp" -> {
                val xObj = JSONObject().put("path", path.ifBlank { "/" })
                if (host.isNotBlank()) xObj.put("host", host)
                stream.put("xhttpSettings", xObj)
            }
            "grpc" -> {
                stream.put("grpcSettings", JSONObject()
                    .put("serviceName", serviceName.ifBlank { path.trimStart('/') })
                )
            }
            "tcp" -> {
                if (headerType.equals("http", true)) {
                    val req = JSONObject().put("path", JSONArray().put(path.ifBlank { "/" }))
                    if (host.isNotBlank()) req.put("headers", JSONObject().put("Host", JSONArray().put(host)))
                    stream.put("tcpSettings", JSONObject()
                        .put("header", JSONObject().put("type", "http").put("request", req))
                    )
                }
            }
        }
        return stream
    }

    private fun buildVlessOutbound(raw: String, resolvedIp: String?): JSONObject {
        val uri = URI(raw.trim())
        val uuid = decodeUrl(uri.userInfo.orEmpty())
        val origAddr = uri.host?.trim('[', ']').orEmpty()
        val dialAddr = if (!resolvedIp.isNullOrBlank()) resolvedIp else origAddr
        val port = if (uri.port > 0) uri.port else 443
        val q = parseQuery(uri.rawQuery)

        val encryption = q["encryption"].orEmpty().ifBlank { "none" }
        val flow = q["flow"].orEmpty()
        val net = q["type"].orEmpty().lowercase().ifBlank { "tcp" }
        val sec = q["security"].orEmpty().lowercase().ifBlank {
            if (port == 80 || port == 8080 || port == 8880) "none" else "tls"
        }

        val user = JSONObject().put("id", uuid).put("encryption", encryption)
        if (flow.isNotEmpty()) user.put("flow", flow)

        val vnext = JSONObject().put("address", dialAddr).put("port", port).put("users", JSONArray().put(user))
        val stream = buildStreamSettings(
            net, sec, origAddr,
            q["host"].orEmpty(), q["path"].orEmpty().ifBlank { "/" }, q["sni"].orEmpty(),
            q["fp"].orEmpty(), q["alpn"].orEmpty(), q["pbk"].orEmpty(), q["sid"].orEmpty(),
            q["spx"].orEmpty(), q["servicename"].orEmpty(), q["headertype"].orEmpty()
        )
        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnext)))
            .put("streamSettings", stream)
    }

    private fun buildVmessOutbound(raw: String, resolvedIp: String?): JSONObject {
        val o = JSONObject(decodeBase64(raw.trim().substring(8)))
        val origAddr = o.optString("add").trim()
        val dialAddr = if (!resolvedIp.isNullOrBlank()) resolvedIp else origAddr
        val port = o.optString("port", "443").toIntOrNull() ?: o.optInt("port", 443)
        val user = JSONObject()
            .put("id", o.optString("id").trim())
            .put("alterId", o.optString("aid", "0").toIntOrNull() ?: o.optInt("aid", 0))
            .put("security", o.optString("scy", "auto").ifBlank { "auto" })
        val vnext = JSONObject().put("address", dialAddr).put("port", port).put("users", JSONArray().put(user))
        val stream = buildStreamSettings(
            o.optString("net", "tcp"), o.optString("tls", "none"), origAddr,
            o.optString("host", ""), o.optString("path", "/"), o.optString("sni", ""),
            o.optString("fp", "chrome"), o.optString("alpn", ""), "", "", "",
            o.optString("path", ""), o.optString("type", "none")
        )
        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vmess")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnext)))
            .put("streamSettings", stream)
    }

    private fun buildTrojanOutbound(raw: String, resolvedIp: String?): JSONObject {
        val uri = URI(raw.trim())
        val password = decodeUrl(uri.userInfo.orEmpty())
        val origAddr = uri.host?.trim('[', ']').orEmpty()
        val dialAddr = if (!resolvedIp.isNullOrBlank()) resolvedIp else origAddr
        val port = if (uri.port > 0) uri.port else 443
        val q = parseQuery(uri.rawQuery)

        val server = JSONObject().put("address", dialAddr).put("port", port).put("password", password)
        val stream = buildStreamSettings(
            q["type"].orEmpty().ifBlank { "tcp" }, q["security"].orEmpty().ifBlank { "tls" }, origAddr,
            q["host"].orEmpty(), q["path"].orEmpty().ifBlank { "/" }, q["sni"].orEmpty(),
            q["fp"].orEmpty(), q["alpn"].orEmpty(), q["pbk"].orEmpty(), q["sid"].orEmpty(),
            q["spx"].orEmpty(), q["servicename"].orEmpty(), q["headertype"].orEmpty()
        )
        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "trojan")
            .put("settings", JSONObject().put("servers", JSONArray().put(server)))
            .put("streamSettings", stream)
    }
}
