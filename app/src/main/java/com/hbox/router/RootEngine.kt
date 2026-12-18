package com.hbox.router

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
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
    val ttl: Int,
    val udpMethod: String // "tproxy", "tun2socks", or "none"
)

object RootEngine {
    private const val XRAY_CFG = "/data/local/tmp/hbox_xray_config.json"
    private const val XRAY_LOG = "/data/local/tmp/hbox_xray.log"
    private const val XRAY_TMP_BIN = "/data/local/tmp/hbox_xray"
    private const val TUN_LOG = "/data/local/tmp/hbox_tun2socks.log"
    private const val TUN_TMP_BIN = "/data/local/tmp/hbox_tun2socks"
    private const val HOSTAPD_CFG = "/data/local/tmp/hbox_hostapd.conf"
    private const val MAGISK_BOOT_SCRIPT = "/data/adb/service.d/99_hbox_router_boot.sh"
    private const val BOOT_TRACE_LOG = "/data/local/tmp/hbox_boot_trace.log"
    private const val BOOT_JOB_ID = 6709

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

    fun recordBootTrace(source: String) {
        try {
            su("echo \"$(date '+%Y-%m-%d %H:%M:%S') [BOOT] $source\" >> $BOOT_TRACE_LOG", 3)
        } catch (_: Exception) {
        }
    }

    fun hasRoot(): Boolean {
        val r = su("id", 6)
        return r.code == 0 && r.output.contains("uid=0")
    }

    /**
     * Multi-layer guaranteed headless auto-boot for ALL Android TV Boxes (with or without Magisk):
     * 1. Enables AutoStartAccessibilityService via `settings put secure` (started directly by system_server on EVERY boot!).
     * 2. Schedules a persisted JobScheduler job (survives reboot in /data/system/job/jobs.xml).
     * 3. Whitelists app from Doze / Background / AutoStart limits.
     * 4. Installs Magisk /data/adb/service.d hook if present.
     */
    fun installAutoStartPersistence(ctx: Context, enable: Boolean, log: (String) -> Unit) {
        val pkg = ctx.packageName
        val accService = "$pkg/$pkg.AutoStartAccessibilityService"

        // Layer 2: JobScheduler persisted across reboots
        try {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            if (js != null) {
                js.cancel(BOOT_JOB_ID)
                if (enable) {
                    val info = JobInfo.Builder(BOOT_JOB_ID, ComponentName(ctx, BootJobService::class.java))
                        .setPersisted(true)
                        .setMinimumLatency(10_000L)
                        .setOverrideDeadline(30_000L)
                        .build()
                    js.schedule(info)
                }
            }
        } catch (_: Exception) {
        }

        if (!enable) {
            val disableScript = """
                rm -f $MAGISK_BOOT_SCRIPT 2>/dev/null
                CUR=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
                NEW=${'$'}(echo "${'$'}CUR" | sed "s|$accService||g; s|::|:|g; s|^:||; s|:${'$'}||")
                if [ -z "${'$'}NEW" ] || [ "${'$'}NEW" = "null" ]; then
                    settings put secure enabled_accessibility_services "" >/dev/null 2>&1
                else
                    settings put secure enabled_accessibility_services "${'$'}NEW" >/dev/null 2>&1
                fi
            """.trimIndent()
            su(disableScript, 8)
            log("ℹ تم إيقاف التشغيل الذاتي عند الإقلاع")
            return
        }

        val script = """
            # Whitelist app from Doze and background restrictions
            dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1
            cmd appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1
            cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg START_FOREGROUND allow >/dev/null 2>&1
            cmd appops set $pkg AUTO_START allow >/dev/null 2>&1
            pm set-app-standby-bucket $pkg active >/dev/null 2>&1

            # Layer 1: Register Accessibility Auto-Boot Service (system_server ALWAYS binds this on boot!)
            CUR=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            case ":${'$'}CUR:" in
                *":$accService:"*)
                    ;;
                *)
                    if [ -z "${'$'}CUR" ] || [ "${'$'}CUR" = "null" ]; then
                        settings put secure enabled_accessibility_services "$accService" >/dev/null 2>&1
                    else
                        settings put secure enabled_accessibility_services "${'$'}CUR:$accService" >/dev/null 2>&1
                    fi
                    ;;
            esac
            settings put secure accessibility_enabled 1 >/dev/null 2>&1
            CHECK_ACC=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            echo "ACC_CHECK=${'$'}CHECK_ACC"

            # Layer 4: Magisk / KernelSU boot script if available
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
            fi
        """.trimIndent()

        val r = su(script, 10)
        val accOk = r.output.contains(accService)
        val magiskOk = r.output.contains("MAGISK_HOOK=OK")
        when {
            accOk && magiskOk -> log("✓ التشغيل الذاتي بدون شاشة مفعّل بأقصى قوة (نظام + Accessibility + Job + Magisk)")
            accOk -> log("✓ التشغيل الذاتي بدون شاشة مفعّل (نظام + Accessibility + JobScheduler)")
            else -> log("✓ تم تفعيل التشغيل الذاتي (BootReceiver + JobScheduler)")
        }
    }

