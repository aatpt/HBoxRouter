package com.hbox.router

import android.content.Context

object Prefs {
    private const val NAME = "hbox_router_lan_prefs"

    private const val DEFAULT_VLESS =
        "vless://a4a36e94-32bf-4b6d-b01c-6fae4b404c6e@uuk.iraqco.online:80?encryption=none&host=www.waze.com&path=%2F&security=none&type=ws#Waze-80"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun getSsid(ctx: Context): String = sp(ctx).getString("ssid", "HBox-WiFi") ?: "HBox-WiFi"
    fun setSsid(ctx: Context, v: String) = sp(ctx).edit().putString("ssid", v.ifBlank { "HBox-WiFi" }).apply()

    fun getPassword(ctx: Context): String = sp(ctx).getString("password", "12345678") ?: "12345678"
    fun setPassword(ctx: Context, v: String) = sp(ctx).edit().putString("password", if (v.length >= 8) v else "12345678").apply()

    fun getTtl(ctx: Context): Int = sp(ctx).getInt("ttl", 67)
    fun setTtl(ctx: Context, v: Int) = sp(ctx).edit().putInt("ttl", v.coerceIn(1, 255)).apply()

    fun getAutoLan(ctx: Context): Boolean = sp(ctx).getBoolean("auto_lan", true)
    fun setAutoLan(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("auto_lan", v).apply()

    fun getAutoBoot(ctx: Context): Boolean = sp(ctx).getBoolean("auto_boot", true)
    fun setAutoBoot(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("auto_boot", v).apply()

    fun getVpnMode(ctx: Context): String = sp(ctx).getString("vpn_mode", "vless") ?: "vless"
    fun setVpnMode(ctx: Context, v: String) = sp(ctx).edit().putString("vpn_mode", v).apply()

    fun getVlessUri(ctx: Context): String = sp(ctx).getString("vless_uri", DEFAULT_VLESS) ?: DEFAULT_VLESS
    fun setVlessUri(ctx: Context, v: String) = sp(ctx).edit().putString("vless_uri", v.trim()).apply()

    fun isRunning(ctx: Context): Boolean = sp(ctx).getBoolean("is_running", false)
    fun setRunning(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("is_running", v).apply()
}
