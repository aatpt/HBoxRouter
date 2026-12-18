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
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class ShellResult(val code: Int, val output: String)

data class LanInfo(
    val iface: String,
    val linkUp: Boolean,
    val ip: String,
    val gateway: String
)

data class ActiveSession(
    val lanIf: String,
    val lanIp: String,
    val apIf: String,
    val mode: String,
    val ttl: Int
)

object RootEngine {
    private const val XRAY_CFG = "/data/local/tmp/hbox_xray_config.json"
    private const val XRAY_LOG = "/data/local/tmp/hbox_xray.log"
    private const val XRAY_TMP_BIN = "/data/local/tmp/hbox_xray"
    private const val HOSTAPD_CFG = "/data/local/tmp/hbox_hostapd.conf"
    private const val MAGISK_BOOT_SCRIPT = "/data/adb/service.d/99_hbox_router_boot.sh"
    const val BOOT_LOG = "/data/local/tmp/hbox_boot.log"

    fun su(command: String, timeoutSec: Long = 15L): ShellResult {
        var proc: Process? = null
        return try {
            val pb = ProcessBuilder("su")
            pb.redirectErrorStream(true)
            proc = pb.start()
            val activeProc = proc

            val timedOut = AtomicBoolean(false)
            val watcher = Thread {
                try {
                    Thread.sleep(timeoutSec * 1000L)
                    timedOut.set(true)
                    try {
                        activeProc.destroy()
                    } catch (_: Exception) {
                    }
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val os = DataOutputStream(activeProc.outputStream)
            os.writeBytes(command)
            os.writeBytes("\nexit\n")
            os.flush()
            os.close()

            val sb = StringBuilder()
            val reader = BufferedReader(InputStreamReader(activeProc.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                sb.append(line).append('\n')
            }
            val code = try {
                activeProc.waitFor()
            } catch (_: Exception) {
                -1
            }
            watcher.interrupt()

            if (timedOut.get()) {
                ShellResult(-2, (sb.toString().trim() + "\n[TIMEOUT after ${timeoutSec}s]").trim())
            } else {
                ShellResult(code, sb.toString().trim())
            }
        } catch (e: Exception) {
            try { proc?.destroy() } catch (_: Exception) {}
            ShellResult(-1, "SU Error: ${e.message}")
        }
    }

    fun hasRoot(): Boolean {
        val r = su("id", 6)
        return r.code == 0 && r.output.contains("uid=0")
    }

    fun installAutoStartPersistence(ctx: Context, enable: Boolean, log: (String) -> Unit) {
        val pkg = ctx.packageName
        if (!enable) {
            su("rm -f $MAGISK_BOOT_SCRIPT 2>/dev/null", 6)
            return
        }
        val script = """
            dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1
            cmd appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1
            cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg START_FOREGROUND allow >/dev/null 2>&1
            cmd appops set $pkg AUTO_START allow >/dev/null 2>&1
            pm set-app-standby-bucket $pkg active >/dev/null 2>&1

            if [ -d /data/adb/service.d ]; then
                cat << 'BOOTSCRIPT' > $MAGISK_BOOT_SCRIPT
#!/system/bin/sh
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 10
am start-foreground-service -n $pkg/.RouterService -a com.hbox.router.BOOT_START >/dev/null 2>&1 || \
am startservice -n $pkg/.RouterService -a com.hbox.router.BOOT_START >/dev/null 2>&1 || \
am start -n $pkg/.MainActivity --ez autostart true >/dev/null 2>&1
BOOTSCRIPT
                chmod 755 $MAGISK_BOOT_SCRIPT
                echo "MAGISK_HOOK=OK"
            else
                echo "MAGISK_HOOK=NO"
            fi
        """.trimIndent()

        val r = su(script, 10)
        if (r.output.contains("MAGISK_HOOK=OK")) {
            log("✓ تم تفعيل التشغيل الذاتي (صلاحيات النظام + Magisk boot)")
        } else {
            log("✓ تم تفعيل التشغيل الذاتي وصلاحيات الخلفية بدون شاشة")
        }
    }

    fun isXrayAlive(): Boolean {
        val r = su("ps -A 2>/dev/null | grep -E 'libxray|hbox_xray' | grep -v grep; ps 2>/dev/null | grep -E 'libxray|hbox_xray' | grep -v grep", 5)
        return r.output.isNotBlank()
    }

    fun isHotspotAlive(apIf: String): Boolean {
        val r = su(
            """
            if [ -d "/sys/class/net/$apIf" ]; then
                IP=${'$'}(ip -4 addr show dev "$apIf" 2>/dev/null | awk '/inet / {print ${'$'}2}' | head -n1)
                if [ -n "${'$'}IP" ]; then
                    echo "AP_UP=${'$'}IP"
                fi
            fi
            """.trimIndent(),
            5
        )
        return r.output.contains("AP_UP=")
    }

    fun getCurrentTtl(): Int {
        val r = su("cat /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null", 4)
        return r.output.trim().toIntOrNull() ?: 64
    }

    fun applyTtl(ttl: Int, log: ((String) -> Unit)? = null): Boolean {
        val safeTtl = ttl.coerceIn(1, 255)
        val r = su(
            """
            sysctl -w net.ipv4.ip_default_ttl=$safeTtl >/dev/null 2>&1 || echo $safeTtl > /proc/sys/net/ipv4/ip_default_ttl
            echo $safeTtl > /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null
            if iptables -t mangle -C POSTROUTING -j TTL --ttl-set $safeTtl 2>/dev/null; then
                echo "XT_TTL=OK"
            else
                iptables -t mangle -A POSTROUTING -j TTL --ttl-set $safeTtl 2>/dev/null && echo "XT_TTL=OK" || echo "XT_TTL=NO"
            fi
            """.trimIndent(),
            8
        )
        log?.invoke("✓ TTL النظام ثبت على $safeTtl")
        if (r.output.contains("XT_TTL=OK")) {
            log?.invoke("✓ وحدة xt_TTL مفعلة على مستوى النواة")
        }
        return true
    }

    fun detectAndPrepareLan(autoActivate: Boolean, quiet: Boolean = false, log: (String) -> Unit): LanInfo {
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
                ip link set "${'$'}LAN_IF" up >/dev/null 2>&1
                CARRIER=${'$'}(cat "/sys/class/net/${'$'}LAN_IF/carrier" 2>/dev/null || echo "0")
                IP=${'$'}(ip -4 addr show dev "${'$'}LAN_IF" 2>/dev/null | awk '/inet / {print ${'$'}2}' | cut -d/ -f1 | head -n1)
                if [ -z "${'$'}IP" ] && [ "${'$'}CARRIER" = "1" ] && [ "$autoFlag" = "1" ]; then
                    if command -v udhcpc >/dev/null 2>&1; then
                        udhcpc -i "${'$'}LAN_IF" -n -q -t 3 -T 2 </dev/null >/dev/null 2>&1
                    elif command -v dhcpcd >/dev/null 2>&1; then
                        dhcpcd -1 -t 4 "${'$'}LAN_IF" </dev/null >/dev/null 2>&1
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
                        ip route replace default via "${'$'}GW" dev "${'$'}LAN_IF" onlink >/dev/null 2>&1
                    fi
                fi
                echo "CARRIER=${'$'}CARRIER"
                echo "IP=${'$'}IP"
                echo "GW=${'$'}GW"
            fi
        """.trimIndent()

        val res = su(detectScript, 12)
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

        if (!quiet) {
            if (ip.isNotEmpty()) {
                log("✓ منفذ الـ LAN متصل ($iface) | IP: $ip | GW: ${gw.ifBlank { "تلقائي" }}")
            } else if (carrier) {
                log("⏳ كيبل الـ LAN موصل ($iface) وبانتظار سحب IP من الراوتر...")
            } else {
                log("⏳ بانتظار اتصال كيبل الـ LAN ($iface)...")
            }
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
            val pingRes = su("ping -c 1 -W 2 $host 2>/dev/null | head -n1", 5)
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
            val testDirect = su("\"${nativeBin.absolutePath}\" version 2>&1 | head -n1", 6)
            if (testDirect.code == 0 && testDirect.output.contains("Xray", ignoreCase = true)) {
                return nativeBin.absolutePath
            }
            su("cp \"${nativeBin.absolutePath}\" $XRAY_TMP_BIN && chmod 755 $XRAY_TMP_BIN", 8)
            val testTmp = su("$XRAY_TMP_BIN version 2>&1 | head -n1", 6)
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
            """.trimIndent(),
            6
        )

        su("cmd wifi stop-softap >/dev/null 2>&1", 6)
        Thread.sleep(600)

        var softApSuccess = false
        for (retry in 1..3) {
            val cmdRes = su("cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" 2>&1", 10)
            if (cmdRes.code == 0 && !cmdRes.output.contains("Unknown", ignoreCase = true) && !cmdRes.output.contains("Exception", ignoreCase = true)) {
                log("✓ تم تشغيل نقطة الاتصال ($safeSsid) عبر النظام")
                softApSuccess = true
                break
            }
            Thread.sleep(1500)
        }

        var apIf = ""
        if (softApSuccess) {
            for (attempt in 1..8) {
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
                    """.trimIndent(),
                    5
                ).output.trim()
                if (check.isNotEmpty()) {
                    apIf = check.lines().first().trim()
                    break
                }
                Thread.sleep(500)
            }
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
                svc wifi disable >/dev/null 2>&1
                sleep 1
                cat << 'EOF' > $HOSTAPD_CFG
$hostapdConf
EOF
                ip link set wlan0 up >/dev/null 2>&1
                ip addr flush dev wlan0 >/dev/null 2>&1
                ip addr add 192.168.43.1/24 dev wlan0 >/dev/null 2>&1
                killall hostapd >/dev/null 2>&1
                nohup hostapd -B $HOSTAPD_CFG </dev/null >/dev/null 2>&1 &
                if command -v dnsmasq >/dev/null 2>&1; then
                    killall dnsmasq >/dev/null 2>&1
                    nohup dnsmasq --interface=wlan0 --bind-interfaces --dhcp-range=192.168.43.10,192.168.43.200,12h --dhcp-option=3,192.168.43.1 --dhcp-option=6,192.168.43.1 </dev/null >/dev/null 2>&1 &
                fi
                """.trimIndent(),
                10
            )
            Thread.sleep(1000)
        }

        log("✓ واجهة بث الواي فاي النشطة: $apIf")
        return apIf
    }

    fun clearFirewallRules() {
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
            """.trimIndent(),
            10
        )
    }

    fun stopRouter(log: (String) -> Unit) {
        clearFirewallRules()
        su(
            """
            pkill -f hbox_xray_config.json >/dev/null 2>&1
            killall libxray.so hbox_xray >/dev/null 2>&1
            cmd wifi stop-softap >/dev/null 2>&1
            killall hostapd dnsmasq >/dev/null 2>&1
            """.trimIndent(),
            10
        )
        log("⏹ تم إيقاف الراوتر ونواة VLESS وتنظيف قواعد التوجيه")
    }

    fun startRouter(ctx: Context, log: (String) -> Unit): ActiveSession? {
        if (!hasRoot()) {
            log("❌ صلاحية الروت (SU) غير متوفرة حالياً!")
            return null
        }

        clearFirewallRules()
        su("pkill -f hbox_xray_config.json >/dev/null 2>&1; killall libxray.so hbox_xray >/dev/null 2>&1", 6)

        val ttl = Prefs.getTtl(ctx)
        val ssid = Prefs.getSsid(ctx)
        val pass = Prefs.getPassword(ctx)
        val mode = Prefs.getVpnMode(ctx)
        val autoLan = Prefs.getAutoLan(ctx)

        installAutoStartPersistence(ctx, Prefs.getAutoBoot(ctx), log)

        // 1. Apply TTL
        applyTtl(ttl, log)

        // 2. Check & prepare LAN (eth0)
        val lan = detectAndPrepareLan(autoLan, quiet = false, log = log)
        if (lan.ip.isBlank()) {
            log("⏳ الـ LAN لم يسحب IP بعد — سيعيد المراقب المحاولة تلقائياً بمجرد جهوزية الراوتر")
            return null
        }
        val lanIf = lan.iface

        // 3. Start Hotspot (HBox-WiFi)
        val apIf = startHotspot(ssid, pass, log)

        // 4. Configure mode
        when (mode) {
            "vless" -> {
                val vlessUri = Prefs.getVlessUri(ctx)
                if (vlessUri.isBlank()) {
                    log("❌ لا يوجد رابط VLESS! أضف رابطاً أو استورد ملف .hbox")
                    return null
                }

                val parsed = try {
                    VlessParser.parse(vlessUri)
                } catch (e: Exception) {
                    log("❌ خطأ في صيغة رابط VLESS: ${e.message}")
                    return null
                }

                val xrayBin = prepareXrayBinary(ctx)
                if (xrayBin == null) {
                    log("❌ نواة Xray غير موجودة أو غير متوافقة (${Build.SUPPORTED_ABIS.joinToString()})")
                    return null
                }

                val verOut = su("\"$xrayBin\" version 2>&1 | head -n1", 5).output.trim()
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
                    nohup "$xrayBin" run -c $XRAY_CFG </dev/null > $XRAY_LOG 2>&1 &
                    """.trimIndent(),
                    8
                )

                Thread.sleep(1400)
                val xrayLogContent = su("cat $XRAY_LOG 2>/dev/null", 5).output.trim()

                if (!isXrayAlive() || xrayLogContent.contains("Failed to start", ignoreCase = true)) {
                    log("❌ تعذر تشغيل نواة VLESS:")
                    if (xrayLogContent.isNotEmpty()) {
                        log(xrayLogContent)
                    }
                    return null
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

                    # Hotspot clients (PREROUTING on apIf) - redirects ALL client DNS & TCP into Xray
                    iptables -t nat -N HBOX_PRE 2>/dev/null || iptables -t nat -F HBOX_PRE
                    iptables -t nat -A HBOX_PRE -p udp --dport 53 -j REDIRECT --to-ports 1053
                    iptables -t nat -A HBOX_PRE -p tcp --dport 53 -j REDIRECT --to-ports 1053
                    for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4; do
                        iptables -t nat -A HBOX_PRE -d ${'$'}net -j RETURN
                    done
                    $bypassServerLines
                    iptables -t nat -A HBOX_PRE -p tcp -j REDIRECT --to-ports 12345
                    iptables -t nat -I PREROUTING 1 -i $apIf -j HBOX_PRE

                    # TV Box local apps (OUTPUT) - ONLY when server IP is resolved & bypassed (no mark=255 needed!)
                    if [ "$hasResolvedIp" = "1" ]; then
                        iptables -t nat -N HBOX_OUT 2>/dev/null || iptables -t nat -F HBOX_OUT
                        iptables -t nat -A HBOX_OUT -d 127.0.0.0/8 -j RETURN
                        $bypassServerLines
                        iptables -t nat -A HBOX_OUT -p udp --dport 53 -j REDIRECT --to-ports 1053
                        iptables -t nat -A HBOX_OUT -p tcp --dport 53 -j REDIRECT --to-ports 1053
                        for net in 0.0.0.0/8 10.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4; do
                            iptables -t nat -A HBOX_OUT -d ${'$'}net -j RETURN
                        done
                        iptables -t nat -A HBOX_OUT -p tcp -j REDIRECT --to-ports 12345
                        iptables -t nat -I OUTPUT 1 -j HBOX_OUT
                    fi

                    # Drop QUIC (UDP 443) so clients immediately use TCP over VLESS
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -p udp --dport 443 -j DROP
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD

                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                """.trimIndent()

                su(fwScript, 12)
                log("✓ تم تفعيل التوجيه الشفاف (TCP→12345 | DNS→1053) بين $lanIf و $apIf")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl | LAN: $lanIf (${lan.ip})")
                return ActiveSession(lanIf, lan.ip, apIf, mode, ttl)
            }

            "tun0" -> {
                val tunCheck = su("ip link show tun0 2>/dev/null", 5).code == 0
                if (!tunCheck) {
                    log("⚠ واجهة tun0 غير نشطة — شغّل تطبيق الـ VPN الخارجي أولاً")
                }
                su(
                    """
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -o tun0 -j ACCEPT
                    iptables -A HBOX_FWD -i tun0 -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD
                    iptables -t nat -C POSTROUTING -o tun0 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o tun0 -j MASQUERADE
                    ip rule add iif $apIf lookup tun0 priority 10050 2>/dev/null
                    """.trimIndent(),
                    8
                )
                log("✓ تم توجيه البث ($apIf) عبر VPN خارجي (tun0)")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl")
                return ActiveSession(lanIf, lan.ip, apIf, mode, ttl)
            }

            else -> {
                su(
                    """
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD
                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                    """.trimIndent(),
                    8
                )
                log("✓ تم تفعيل البث المباشر من الـ LAN ($lanIf) إلى ($apIf) بدون VPN")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl")
                return ActiveSession(lanIf, lan.ip, apIf, mode, ttl)
            }
        }
    }

    fun testInternet(ctx: Context, log: (String) -> Unit) {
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
                log("🌐 فحص الإنترنت: ممتاز! متصل ويعمل عبر VLESS (${ms}ms)")
                return
            } else {
                log("⚠ فحص الإنترنت: استجابة غير متوقعة (HTTP $code)")
            }
        } catch (e: Exception) {
            log("❌ فحص الإنترنت: فشل الاتصال (${e.message})")
        }

        // Deep diagnostic when internet test fails: check direct TCP to VLESS server + last Xray log lines
        try {
            val parsed = VlessParser.parse(Prefs.getVlessUri(ctx))
            val s = Socket()
            val t0 = System.currentTimeMillis()
            s.connect(InetSocketAddress(parsed.address, parsed.port), 4000)
            val ms = System.currentTimeMillis() - t0
            s.close()
            log("ℹ اتصال TCP المباشر بالسيرفر (${parsed.address}:${parsed.port}): ناجح (${ms}ms)")
        } catch (e: Exception) {
            log("❌ اتصال TCP المباشر بالسيرفر فشل: ${e.message}")
        }

        val xrayTail = su("tail -n 6 $XRAY_LOG 2>/dev/null", 5).output.trim()
        if (xrayTail.isNotEmpty()) {
            log("📋 آخر سجل نواة Xray:\n$xrayTail")
        }
    }

    fun runDiagnostics(ctx: Context): String {
        val root = hasRoot()
        val nativeBin = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")
        val xrayVer = if (nativeBin.exists()) {
            su("\"${nativeBin.absolutePath}\" version 2>&1 | head -n1", 5).output.trim()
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
            echo "سجل Xray:"
            tail -n 5 $XRAY_LOG 2>/dev/null
            """.trimIndent(),
            8
        ).output
        return buildString {
            appendLine("=== فحص الجهاز والروت ===")
            appendLine("حالة الروت: ${if (root) "✅ متوفر (SU)" else "❌ غير متوفر"}")
            appendLine("نواة Xray: $xrayVer")
            appendLine("حالة الخدمة بالذاكرة: ${RouterService.currentState}")
            appendLine(info)
        }.trim()
    }
}