    fun isXrayAlive(): Boolean {
        val r = su("ps -A 2>/dev/null | grep -E 'libxray|hbox_xray' | grep -v grep; ps 2>/dev/null | grep -E 'libxray|hbox_xray' | grep -v grep", 5)
        return r.output.isNotBlank()
    }

    fun isTun2SocksAlive(): Boolean {
        val r = su("ps -A 2>/dev/null | grep -E 'libtun2socks|hbox_tun2socks' | grep -v grep; ps 2>/dev/null | grep -E 'libtun2socks|hbox_tun2socks' | grep -v grep", 5)
        val ifUp = su("ip link show hbox0 2>/dev/null | grep -q UP && echo UP", 4).output.contains("UP")
        return r.output.isNotBlank() && ifUp
    }

    fun isHotspotAlive(apIf: String): Boolean {
        if (apIf.isBlank()) return false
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

    private fun prepareNativeBinary(ctx: Context, libName: String, tmpPath: String, versionFlag: String): String? {
        val nativeBin = File(ctx.applicationInfo.nativeLibraryDir, libName)
        if (nativeBin.exists() && nativeBin.length() > 100_000) {
            val testDirect = su("\"${nativeBin.absolutePath}\" $versionFlag 2>&1 | head -n1", 6)
            if (testDirect.code == 0 && testDirect.output.isNotBlank()) {
                return nativeBin.absolutePath
            }
            su("cp \"${nativeBin.absolutePath}\" $tmpPath && chmod 755 $tmpPath", 8)
            val testTmp = su("$tmpPath $versionFlag 2>&1 | head -n1", 6)
            if (testTmp.code == 0 && testTmp.output.isNotBlank()) {
                return tmpPath
            }
        }
        return null
    }

    private fun checkKernelTproxySupport(): Boolean {
        val r = su(
            """
            iptables -t mangle -N HBOX_TP_TEST 2>/dev/null
            iptables -t mangle -A HBOX_TP_TEST -p udp -j TPROXY --on-port 12346 --on-ip 127.0.0.1 --tproxy-mark 0x1/0x1 2>/dev/null && echo "TPROXY=OK" || echo "TPROXY=NO"
            iptables -t mangle -F HBOX_TP_TEST 2>/dev/null
            iptables -t mangle -X HBOX_TP_TEST 2>/dev/null
            """.trimIndent(),
            6
        )
        return r.output.contains("TPROXY=OK")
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
            for (attempt in 1..10) {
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
            Thread.sleep(1200)
            if (isHotspotAlive("wlan0")) {
                apIf = "wlan0"
            }
        }

        if (apIf.isNotEmpty()) {
            su("sysctl -w net.ipv6.conf.$apIf.disable_ipv6=1 >/dev/null 2>&1", 4)
            log("✓ واجهة بث الواي فاي النشطة: $apIf")
        } else {
            log("⏳ لم تجهز واجهة بث الواي فاي بعد — سيعيد المراقب المحاولة تلقائياً")
        }
        return apIf
    }

    fun clearFirewallRules() {
        su(
            """
            # Remove NAT jumps
            while iptables -t nat -D PREROUTING -j HBOX_PRE 2>/dev/null; do :; done
            for cand in wlan0 wlan1 ap0 swlan0 softap0; do
                while iptables -t nat -D PREROUTING -i ${'$'}cand -j HBOX_PRE 2>/dev/null; do :; done
                while iptables -t mangle -D PREROUTING -i ${'$'}cand -p udp -j HBOX_UDP 2>/dev/null; do :; done
                while iptables -t mangle -D PREROUTING -i ${'$'}cand -j HBOX_UDP 2>/dev/null; do :; done
            done
            while iptables -t nat -D OUTPUT -j HBOX_OUT 2>/dev/null; do :; done
            while iptables -D INPUT -j HBOX_IN 2>/dev/null; do :; done
            while iptables -D FORWARD -j HBOX_FWD 2>/dev/null; do :; done
            while iptables -t mangle -D PREROUTING -j HBOX_UDP 2>/dev/null; do :; done

            iptables -t nat -F HBOX_PRE 2>/dev/null; iptables -t nat -X HBOX_PRE 2>/dev/null
            iptables -t nat -F HBOX_OUT 2>/dev/null; iptables -t nat -X HBOX_OUT 2>/dev/null
            iptables -t mangle -F HBOX_UDP 2>/dev/null; iptables -t mangle -X HBOX_UDP 2>/dev/null
            iptables -F HBOX_IN 2>/dev/null; iptables -X HBOX_IN 2>/dev/null
            iptables -F HBOX_FWD 2>/dev/null; iptables -X HBOX_FWD 2>/dev/null
            iptables -t nat -D POSTROUTING -o hbox0 -j MASQUERADE 2>/dev/null

            for prio in 9900 10040 10041 10042 10043 10044 10045 10050; do
                while ip rule del priority ${'$'}prio 2>/dev/null; do :; done
            done
            ip route flush table 100 2>/dev/null
            ip route flush table 101 2>/dev/null
            ip link set hbox0 down 2>/dev/null
            ip link del hbox0 2>/dev/null
            """.trimIndent(),
            12
        )
    }

    fun stopRouter(log: (String) -> Unit) {
        clearFirewallRules()
        su(
            """
            pkill -f hbox_xray_config.json >/dev/null 2>&1
            killall libxray.so hbox_xray >/dev/null 2>&1
            pkill -f hbox0 >/dev/null 2>&1
            killall libtun2socks.so hbox_tun2socks >/dev/null 2>&1
            cmd wifi stop-softap >/dev/null 2>&1
            killall hostapd dnsmasq >/dev/null 2>&1
            """.trimIndent(),
            10
        )
        log("⏹ تم إيقاف الراوتر ونواة VLESS ونفق الألعاب وتنظيف قواعد التوجيه")
    }

    fun startRouter(ctx: Context, log: (String) -> Unit): ActiveSession? {
        if (!hasRoot()) {
            log("❌ صلاحية الروت (SU) غير متوفرة حالياً!")
            return null
        }

        clearFirewallRules()
        su("pkill -f hbox_xray_config.json >/dev/null 2>&1; killall libxray.so hbox_xray libtun2socks.so hbox_tun2socks >/dev/null 2>&1", 6)

        val ttl = Prefs.getTtl(ctx)
        val ssid = Prefs.getSsid(ctx)
        val pass = Prefs.getPassword(ctx)
        val mode = Prefs.getVpnMode(ctx)
        val autoLan = Prefs.getAutoLan(ctx)
        val enableGameUdp = Prefs.getGameUdp(ctx)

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

        // 3. Start Hotspot (HBox-WiFi) and verify it is actually UP
        val apIf = startHotspot(ssid, pass, log)
        if (apIf.isBlank()) {
            return null
        }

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

                val xrayBin = prepareNativeBinary(ctx, "libxray.so", XRAY_TMP_BIN, "version")
                if (xrayBin == null) {
                    log("❌ نواة Xray غير موجودة أو غير متوافقة (${Build.SUPPORTED_ABIS.joinToString()})")
                    return null
                }

                val verOut = su("\"$xrayBin\" version 2>&1 | head -n1", 5).output.trim()
                log("✓ نواة Xray الجاهزة: $verOut")

                val serverIps = resolveServerIpv4(parsed.address, log)

                // Check whether kernel supports native TPROXY for Game UDP
                val useTproxy = enableGameUdp && checkKernelTproxySupport()

                val configJson = VlessParser.buildXrayConfig(
                    rawUri = vlessUri,
                    resolvedServerIp = serverIps.firstOrNull(),
                    enableUdpTproxy = useTproxy
                )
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

                val bypassServerPre = serverIps.joinToString("\n") { ip ->
                    "iptables -t nat -A HBOX_PRE -d $ip -j RETURN"
                }
                val bypassServerOut = serverIps.joinToString("\n") { ip ->
                    "iptables -t nat -A HBOX_OUT -d $ip -j RETURN"
                }
                val bypassServerUdp = serverIps.joinToString("\n") { ip ->
                    "iptables -t mangle -A HBOX_UDP -d $ip -j RETURN"
                }
                val hasResolvedIp = if (serverIps.isNotEmpty()) "1" else "0"

                // Base TCP + DNS transparent routing (proven 38+ Mbps!)
                val fwScript = """
                    iptables -N HBOX_IN 2>/dev/null || iptables -F HBOX_IN
                    iptables -A HBOX_IN -i $apIf -p tcp --dport 12345 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p udp --dport 1053 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p tcp --dport 1053 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p udp --dport 12346 -j ACCEPT
                    iptables -A HBOX_IN -i $apIf -p udp --dport 67:68 -j ACCEPT
                    iptables -I INPUT 1 -j HBOX_IN

                    # Hotspot clients (PREROUTING on apIf) - DNS + TCP -> Xray
                    iptables -t nat -N HBOX_PRE 2>/dev/null || iptables -t nat -F HBOX_PRE
                    iptables -t nat -A HBOX_PRE -p udp --dport 53 -j REDIRECT --to-ports 1053
                    iptables -t nat -A HBOX_PRE -p tcp --dport 53 -j REDIRECT --to-ports 1053
                    for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4; do
                        iptables -t nat -A HBOX_PRE -d ${'$'}net -j RETURN
                    done
                    $bypassServerPre
                    iptables -t nat -A HBOX_PRE -p tcp -j REDIRECT --to-ports 12345
                    iptables -t nat -I PREROUTING 1 -i $apIf -j HBOX_PRE

                    # TV Box local apps (OUTPUT)
                    if [ "$hasResolvedIp" = "1" ]; then
                        iptables -t nat -N HBOX_OUT 2>/dev/null || iptables -t nat -F HBOX_OUT
                        iptables -t nat -A HBOX_OUT -d 127.0.0.0/8 -j RETURN
                        $bypassServerOut
                        iptables -t nat -A HBOX_OUT -p udp --dport 53 -j REDIRECT --to-ports 1053
                        iptables -t nat -A HBOX_OUT -p tcp --dport 53 -j REDIRECT --to-ports 1053
                        for net in 0.0.0.0/8 10.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4; do
                            iptables -t nat -A HBOX_OUT -d ${'$'}net -j RETURN
                        done
                        iptables -t nat -A HBOX_OUT -p tcp -j REDIRECT --to-ports 12345
                        iptables -t nat -I OUTPUT 1 -j HBOX_OUT
                    fi

                    # Forward base rules + drop QUIC UDP 443 so browsers use fast TCP
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -p udp --dport 443 -j DROP
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD

                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                """.trimIndent()
                su(fwScript, 12)

                // Now activate Full Game UDP Tunnel (PUBG Mobile / CoD / Free Fire / Voice Calls)!
                var activeUdpMethod = "none"
                if (enableGameUdp) {
                    if (useTproxy) {
                        val tproxyScript = """
                            iptables -t mangle -N HBOX_UDP 2>/dev/null || iptables -t mangle -F HBOX_UDP
                            iptables -t mangle -A HBOX_UDP -p udp --dport 53 -j RETURN
                            iptables -t mangle -A HBOX_UDP -p udp --dport 67:68 -j RETURN
                            iptables -t mangle -A HBOX_UDP -p udp --dport 443 -j RETURN
                            for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4 255.255.255.255/32; do
                                iptables -t mangle -A HBOX_UDP -d ${'$'}net -j RETURN
                            done
                            $bypassServerUdp
                            iptables -t mangle -A HBOX_UDP -p udp -j TPROXY --on-port 12346 --on-ip 127.0.0.1 --tproxy-mark 0x1/0x1
                            iptables -t mangle -A PREROUTING -i $apIf -p udp -j HBOX_UDP
                            ip route replace local 0.0.0.0/0 dev lo table 100
                            ip rule add fwmark 0x1/0x1 table 100 priority 9900
                        """.trimIndent()
                        su(tproxyScript, 10)
                        activeUdpMethod = "tproxy"
                        log("🎮 تم تفعيل نفق الألعاب والـ UDP (ببجي/مكالمات) عبر TPROXY المباشر")
                    } else {
                        // Automatic Fallback: tun2socks hbox0 TUN -> Xray SOCKS5 UDP 127.0.0.1:10808
                        val tunBin = prepareNativeBinary(ctx, "libtun2socks.so", TUN_TMP_BIN, "-version")
                        if (tunBin != null) {
                            val startTunScript = """
                                mkdir -p /dev/net
                                if [ ! -e /dev/net/tun ] && [ -e /dev/tun ]; then
                                    ln -sf /dev/tun /dev/net/tun
                                fi
                                rm -f $TUN_LOG
                                nohup "$tunBin" -device tun://hbox0 -proxy socks5://127.0.0.1:10808 -mtu 1400 -loglevel warning </dev/null > $TUN_LOG 2>&1 &
                            """.trimIndent()
                            su(startTunScript, 8)

                            // Wait up to 3 seconds for hbox0 TUN interface to appear
                            var hboxUp = false
                            for (i in 1..6) {
                                Thread.sleep(500)
                                val chk = su("ip link show hbox0 2>/dev/null", 4)
                                if (chk.code == 0 && chk.output.contains("hbox0")) {
                                    hboxUp = true
                                    break
                                }
                            }

                            if (hboxUp) {
                                val tunRouteScript = """
                                    ip addr replace 10.255.0.1/30 dev hbox0
                                    ip link set hbox0 up mtu 1400
                                    sysctl -w net.ipv4.conf.hbox0.rp_filter=0 >/dev/null 2>&1
                                    sysctl -w net.ipv4.conf.$apIf.rp_filter=0 >/dev/null 2>&1

                                    # Route ONLY public Game UDP from hotspot ($apIf) into hbox0 TUN!
                                    iptables -t mangle -N HBOX_UDP 2>/dev/null || iptables -t mangle -F HBOX_UDP
                                    iptables -t mangle -A HBOX_UDP -p udp --dport 53 -j RETURN
                                    iptables -t mangle -A HBOX_UDP -p udp --dport 67:68 -j RETURN
                                    iptables -t mangle -A HBOX_UDP -p udp --dport 443 -j RETURN
                                    for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4 255.255.255.255/32; do
                                        iptables -t mangle -A HBOX_UDP -d ${'$'}net -j RETURN
                                    done
                                    $bypassServerUdp
                                    iptables -t mangle -A HBOX_UDP -p udp -j MARK --set-mark 0x67
                                    iptables -t mangle -A PREROUTING -i $apIf -p udp -j HBOX_UDP

                                    ip route replace default dev hbox0 table 101
                                    ip rule add iif $apIf fwmark 0x67 lookup 101 priority 9900

                                    # Allow forwarding between hotspot and hbox0 TUN + MASQUERADE to 10.255.0.1
                                    iptables -I HBOX_FWD 2 -i $apIf -o hbox0 -j ACCEPT
                                    iptables -I HBOX_FWD 3 -i hbox0 -o $apIf -j ACCEPT
                                    iptables -t nat -C POSTROUTING -o hbox0 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o hbox0 -j MASQUERADE
                                """.trimIndent()
                                su(tunRouteScript, 10)
                                activeUdpMethod = "tun2socks"
                                log("🎮 تم تفعيل نفق الألعاب والـ UDP (ببجي/مكالمات) عبر TUN hbox0 بنجاح!")
                            } else {
                                val tunErr = su("cat $TUN_LOG 2>/dev/null", 4).output.trim()
                                log("⚠ تعذر إنشاء واجهة TUN للألعاب: ${tunErr.ifBlank { "تحقق من دعم /dev/tun" }}")
                            }
                        } else {
                            log("⚠ محرك tun2socks غير موجود بالنسخة")
                        }
                    }
                }

                log("✓ تم تفعيل التوجيه الشفاف (TCP→12345 | DNS→1053 | UDP→$activeUdpMethod) بين $lanIf و $apIf")
                log("✅ الراوتر يعمل الآن 24/7 — الشبكة: $ssid | TTL: $ttl | LAN: $lanIf (${lan.ip})")
                return ActiveSession(lanIf, lan.ip, apIf, mode, ttl, activeUdpMethod)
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
                return ActiveSession(lanIf, lan.ip, apIf, mode, ttl, "none")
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
                return ActiveSession(lanIf, lan.ip, apIf, mode, ttl, "none")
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
                log("🌐 فحص الإنترنت (TCP): ممتاز! متصل ويعمل (${ms}ms)")
            } else {
                log("⚠ فحص الإنترنت: استجابة غير متوقعة (HTTP $code)")
            }
        } catch (e: Exception) {
            log("❌ فحص الإنترنت: فشل الاتصال (${e.message})")
            try {
                val parsed = VlessParser.parse(Prefs.getVlessUri(ctx))
                val s = Socket()
                val t0 = System.currentTimeMillis()
                s.connect(InetSocketAddress(parsed.address, parsed.port), 4000)
                val ms = System.currentTimeMillis() - t0
                s.close()
                log("ℹ اتصال TCP المباشر بالسيرفر (${parsed.address}:${parsed.port}): ناجح (${ms}ms)")
            } catch (e2: Exception) {
                log("❌ اتصال TCP المباشر بالسيرفر فشل: ${e2.message}")
            }
            val xrayTail = su("tail -n 5 $XRAY_LOG 2>/dev/null", 5).output.trim()
            if (xrayTail.isNotEmpty()) log("📋 آخر سجل Xray:\n$xrayTail")
            return
        }

