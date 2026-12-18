package com.hbox.router

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.URLDecoder

data class ParsedVless(
    val uuid: String,
    val serverHost: String,
    val serverPort: Int,
    val remark: String,
    val configJson: String
)

object VlessParser {

    fun parse(vlessUriRaw: String): ParsedVless {
        val clean = vlessUriRaw.trim()
        if (!clean.startsWith("vless://", ignoreCase = true)) {
            throw IllegalArgumentException("الرابط يجب أن يبدأ بـ vless://")
        }

        val uri = Uri.parse(clean)
        val uuid = uri.userInfo ?: throw IllegalArgumentException("UUID غير موجود بالرابط")
        val host = uri.host ?: throw IllegalArgumentException("عنوان السيرفر غير موجود")
        val port = if (uri.port > 0) uri.port else 443
        val remark = uri.fragment?.let {
            try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it }
        } ?: host

        val network = uri.getQueryParameter("type")?.lowercase() ?: "tcp"
        val security = uri.getQueryParameter("security")?.lowercase() ?: "none"
        val encryption = uri.getQueryParameter("encryption") ?: "none"
        val flow = uri.getQueryParameter("flow") ?: ""
        val sni = uri.getQueryParameter("sni") ?: uri.getQueryParameter("peer") ?: ""
        val hostHeader = uri.getQueryParameter("host") ?: ""
        val rawPath = uri.getQueryParameter("path") ?: "/"
        val path = try { URLDecoder.decode(rawPath, "UTF-8") } catch (_: Exception) { rawPath }
        val alpnParam = uri.getQueryParameter("alpn") ?: ""
        val fp = uri.getQueryParameter("fp") ?: ""
        val pbk = uri.getQueryParameter("pbk") ?: ""
        val sid = uri.getQueryParameter("sid") ?: ""
        val serviceName = uri.getQueryParameter("serviceName") ?: ""

        val root = JSONObject()

        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
        })

        root.put("dns", JSONObject().apply {
            put("servers", JSONArray().apply {
                put("1.1.1.1")
                put("8.8.8.8")
            })
        })

        val inbounds = JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "transparent-in")
                put("listen", "0.0.0.0")
                put("port", 12345)
                put("protocol", "dokodemo-door")
                put("settings", JSONObject().apply {
                    put("network", "tcp")
                    put("followRedirect", true)
                })
                put("sniffing", JSONObject().apply {
                    put("enabled", true)
                    put("destOverride", JSONArray().apply {
                        put("http")
                        put("tls")
                    })
                })
            })
            put(JSONObject().apply {
                put("tag", "dns-in")
                put("listen", "0.0.0.0")
                put("port", 1053)
                put("protocol", "dokodemo-door")
                put("settings", JSONObject().apply {
                    put("address", "8.8.8.8")
                    put("port", 53)
                    put("network", "udp,tcp")
                })
            })
            put(JSONObject().apply {
                put("tag", "socks-in")
                put("listen", "127.0.0.1")
                put("port", 10808)
                put("protocol", "socks")
                put("settings", JSONObject().apply {
                    put("udp", true)
                })
            })
        }
        root.put("inbounds", inbounds)

        val userObj = JSONObject().apply {
            put("id", uuid)
            put("encryption", encryption)
            if (flow.isNotEmpty()) put("flow", flow)
        }

        val vnextObj = JSONObject().apply {
            put("address", host)
            put("port", port)
            put("users", JSONArray().apply { put(userObj) })
        }

        val streamSettings = JSONObject().apply {
            put("network", network)
            put("security", security)
            put("sockopt", JSONObject().apply {
                put("mark", 255)
            })

            if (security == "tls") {
                val tlsObj = JSONObject().apply {
                    put("allowInsecure", true)
                    val targetSni = if (sni.isNotEmpty()) sni else if (hostHeader.isNotEmpty()) hostHeader else host
                    put("serverName", targetSni)
                    if (fp.isNotEmpty()) put("fingerprint", fp)
                    if (alpnParam.isNotEmpty()) {
                        val alpnArr = JSONArray()
                        alpnParam.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                            alpnArr.put(it)
                        }
                        if (alpnArr.length() > 0) put("alpn", alpnArr)
                    }
                }
                put("tlsSettings", tlsObj)
            } else if (security == "reality") {
                val realityObj = JSONObject().apply {
                    put("serverName", if (sni.isNotEmpty()) sni else host)
                    put("fingerprint", if (fp.isNotEmpty()) fp else "chrome")
                    put("publicKey", pbk)
                    put("shortId", sid)
                }
                put("realitySettings", realityObj)
            }

            when (network) {
                "ws" -> {
                    val wsObj = JSONObject().apply {
                        put("path", if (path.isEmpty()) "/" else path)
                        if (hostHeader.isNotEmpty()) {
                            put("headers", JSONObject().apply {
                                put("Host", hostHeader)
                            })
                        }
                    }
                    put("wsSettings", wsObj)
                }
                "grpc" -> {
                    put("grpcSettings", JSONObject().apply {
                        put("serviceName", serviceName)
                    })
                }
            }
        }

        val proxyOutbound = JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vless")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().apply { put(vnextObj) })
            })
            put("streamSettings", streamSettings)
        }

        val directOutbound = JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
            put("streamSettings", JSONObject().apply {
                put("sockopt", JSONObject().apply {
                    put("mark", 255)
                })
            })
        }

        root.put("outbounds", JSONArray().apply {
            put(proxyOutbound)
            put(directOutbound)
        })

        root.put("routing", JSONObject().apply {
            put("domainStrategy", "AsIs")
            put("rules", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", JSONArray().apply { put("dns-in") })
                    put("outboundTag", "proxy")
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("ip", JSONArray().apply {
                        put("127.0.0.0/8")
                        put("10.0.0.0/8")
                        put("172.16.0.0/12")
                        put("192.168.0.0/16")
                    })
                    put("outboundTag", "direct")
                })
            })
        })

        return ParsedVless(
            uuid = uuid,
            serverHost = host,
            serverPort = port,
            remark = remark,
            configJson = root.toString(2)
        )
    }

    fun resolveServerIp(host: String): String? {
        return try {
            InetAddress.getByName(host).hostAddress
        } catch (_: Exception) {
            null
        }
    }
}
