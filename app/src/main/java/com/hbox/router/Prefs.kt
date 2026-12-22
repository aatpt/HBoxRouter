package com.hbox.router

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object Prefs {
    private const val NAME = "hbox_router_lan_prefs"
    private const val DP_NAME = "hbox_router_direct_boot_prefs"

    private const val DEFAULT_VLESS =
        "vless://a4a36e94-32bf-4b6d-b01c-6fae4b404c6e@uuk.iraqco.online:80?encryption=none&host=www.waze.com&path=%2F&security=none&type=ws#Waze-80"

    private fun dpContext(ctx: Context): Context {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try { ctx.createDeviceProtectedStorageContext() } catch (_: Exception) { ctx }
        } else {
            ctx
        }
    }

    private fun sp(ctx: Context): SharedPreferences {
        return try {
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        } catch (_: Exception) {
            // Before user unlock on Direct Boot, fall back to Device-Protected Storage safely
            dpContext(ctx).getSharedPreferences(DP_NAME, Context.MODE_PRIVATE)
        }
    }

    private fun dpSp(ctx: Context): SharedPreferences =
        dpContext(ctx).getSharedPreferences(DP_NAME, Context.MODE_PRIVATE)

    fun syncToDirectBoot(ctx: Context) {
        try {
            val src = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            val dst = dpSp(ctx).edit()
            dst.putString("ssid", src.getString("ssid", "HBox-5G"))
            dst.putString("password", src.getString("password", "12345678"))
            dst.putString("wifi_band", src.getString("wifi_band", "5ghz"))
            dst.putInt("wifi_channel", src.getInt("wifi_channel", 36))
            dst.putBoolean("wifi_hidden", src.getBoolean("wifi_hidden", false))
            dst.putInt("ttl", src.getInt("ttl", 67))
            dst.putBoolean("auto_lan", src.getBoolean("auto_lan", true))
            dst.putBoolean("auto_boot", src.getBoolean("auto_boot", true))
            dst.putBoolean("game_udp", src.getBoolean("game_udp", true))
            dst.putString("vpn_mode", src.getString("vpn_mode", "vless"))
            dst.putString("vless_uri", src.getString("vless_uri", DEFAULT_VLESS))
            dst.putString("web_pin", src.getString("web_pin", ""))
            dst.putString("blocked_macs", src.getString("blocked_macs", "[]"))
            dst.apply()
        } catch (_: Exception) {}
    }

    fun getSsid(ctx: Context): String = sp(ctx).getString("ssid", "HBox-5G") ?: "HBox-5G"
    fun setSsid(ctx: Context, v: String) {
        val clean = v.ifBlank { "HBox-5G" }
        sp(ctx).edit().putString("ssid", clean).apply()
        dpSp(ctx).edit().putString("ssid", clean).apply()
    }

    fun getPassword(ctx: Context): String = sp(ctx).getString("password", "12345678") ?: "12345678"
    fun setPassword(ctx: Context, v: String) {
        val clean = if (v.length >= 8) v else "12345678"
        sp(ctx).edit().putString("password", clean).apply()
        dpSp(ctx).edit().putString("password", clean).apply()
    }

    fun getWifiBand(ctx: Context): String = sp(ctx).getString("wifi_band", "5ghz") ?: "5ghz"
    fun setWifiBand(ctx: Context, v: String) {
        sp(ctx).edit().putString("wifi_band", v).apply()
        dpSp(ctx).edit().putString("wifi_band", v).apply()
    }

    fun getWifiChannel(ctx: Context): Int = sp(ctx).getInt("wifi_channel", 36)
    fun setWifiChannel(ctx: Context, v: Int) {
        sp(ctx).edit().putInt("wifi_channel", v).apply()
        dpSp(ctx).edit().putInt("wifi_channel", v).apply()
    }

    fun getWifiHidden(ctx: Context): Boolean = sp(ctx).getBoolean("wifi_hidden", false)
    fun setWifiHidden(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean("wifi_hidden", v).apply()
        dpSp(ctx).edit().putBoolean("wifi_hidden", v).apply()
    }

    fun getTtl(ctx: Context): Int = sp(ctx).getInt("ttl", 67)
    fun setTtl(ctx: Context, v: Int) {
        val c = v.coerceIn(1, 255)
        sp(ctx).edit().putInt("ttl", c).apply()
        dpSp(ctx).edit().putInt("ttl", c).apply()
    }

    fun getAutoLan(ctx: Context): Boolean = sp(ctx).getBoolean("auto_lan", true)
    fun setAutoLan(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean("auto_lan", v).apply()
        dpSp(ctx).edit().putBoolean("auto_lan", v).apply()
    }

    fun getAutoBoot(ctx: Context): Boolean {
        return try {
            sp(ctx).getBoolean("auto_boot", true)
        } catch (_: Exception) {
            dpSp(ctx).getBoolean("auto_boot", true)
        }
    }

    fun setAutoBoot(ctx: Context, v: Boolean) {
        try { sp(ctx).edit().putBoolean("auto_boot", v).apply() } catch (_: Exception) {}
        try { dpSp(ctx).edit().putBoolean("auto_boot", v).apply() } catch (_: Exception) {}
    }

    fun getGameUdp(ctx: Context): Boolean = sp(ctx).getBoolean("game_udp", true)
    fun setGameUdp(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean("game_udp", v).apply()
        dpSp(ctx).edit().putBoolean("game_udp", v).apply()
    }

    fun getVpnMode(ctx: Context): String = sp(ctx).getString("vpn_mode", "vless") ?: "vless"
    fun setVpnMode(ctx: Context, v: String) {
        sp(ctx).edit().putString("vpn_mode", v).apply()
        dpSp(ctx).edit().putString("vpn_mode", v).apply()
    }

    fun getVlessUri(ctx: Context): String = sp(ctx).getString("vless_uri", DEFAULT_VLESS) ?: DEFAULT_VLESS
    fun setVlessUri(ctx: Context, v: String) {
        val clean = v.trim()
        sp(ctx).edit().putString("vless_uri", clean).apply()
        dpSp(ctx).edit().putString("vless_uri", clean).apply()
    }

    fun getWebPin(ctx: Context): String = sp(ctx).getString("web_pin", "") ?: ""
    fun setWebPin(ctx: Context, v: String) {
        val clean = v.trim()
        sp(ctx).edit().putString("web_pin", clean).apply()
        dpSp(ctx).edit().putString("web_pin", clean).apply()
    }

    fun getBlockedMacs(ctx: Context): Set<String> {
        val raw = sp(ctx).getString("blocked_macs", "[]") ?: "[]"
        val out = linkedSetOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val m = arr.optString(i).trim().lowercase()
                if (m.length >= 11) out.add(m)
            }
        } catch (_: Exception) {}
        return out
    }

    fun setMacBlocked(ctx: Context, mac: String, block: Boolean): Set<String> {
        val clean = mac.trim().lowercase()
        val set = getBlockedMacs(ctx).toMutableSet()
        if (clean.length >= 11) {
            if (block) set.add(clean) else set.remove(clean)
        }
        val arr = JSONArray()
        set.forEach { arr.put(it) }
        val str = arr.toString()
        sp(ctx).edit().putString("blocked_macs", str).apply()
        dpSp(ctx).edit().putString("blocked_macs", str).apply()
        return set
    }

    fun getSavedServers(ctx: Context): JSONArray {
        val raw = sp(ctx).getString("saved_servers", null)
        if (!raw.isNullOrBlank()) {
            try {
                return JSONArray(raw)
            } catch (_: Exception) {}
        }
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

    fun exportAllToJson(ctx: Context): JSONObject {
        val blockedArr = JSONArray()
        getBlockedMacs(ctx).forEach { blockedArr.put(it) }
        return JSONObject()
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
            .put("blockedMacs", blockedArr)
            .put("savedServers", getSavedServers(ctx))
    }
}
