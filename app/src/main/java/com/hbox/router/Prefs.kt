package com.hbox.router

import android.content.Context
import android.content.SharedPreferences

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("hbox_router_prefs", Context.MODE_PRIVATE)

    var ttlValue: Int
        get() = sp.getInt("ttl_value", 67)
        set(v) = sp.edit().putInt("ttl_value", v).apply()

    var hotspotSsid: String
        get() = sp.getString("hotspot_ssid", "HBox-WiFi") ?: "HBox-WiFi"
        set(v) = sp.edit().putString("hotspot_ssid", v).apply()

    var hotspotPass: String
        get() = sp.getString("hotspot_pass", "12345678") ?: "12345678"
        set(v) = sp.edit().putString("hotspot_pass", v).apply()

    var vlessUri: String
        get() = sp.getString("vless_uri", "") ?: ""
        set(v) = sp.edit().putString("vless_uri", v).apply()

    var vpnMode: String
        get() = sp.getString("vpn_mode", "xray") ?: "xray"
        set(v) = sp.edit().putString("vpn_mode", v).apply()

    var autoStartBoot: Boolean
        get() = sp.getBoolean("auto_start_boot", false)
        set(v) = sp.edit().putBoolean("auto_start_boot", v).apply()

    var autoUsbPull: Boolean
        get() = sp.getBoolean("auto_usb_pull", true)
        set(v) = sp.edit().putBoolean("auto_usb_pull", v).apply()

    var autoTtlOnOpen: Boolean
        get() = sp.getBoolean("auto_ttl_on_open", true)
        set(v) = sp.edit().putBoolean("auto_ttl_on_open", v).apply()
}
