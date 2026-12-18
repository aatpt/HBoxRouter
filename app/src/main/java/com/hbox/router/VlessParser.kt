package com.hbox.router

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

data class VlessParams(
    val uuid: String,
    val address: String,
    val port: Int,
    val encryption: String,
    val flow: String,
    val security: String,
    val type: String,
    val host: String,
    val path: String,
    val sni: String,
    val fp: String,
    val alpn: List<String>,
    val pbk: String,
    val sid: String,
    val spx: String,
    val serviceName: String,
    val remark: String
)

object VlessParser {

    fun parse(rawUri: String): VlessParams {
        val clean = rawUri.trim()
        require(clean.startsWith("vless://", ignoreCase = true)) {
            "الرابط يجب أن يبدأ بـ vless://"
        }

        val uri = URI(clean)
        val uuid = uri.userInfo?.trim().orEmpty()
        require(uuid.isNotEmpty()) { "الرابط لا يحتوي على UUID" }

        val address = uri.host?.trim().orEmpty()
        require(address.isNotEmpty()) { "الرابط لا يحتوي على عنوان السيرفر" }

        val port = if (uri.port > 0) uri.port else 443

        val queryMap = mutableMapOf<String, String>()
        val rawQuery = uri.rawQuery.orEmpty()
        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split("&")) {
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8").lowercase()
                    val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    queryMap[k] = v
                }
            }
        }

        val encryption = queryMap["encryption"].orEmpty().ifBlank { "none" }
        val flow = queryMap["flow"].orEmpty()
        val security = queryMap["security"].orEmpty().lowercase().ifBlank {
            if (port == 80 || port == 8080 || port == 8880) "none" else "tls"
        }
        val type = queryMap["type"].orEmpty().lowercase().ifBlank { "tcp" }
        val host = queryMap["host"].orEmpty()
        val path = queryMap["path"].orEmpty().ifBlank { "/" }
        val sni = queryMap["sni"].orEmpty().ifBlank { host.ifBlank { address } }
        val fp = queryMap["fp"].orEmpty().ifBlank { "chrome" }

        val rawAlpn = queryMap["alpn"].orEmpty()
        val alpnList = rawAlpn.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .let { list ->
                if (type == "ws") {
                    val filtered = list.filterNot { it.equals("h2", ignoreCase = true) }
                    if (filtered.isEmpty()) listOf("http/1.1") else filtered
                } else {
                    list
                }
            }

        val pbk = queryMap["pbk"].orEmpty()
        val sid = queryMap["sid"].orEmpty()
        val spx = queryMap["spx"].orEmpty().ifBlank { "/" }
        val serviceName = queryMap["servicename"].orEmpty()
        val remark = uri.rawFragment?.let {
            try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it }
        }.orEmpty()

        return VlessParams(
            uuid = uuid,
            address = address,
            port = port,
            encryption = encryption,
            flow = flow,
            security = security,
            type = type,
            host = host,
            path = path,
            sni = sni,
            fp = fp,
            alpn = alpnList,
            pbk = pbk,
            sid = sid,
            spx = spx,
            serviceName = serviceName,
            remark = remark
        )
    }

    fun buildXrayConfig(
        rawUri: String,
        resolvedServerIp: String? = null,
        enableUdpTproxy: Boolean = false
    ): String {
        val p = parse(rawUri)

        val root = JSONObject()
        root.put("log", JSONObject().put("loglevel", "warning"))

        // DNS over TCP routed through VLESS proxy
        val dnsObj = JSONObject()
        if (!resolvedServerIp.isNullOrBlank() && resolvedServerIp != p.address) {
            dnsObj.put("hosts", JSONObject().put(p.address, resolvedServerIp))
        }
        dnsObj.put("queryStrategy", "UseIPv4")
        dnsObj.put("servers", JSONArray().put("tcp://8.8.8.8").put("tcp://1.1.1.1"))
        root.put("dns", dnsObj)

        val inbounds = JSONArray()

        // 1. Transparent TCP redirect inbound (38+ Mbps proven fast path)
        val redirIn = JSONObject()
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
        inbounds.put(redirIn)

        // 2. Transparent DNS inbound -> resolves over TCP inside VLESS
        val dnsIn = JSONObject()
            .put("tag", "dns-in")
            .put("port", 1053)
            .put("listen", "0.0.0.0")
            .put("protocol", "dokodemo-door")
            .put("settings", JSONObject()
                .put("address", "8.8.8.8")
                .put("port", 53)
                .put("network", "tcp,udp")
            )
        inbounds.put(dnsIn)

        // 3. Local SOCKS5 inbound with FULL UDP enabled (for tun2socks gaming tunnel: PUBG / CoD / Voice)
        val socksIn = JSONObject()
            .put("tag", "socks-in")
            .put("port", 10808)
            .put("listen", "127.0.0.1")
            .put("protocol", "socks")
            .put("settings", JSONObject()
                .put("auth", "noauth")
                .put("udp", true)
                .put("ip", "127.0.0.1")
            )
        inbounds.put(socksIn)

        // 4. Optional native TPROXY UDP inbound (if TV Box kernel supports xt_TPROXY)
        if (enableUdpTproxy) {
            val tproxyUdpIn = JSONObject()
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
            inbounds.put(tproxyUdpIn)
        }

        root.put("inbounds", inbounds)

        val outbounds = JSONArray()

        val userObj = JSONObject()
            .put("id", p.uuid)
            .put("encryption", p.encryption)
        if (p.flow.isNotEmpty()) {
            userObj.put("flow", p.flow)
        }

        val vnextObj = JSONObject()
            .put("address", if (!resolvedServerIp.isNullOrBlank()) resolvedServerIp else p.address)
            .put("port", p.port)
            .put("users", JSONArray().put(userObj))

        // NO sockopt.mark so Android netd never hits 32000 unreachable!
        val streamSettings = JSONObject()
            .put("network", p.type)
            .put("security", p.security)
            .put("sockopt", JSONObject()
                .put("tcpKeepAliveIdle", 60)
            )

        when (p.security) {
            "tls" -> {
                val tlsObj = JSONObject()
                    .put("serverName", p.sni)
                    .put("allowInsecure", true)
                    .put("fingerprint", p.fp)
                if (p.alpn.isNotEmpty()) {
                    val alpnArr = JSONArray()
                    p.alpn.forEach { alpnArr.put(it) }
                    tlsObj.put("alpn", alpnArr)
                }
                streamSettings.put("tlsSettings", tlsObj)
            }
            "reality" -> {
                val realityObj = JSONObject()
                    .put("serverName", p.sni)
                    .put("fingerprint", p.fp)
                    .put("publicKey", p.pbk)
                    .put("shortId", p.sid)
                    .put("spiderX", p.spx)
                streamSettings.put("realitySettings", realityObj)
            }
        }

        when (p.type) {
            "ws" -> {
                val wsObj = JSONObject().put("path", p.path)
                val wsHost = p.host.ifBlank { p.sni }
                if (wsHost.isNotBlank()) {
                    wsObj.put("host", wsHost)
                }
                streamSettings.put("wsSettings", wsObj)
            }
            "grpc" -> {
                val grpcObj = JSONObject()
                    .put("serviceName", p.serviceName.ifBlank { p.path.trimStart('/') })
                streamSettings.put("grpcSettings", grpcObj)
            }
            "xhttp", "splithttp" -> {
                val xhttpObj = JSONObject().put("path", p.path)
                if (p.host.isNotBlank()) {
                    xhttpObj.put("host", p.host)
                }
                streamSettings.put("xhttpSettings", xhttpObj)
            }
        }

        val proxyOutbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(vnextObj)))
            .put("streamSettings", streamSettings)
        outbounds.put(proxyOutbound)

        val dnsOutbound = JSONObject()
            .put("tag", "dns-out")
            .put("protocol", "dns")
        outbounds.put(dnsOutbound)

        val directOutbound = JSONObject()
            .put("tag", "direct")
            .put("protocol", "freedom")
        outbounds.put(directOutbound)

        val blockOutbound = JSONObject()
            .put("tag", "block")
            .put("protocol", "blackhole")
        outbounds.put(blockOutbound)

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

        return root.toString(2)
    }
}
