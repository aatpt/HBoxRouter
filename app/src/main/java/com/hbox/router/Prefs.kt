package com.hbox.router

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object Prefs {
    private const val NAME = "hbox_router_lan_prefs"

    private const val DEFAULT_VLESS =
        "vless://a4a36e94-32bf-4b6d-b01c-6fae4b404c6e@uuk.iraqco.online:80?encryption=none&host=www.waze.com&path=%2F&security=none&type=ws#Waze-80"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun getSsid(ctx: Context): String = sp(ctx).getString("ssid", "HBox-5G") ?: "HBox-5G"
    fun setSsid(ctx: Context, v: String) = sp(ctx).edit().putString("ssid", v.ifBlank { "HBox-5G" }).apply()

    fun getPassword(ctx: Context): String = sp(ctx).getString("password", "12345678") ?: "12345678"
    fun setPassword(ctx: Context, v: String) = sp(ctx).edit().putString("password", if (v.length >= 8) v else "12345678").apply()

    // "5ghz" (default for T6G), "24ghz", or "auto"
    fun getWifiBand(ctx: Context): String = sp(ctx).getString("wifi_band", "5ghz") ?: "5ghz"
    fun setWifiBand(ctx: Context, v: String) = sp(ctx).edit().putString("wifi_band", v).apply()

    // 0 = Auto, or 36/40/44/48/149/153/157/161 (5GHz) / 1/6/11 (2.4GHz)
    fun getWifiChannel(ctx: Context): Int = sp(ctx).getInt("wifi_channel", 36)
    fun setWifiChannel(ctx: Context, v: Int) = sp(ctx).edit().putInt("wifi_channel", v).apply()

    fun getWifiHidden(ctx: Context): Boolean = sp(ctx).getBoolean("wifi_hidden", false)
    fun setWifiHidden(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("wifi_hidden", v).apply()

    fun getTtl(ctx: Context): Int = sp(ctx).getInt("ttl", 67)
    fun setTtl(ctx: Context, v: Int) = sp(ctx).edit().putInt("ttl", v.coerceIn(1, 255)).apply()

    fun getAutoLan(ctx: Context): Boolean = sp(ctx).getBoolean("auto_lan", true)
    fun setAutoLan(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("auto_lan", v).apply()

    fun getAutoBoot(ctx: Context): Boolean = sp(ctx).getBoolean("auto_boot", true)
    fun setAutoBoot(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("auto_boot", v).apply()

    fun getGameUdp(ctx: Context): Boolean = sp(ctx).getBoolean("game_udp", true)
    fun setGameUdp(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("game_udp", v).apply()

    fun getVpnMode(ctx: Context): String = sp(ctx).getString("vpn_mode", "vless") ?: "vless"
    fun setVpnMode(ctx: Context, v: String) = sp(ctx).edit().putString("vpn_mode", v).apply()

    fun getVlessUri(ctx: Context): String = sp(ctx).getString("vless_uri", DEFAULT_VLESS) ?: DEFAULT_VLESS
    fun setVlessUri(ctx: Context, v: String) = sp(ctx).edit().putString("vless_uri", v.trim()).apply()

    fun getWebPin(ctx: Context): String = sp(ctx).getString("web_pin", "") ?: ""
    fun setWebPin(ctx: Context, v: String) = sp(ctx).edit().putString("web_pin", v.trim()).apply()

    fun getSavedServers(ctx: Context): JSONArray {
        val raw = sp(ctx).getString("saved_servers", null)
        if (!raw.isNullOrBlank()) {
            try {
                return JSONArray(raw)
            } catch (_: Exception) {
            }
        }
        // Seed initial server from active URI
        val initArr = JSONArray()
        val cur = getVlessUri(ctx)
        if (cur.isNotBlank()) {
            val meta = try {
                val p = VlessParser.parseMeta(cur)
                JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("name", p.remark.ifBlank { "${p.address}:${p.port}" })
                    .put("protocol", p.protocol)
                    .put("address", p.address)
                    .put("port", p.port)
                    .put("uri", cur)
            } catch (_: Exception) {
                null
            }
            if (meta != null) {
                initArr.put(meta)
                sp(ctx).edit().putString("saved_servers", initArr.toString()).apply()
            }
        }
        return initArr
    }

    fun saveServersArray(ctx: Context, arr: JSONArray) {
        sp(ctx).edit().putString("saved_servers", arr.toString()).apply()
    }

    fun addOrUpdateServer(ctx: Context, rawInput: String, customName: String = ""): JSONObject {
        val uri = CryptoHbox.decrypt(rawInput.trim())
        val meta = VlessParser.parseMeta(uri)
        val arr = getSavedServers(ctx)
        val newArr = JSONArray()
        val name = customName.trim().ifBlank { meta.remark.ifBlank { "${meta.address}:${meta.port}" } }
        val entry = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("name", name)
            .put("protocol", meta.protocol)
            .put("address", meta.address)
            .put("port", meta.port)
            .put("uri", uri)

        newArr.put(entry)
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (item.optString("uri") != uri) {
                newArr.put(item)
            }
        }
        saveServersArray(ctx, newArr)
        setVlessUri(ctx, uri)
        return entry
    }

    fun deleteServerById(ctx: Context, id: String) {
        val arr = getSavedServers(ctx)
        val newArr = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (item.optString("id") != id) {
                newArr.put(item)
            }
        }
        saveServersArray(ctx, newArr)
    }

    fun exportAllToJson(ctx: Context): JSONObject = JSONObject()
        .put("ssid", getSsid(ctx))
        .put("password", getPassword(ctx))
        .put("wifiBand", getWifiBand(ctx))
        .put("wifiChannel", getWifiChannel(ctx))
        .put("wifiHidden", getWifiHidden(ctx))
        .put("ttl", getTtl(ctx))
        .put("autoLan", getAutoLan(ctx))
        .put("autoBoot", getAutoBoot(ctx))
        .put("gameUdp", getGameUdp(ctx))
        .put("vpnMode", getVpnMode(ctx))
        .put("vlessUri", getVlessUri(ctx))
        .put("webPin", getWebPin(ctx))
        .put("savedServers", getSavedServers(ctx))
}