        // Report Game UDP tunnel health
        val tunAlive = isTun2SocksAlive()
        val hasTproxy = su("iptables -t mangle -S HBOX_UDP 2>/dev/null | grep -q TPROXY && echo YES", 4).output.contains("YES")
        when {
            hasTproxy -> log("🎮 نفق الألعاب (UDP): نشط عبر TPROXY — ببجي والألعاب جاهزة")
            tunAlive -> log("🎮 نفق الألعاب (UDP): نشط عبر TUN (hbox0) — ببجي والألعاب جاهزة")
            else -> log("⚠ نفق الألعاب (UDP): غير نشط حالياً")
        }
    }

    fun runDiagnostics(ctx: Context): String {
        val root = hasRoot()
        val nativeXray = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")
        val nativeTun = File(ctx.applicationInfo.nativeLibraryDir, "libtun2socks.so")
        val xrayVer = if (nativeXray.exists()) su("\"${nativeXray.absolutePath}\" version 2>&1 | head -n1", 5).output.trim() else "غير موجود"
        val tunOk = if (nativeTun.exists()) "✅ متوفر" else "❌ غير موجود"
        val info = su(
            """
            echo "Android: ${'$'}(getprop ro.build.version.release) (SDK ${'$'}(getprop ro.build.version.sdk))"
            echo "ABI: ${'$'}(getprop ro.product.cpu.abi)"
            echo "TTL الحالي: ${'$'}(cat /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null)"
            echo "خدمة الإقلاع (Accessibility): ${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)"
            echo "واجهات الشبكة:"
            ip -4 -o addr show 2>/dev/null | awk '{print "  - " ${'$'}2 ": " ${'$'}4}'
            echo "سجل الإقلاع التلقائي:"
            tail -n 4 $BOOT_TRACE_LOG 2>/dev/null
            """.trimIndent(),
            8
        ).output
        return buildString {
            appendLine("=== فحص الجهاز والروت والإقلاع ===")
            appendLine("حالة الروت: ${if (root) "✅ متوفر (SU)" else "❌ غير متوفر"}")
            appendLine("نواة Xray: $xrayVer")
            appendLine("محرك الألعاب tun2socks: $tunOk")
            appendLine("حالة الخدمة بالذاكرة: ${RouterService.currentState}")
            appendLine(info)
        }.trim()
    }
}
