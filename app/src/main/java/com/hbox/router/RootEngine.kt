package com.hbox.router

import android.content.Context
import android.os.Build
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL

data class ShellResult(val code: Int, val output: String)

data class LanInfo(
    val iface: String,
    val linkUp: Boolean,
    val ip: String,
    val gateway: String
)

object RootEngine {
    private const val XRAY_CFG = "/data/local/tmp/hbox_xray_config.json"
    private const val XRAY_LOG = "/data/local/tmp/hbox_xray.log"
    private const val XRAY_TMP_BIN = "/data/local/tmp/hbox_xray"
    private const val HOSTAPD_CFG = "/data/local/tmp/hbox_hostapd.conf"

    fun su(command: String): ShellResult {
        return try {
            val proc = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(proc.outputStream)
            os.writeBytes(command)
            os.writeBytes("\nexit\n")
            os.flush()
            os.close()

            val sb = StringBuilder()
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val errReader = BufferedReader(InputStreamReader(proc.errorStream))

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                sb.append(line).append('\n')
            }
            while (errReader.readLine().also { line = it } != null) {
                sb.append(line).append('\n')
            }
            val code = proc.waitFor()
            ShellResult(code, sb.toString().trim())
        } catch (e: Exception) {
            ShellResult(-1, "SU Error: ${e.message}")
        }
    }

    fun hasRoot(): Boolean {
        val r = su("id")
        return r.code == 0 && r.output.contains("uid=0")
    }

    fun applyTtl(ttl: Int, log: (String) -> Unit): Boolean {
        val safeTtl = ttl.coerceIn(1, 255)
        val r = su(
            """
            sysctl -w net.ipv4.ip_default_ttl=$safeTtl >/dev/null 2>&1 || echo $safeTtl > /proc/sys/net/ipv4/ip_default_ttl
            echo $safeTtl > /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null
            cur=${'$'}(cat /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null)
            echo "CURRENT_TTL=${'$'}cur"
            if iptables -t mangle -C POSTROUTING -j TTL --ttl-set $safeTtl 2>/dev/null; then
                echo "XT_TTL=OK"
            else
                iptables -t mangle -A POSTROUTING -j TTL --ttl-set $safeTtl 2>/dev/null && echo "XT_TTL=OK" || echo "XT_TTL=NO"
            fi
            """.trimIndent()
        )
        log("✓ TTL النظام ثبت على $safeTtl")
        if (r.output.contains("XT_TTL=OK")) {
            log("✓ وحدة xt_TTL مفعلة على مستوى النواة")
        } else {
            log("ℹ النواة تعتمد على ip_default_ttl=$safeTtl (مع Xray يطبق TTL=$safeTtl تلقائياً لكل الأجهزة المكنكة)")
        }
        return true
    }

    fun detectAndPrepareLan(autoActivate: Boolean, log: (String) -> Unit): LanInfo {
        val autoFlag = if (autoActivate) "1" else "0"
        val detectScript = """
            LAN_IF=""
            for i in eth0 eth1 enp0s0; do
                if [ -d "/sys/class/net/${'$'}i" ]; then
                    LAN_IF="${'$'}i"
                    break
                fi
            done
            if [ -z "${'$'}LAN_IF" ]; then
                for p in /sys/class/net/eth*; do
                    if [ -d "${'$'}p" ]; then
                        LAN_IF=${'$'}(basename "${'$'}p")
                        break
                    fi
                done
            fi
            echo "IFACE=${'$'}LAN_IF"
            if [ -n "${'$'}LAN_IF" ]; then
                ip link set "${'$'}LAN_IF" up 2>/dev/null
                CARRIER=${'$'}(cat "/sys/class/net/${'$'}LAN_IF/carrier" 2>/dev/null || echo "0")
                IP=${'$'}(ip -4 addr show dev "${'$'}LAN_IF" 2>/dev/null | awk '/inet / {print ${'$'}2}' | cut -d/ -f1 | head -n1)
                if [ -z "${'$'}IP" ] && [ "$autoFlag" = "1" ]; then
                    if command -v dhcpcd >/dev/null 2>&1; then
                        dhcpcd -t 4 "${'$'}LAN_IF" >/dev/null 2>&1
                    elif command -v udhcpc >/dev/null 2>&1; then
                        udhcpc -i "${'$'}LAN_IF" -n -q -t 4 >/dev/null 2>&1
                    fi
                    sleep 1
                    IP=${'$'}(ip -4 addr show dev "${'$'}LAN_IF" 2>/dev/null | awk '/inet / {print ${'$'}2}' | cut -d/ -f1 | head -n1)
                fi
                GW=${'$'}(ip route show table all 2>/dev/null | grep "default via" | grep "${'$'}LAN_IF" | head -n1 | awk '{for(i=1;i<=NF;i++) if(${'$'}i=="via") {print ${'$'}(i+1); exit}}')
                if [ -z "${'$'}GW" ]; then
                    GW=${'$'}(ip route get 8.8.8.8 2>/dev/null | awk '{for(i=1;i<=NF;i++) if(${'$'}i=="via") {print ${'$'}(i+1); exit}}')
                fi
                if [ -n "${'$'}GW" ]; then
                    if ! ip route show table main 2>/dev/null | grep -q "^default "; then
                        ip route replace default via "${'$'}GW" dev "${'$'}LAN_IF" 2>/dev/null
                    fi
                fi
                echo "CARRIER=${'$'}CARRIER"
                echo "IP=${'$'}IP"
                echo "GW=${'$'}GW"
            fi
        """.trimIndent()

        val res = su(detectScript)
        val map = res.output.lines()
            .filter { it.contains("=") }
            .associate {
                val idx = it.indexOf('=')
                it.substring(0, idx).trim() to it.substring(idx + 1).trim()
            }

        val iface = map["IFACE"].orEmpty().ifBlank { "eth0" }
        val carrier = map["CARRIER"] == "1"
        val ip = map["IP"].orEmpty()
        val gw = map["GW"].orEmpty()

        if (ip.isNotEmpty()) {
            log("✓ منفذ الـ LAN متصل ($iface) | IP: $ip | GW: ${gw.ifBlank { "تلقائي" }}")
        } else if (carrier) {
            log("⚠ كيبل الـ LAN موصل ($iface) لكن لم يسحب IP بعد — تأكد أن الراوتر يوزع DHCP")
        } else {
            log("⚠ لم يتم اكتشاف اتصال على منفذ الـ LAN ($iface) — تأكد من ربط كيبل الراوتر بالتيفي بوكس")
        }

        return LanInfo(iface, carrier || ip.isNotEmpty(), ip, gw)
    }

    private fun resolveServerIpv4(host: String, log: (String) -> Unit): List<String> {
        val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        if (ipv4Regex.matches(host)) {
            return listOf(host)
        }
        val result = linkedSetOf<String>()
        try {
            val all = InetAddress.getAllByName(host)
            for (addr in all) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    addr.hostAddress?.let { result.add(it) }
                }
            }
        } catch (_: Exception) {
        }

        if (result.isEmpty()) {
            val pingRes = su("ping -c 1 -W 2 $host 2>/dev/null | head -n1")
            val match = Regex("""\((\d{1,3}(?:\.\d{1,3}){3})\)""").find(pingRes.output)
            match?.groupValues?.getOrNull(1)?.let { result.add(it) }
        }

        if (result.isNotEmpty()) {
            log("✓ تم تحديد IP السيرفر ($host): ${result.joinToString(", ")}")
        } else {
            log("⚠ تعذر حل اسم الدومين ($host) مسبقاً — سيحاول Xray الاتصال مباشرة")
        }
        return result.toList()
    }

    private fun prepareXrayBinary(ctx: Context): String? {
        val nativeBin = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")
        if (nativeBin.exists() && nativeBin.length() > 100_000) {
            val testDirect = su("\"${nativeBin.absolutePath}\" version 2>&1 | head -n1")
            if (testDirect.code == 0 && testDirect.output.contains("Xray", ignoreCase = true)) {
                return nativeBin.absolutePath
            }
            su("cp \"${nativeBin.absolutePath}\" $XRAY_TMP_BIN && chmod 755 $XRAY_TMP_BIN")
            val testTmp = su("$XRAY_TMP_BIN version 2>&1 | head -n1")
            if (testTmp.code == 0 && testTmp.output.contains("Xray", ignoreCase = true)) {
                return XRAY_TMP_BIN
            }
        }
        return null
    }

    private fun startHotspot(ssid: String, password: String, log: (String) -> Unit): String {
        val safeSsid = ssid.replace("\"", "").ifBlank { "HBox-WiFi" }
        val safePass = password.replace("\"", "").let { if (it.length >= 8) it else "12345678" }

        su(
            """
            sysctl -w net.ipv4.ip_forward=1 >/dev/null 2>&1 || echo 1 > /proc/sys/net/ipv4/ip_forward
            sysctl -w net.ipv4.conf.all.rp_filter=0 >/dev/null 2>&1
            sysctl -w net.ipv4.conf.default.rp_filter=0 >/dev/null 2>&1
            """.trimIndent()
        )

        val cmdRes = su("cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" 2>&1")
        if (cmdRes.code == 0 && !cmdRes.output.contains("Unknown", ignoreCase = true)) {
            log("✓ تم تشغيل نقطة الاتصال ($safeSsid) عبر النظام")
        }

        var apIf = ""
        for (attempt in 1..6) {
            val check = su(
                """
                for cand in ap0 swlan0 softap0 wlan0 wlan1; do
                    if [ -d "/sys/class/net/${'$'}cand" ]; then
                        IP=${'$'}(ip -4 addr show dev "${'$'}cand" 2>/dev/null | awk '/inet / {print ${'$'}2}' | head -n1)
                        if [ -n "${'$'}IP" ]; then
                            echo "${'$'}cand"
                            break
                        fi
                    fi
                done
                """.trimIndent()
            ).output.trim()
            if (check.isNotEmpty()) {
                apIf = check.lines().first().trim()
                break
            }
            Thread.sleep(500)
        }

        if (apIf.isEmpty()) {
            log("ℹ محاولة تشغيل نقطة الاتصال عبر hostapd...")
            apIf = "wlan0"
            val hostapdConf = """
                interface=wlan0
                driver=nl80211
                ssid=$safeSsid
                hw_mode=g
                channel=6
                wpa=2
                wpa_passphrase=$safePass
                wpa_key_mgmt=WPA-PSK
                rsn_pairwise=CCMP
            """.trimIndent()
            su(
                """
                svc wifi disable 2>/dev/null
                sleep 1
                cat << 'EOF' > $HOSTAPD_CFG
$hostapdConf
EOF
                ip link set wlan0 up 2>/dev/null
                ip addr flush dev wlan0 2>/dev/null
                ip addr add 192.168.43.1/24 dev wlan0 2>/dev/null
                killall hostapd 2>/dev/null
                hostapd -B $HOSTAPD_CFG >/dev/null 2>&1
                if command -v dnsmasq >/dev/null 2>&1; then
                    killall dnsmasq 2>/dev/null
                    dnsmasq --interface=wlan0 --bind-interfaces --dhcp-range=192.168.43.10,192.168.43.200,12h --dhcp-option=3,192.168.43.1 --dhcp-option=6,192.168.43.1 2>/dev/null
                fi
                """.trimIndent()
            )
        }

        log("✓ واجهة بث الواي فاي النشطة: $apIf")
        return apIf
    }

    private fun clearFirewallRules() {
        su(
            """
            while iptables -t nat -D PREROUTING -j HBOX_PRE 2>/dev/null; do :; done
            for cand in wlan0 wlan1 ap0 swlan0 softap0; do
                while iptables -t nat -D PREROUTING -i ${'$'}cand -j HBOX_PRE 2>/dev/null; do :; done
            done
            while iptables -t nat -D OUTPUT -j HBOX_OUT 2>/dev/null; do :; done
            while iptables -D INPUT -j HBOX_IN 2>/dev/null; do :; done
            while iptables -D FORWARD -j HBOX_FWD 2>/dev/null; do :; done

            iptables -t nat -F HBOX_PRE 2>/dev/null; iptables -t nat -X HBOX_PRE 2>/dev/null
            iptables -t nat -F HBOX_OUT 2>/dev/null; iptables -t nat -X HBOX_OUT 2>/dev/null
            iptables -F HBOX_IN 2>/dev/null; iptables -X HBOX_IN 2>/dev/null
            iptables -F HBOX_FWD 2>/dev/null; iptables -X HBOX_FWD 2>/dev/null

            ip rule del priority 10050 2>/dev/null
            """.trimIndent()
        )
    }

    fun stopRouter(log: (String) -> Unit) {
        clearFirewallRules()
        su(
            """
            pkill -f hbox_xray_config.json 2>/dev/null
            killall libxray.so hbox_xray 2>/dev/null
            cmd wifi stop-softap 2>/dev/null
            killall hostapd 2>/dev/null
            """.trimIndent()
        )
        log("⏹ تم إيقاف الراوتر ونواة VLESS وتنظيف قواعد التوجيه")
    }

    fun startRouter(ctx: Context, log: (String) -> Unit): Boolean {
        if (!hasRoot()) {
            log("❌ صلاحية الروت (SU) غير متوفرة على هذا الجهاز!")
            return false
        }

        clearFirewallRules()
        su("pkill -f hbox_xray_config.json 2>/dev/null; killall libxray.so hbox_xray 2>/dev/null")

        val ttl = Prefs.getTtl(ctx)
        val ssid = Prefs.getSsid(ctx)
        val pass = Prefs.getPassword(ctx)
        val mode = Prefs.getVpnMode(ctx)
        val autoLan = Prefs.getAutoLan(ctx)

        applyTtl(ttl, log)

        val lan = detectAndPrepareLan(autoLan, log)
        val lanIf = lan.iface

        val apIf = startHotspot(ssid, pass, log)

        when (mode) {
            "vless" -> {
                val vlessUri = Prefs.getVlessUri(ctx)
                if (vlessUri.isBlank()) {
                    log("❌ لا يوجد رابط VLESS! أضف رابطاً أو استورد ملف .hbox")
                    return false
                }

                val parsed = try {
                    VlessParser.parse(vlessUri)
                } catch (e: Exception) {
                    log("❌ خطأ في صيغة رابط VLESS: ${e.message}")
                    return false
                }

                val xrayBin = prepareXrayBinary(ctx)
                if (xrayBin == null) {
                    log("❌ نواة Xray غير موجودة أو غير متوافقة مع معمارية الجهاز (${Build.SUPPORTED_ABIS.joinToString()})")
                    return false
                }

                val verOut = su("\"$xrayBin\" version 2>&1 | head -n1").output.trim()
                log("✓ نواة Xray الجاهزة: $verOut")

                val serverIps = resolveServerIpv4(parsed.address, log)

                val configJson = VlessParser.buildXrayConfig(vlessUri, serverIps.firstOrNull())
                val cfgFile = File(ctx.cacheDir, "hbox_xray_config.json")
                cfgFile.writeText(configJson, Charsets.UTF_8)

                su(
                    """
                    cp "${cfgFile.absolutePath}" $XRAY_CFG
                    chmod 644 $XRAY_CFG
                    rm -f $XRAY_LOG
                    nohup "$xrayBin" run -c $XRAY_CFG > $XRAY_LOG 2>&1 < /dev/null &
                    """.trimIndent()
                )

                Thread.sleep(1600)
                val aliveCheck = su("ps -A 2>/dev/null | grep -E 'libxray|hbox_xray' | grep -v grep; ps 2>/dev/null | grep -E 'libxray|hbox_xray' | grep -v grep")
                val xrayLogContent = su("cat $XRAY_LOG 2>/dev/null").output.trim()

                if (aliveCheck.output.isBlank() || xrayLogContent.contains("Failed to start", ignoreCase = true)) {
                    log("❌ تعذر تشغيل نواة VLESS:")
                    if (xrayLogContent.isNotEmpty()) {
                        log(xrayLogContent)
                    }
                    return false
                }

                log("✓ نواة VLESS تعمل بنجاح (بورت ${parsed.port} | ${parsed.security.uppercase()} | ${parsed.type.uppercase()})")

                val bypassServerLines = serverIps.joinToString("\n") { ip ->
                    """
                    iptables -t nat -A HBOX_PRE -d $ip -j RETURN
                    iptables -t nat -A HBOX_OUT -d $ip -j RETURN
                    """.trimIndent()
                }
                val hasResolvedIp = if (serverIps.isNotEmpty()) "1" else "0"

                val fwScript = """
                    iptables -N HBOX_IN 2>/dev/null || iptables -F HBOX_IN
                    iptables -A HBOX_IN -i $apIf -p tcp --dport 12345 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p udp --dport 1053 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p tcp --dport 1053 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p udp --dport 67:68 -j ACCEPT
                    iptables -I INPUT 1 -j HBOX_IN

                    iptables -t nat -N HBOX_PRE 2>/dev/null || iptables -t nat -F HBOX_PRE
                    iptables -t nat -A HBOX_PRE -p udp --dport 53 -j REDIRECT --to-ports 1053
                    iptables -t nat -A HBOX_PRE -p tcp --dport 53 -j REDIRECT --to-ports 1053
                    for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4; do
                        iptables -t nat -A HBOX_PRE -d ${'$'}net -j RETURN
                    done

                    iptables -t nat -N HBOX_OUT 2>/dev/null || iptables -t nat -F HBOX_OUT
                    MARK_OK=0
                    if iptables -t nat -A HBOX_OUT -m mark --mark 255 -j RETURN 2>/dev/null; then
                        MARK_OK=1
                    fi
                    iptables -t nat -A HBOX_OUT -d 127.0.0.0/8 -j RETURN
                    $bypassServerLines
                    if [ "${'$'}MARK_OK" = "1" ] || [ "$hasResolvedIp" = "1" ]; then
                        iptables -t nat -A HBOX_OUT -p udp --dport 53 -j REDIRECT --to-ports 1053
                        iptables -t nat -A HBOX_OUT -p tcp --dport 53 -j REDIRECT --to-ports 1053
                    fi
                    for net in 0.0.0.0/8 10.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4; do
                        iptables -t nat -A HBOX_OUT -d ${'$'}net -j RETURN
                    done

                    iptables -t nat -A HBOX_PRE -p tcp -j REDIRECT --to-ports 12345
                    iptables -t nat -A HBOX_OUT -p tcp -j REDIRECT --to-ports 12345

                    iptables -t nat -I PREROUTING 1 -i $apIf -j HBOX_PRE
                    iptables -t nat -I OUTPUT 1 -j HBOX_OUT

                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -p udp --dport 443 -j DROP
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD

                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                    echo "MARK_OK=${'$'}MARK_OK"
                """.trimIndent()

                su(fwScript)
                log("✓ تم تفعيل التوجيه الشفاف (TCP→12345 | DNS→1053) بين $lanIf و $apIf")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl | LAN: $lanIf")
                return true
            }

            "tun0" -> {
                val tunCheck = su("ip link show tun0 2>/dev/null").code == 0
                if (!tunCheck) {
                    log("⚠ واجهة tun0 غير نشطة — شغّل تطبيق الـ VPN الخارجي أولاً ثم أعد التشغيل")
                }
                su(
                    """
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -o tun0 -j ACCEPT
                    iptables -A HBOX_FWD -i tun0 -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD
                    iptables -t nat -C POSTROUTING -o tun0 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o tun0 -j MASQUERADE
                    ip rule add iif $apIf lookup tun0 priority 10050 2>/dev/null
                    """.trimIndent()
                )
                log("✓ تم توجيه البث ($apIf) عبر VPN خارجي (tun0)")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl")
                return true
            }

            else -> {
                su(
                    """
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD
                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                    """.trimIndent()
                )
                log("✓ تم تفعيل البث المباشر من الـ LAN ($lanIf) إلى ($apIf) بدون VPN")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl")
                return true
            }
        }
    }

    fun testInternet(log: (String) -> Unit) {
        try {
            val start = System.currentTimeMillis()
            val conn = URL("http://cp.cloudflare.com/generate_204").openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            val ms = System.currentTimeMillis() - start
            conn.disconnect()
            if (code in 200..399) {
                log("🌐 فحص الإنترنت: ممتاز! متصل ويعمل (${ms}ms)")
            } else {
                log("⚠ فحص الإنترنت: استجابة غير متوقعة (HTTP $code)")
            }
        } catch (e: Exception) {
            log("❌ فحص الإنترنت: لا يوجد اتصال حالياً (${e.message})")
        }
    }

    fun runDiagnostics(ctx: Context): String {
        val root = hasRoot()
        val nativeBin = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")
        val xrayVer = if (nativeBin.exists()) {
            su("\"${nativeBin.absolutePath}\" version 2>&1 | head -n1").output.trim()
        } else {
            "غير موجود"
        }
        val info = su(
            """
            echo "Android: ${'$'}(getprop ro.build.version.release) (SDK ${'$'}(getprop ro.build.version.sdk))"
            echo "ABI: ${'$'}(getprop ro.product.cpu.abi)"
            echo "TTL الحالي: ${'$'}(cat /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null)"
            echo "واجهات الشبكة:"
            ip -4 -o addr show 2>/dev/null | awk '{print "  - " ${'$'}2 ": " ${'$'}4}'
            echo "بوابة LAN:"
            ip route show table all 2>/dev/null | grep "default via" | head -n3
            """.trimIndent()
        ).output
        return buildString {
            appendLine("=== فحص الجهاز والروت ===")
            appendLine("حالة الروت: ${if (root) "✅ متوفر (SU)" else "❌ غير متوفر"}")
            appendLine("نواة Xray: $xrayVer")
            appendLine(info)
        }.trim()
    }
}
