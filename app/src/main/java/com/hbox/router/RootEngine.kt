package com.hbox.router

import android.content.Context
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class CmdResult(val exitCode: Int, val output: String)

object RootEngine {

    private const val XRAY_BIN_PATH = "/data/local/tmp/hbox_xray"

    fun runSu(command: String, timeoutSec: Long = 12): CmdResult {
        return try {
            val process = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(process.outputStream)
            os.writeBytes(command + "\n")
            os.writeBytes("exit\n")
            os.flush()

            val stdout = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val errReader = BufferedReader(InputStreamReader(process.errorStream))

            val tOut = Thread {
                try {
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        stdout.append(line).append("\n")
                    }
                } catch (_: Exception) {}
            }
            val tErr = Thread {
                try {
                    var line: String?
                    while (errReader.readLine().also { line = it } != null) {
                        stdout.append(line).append("\n")
                    }
                } catch (_: Exception) {}
            }
            tOut.start()
            tErr.start()

            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return CmdResult(-1, "Command timed out")
            }
            tOut.join(1000)
            tErr.join(1000)
            CmdResult(process.exitValue(), stdout.toString().trim())
        } catch (e: Exception) {
            CmdResult(-1, e.message ?: "Root error")
        }
    }

    fun hasRoot(): Boolean {
        val res = runSu("id")
        return res.exitCode == 0 && res.output.contains("uid=0")
    }

    fun applyTtl(ttl: Int): String {
        val sb = StringBuilder()
        val r1 = runSu("echo $ttl > /proc/sys/net/ipv4/ip_default_ttl")
        sb.append(if (r1.exitCode == 0) "✓ TTL النظام ثبت على $ttl\n" else "✗ فشل تعديل ip_default_ttl\n")

        val cmdIpt = """
            iptables -t mangle -D POSTROUTING -j TTL --ttl-set $ttl 2>/dev/null
            iptables -t mangle -I POSTROUTING -j TTL --ttl-set $ttl
        """.trimIndent()
        val r2 = runSu(cmdIpt)
        if (r2.exitCode == 0) {
            sb.append("✓ TTL البث (iptables POSTROUTING) ثبت على $ttl")
        } else {
            sb.append("⚠ نواة الجهاز لا تدعم xt_TTL (تم الاعتماد على ip_default_ttl)")
        }
        return sb.toString()
    }

    fun pullUsbInternet(): Pair<String?, String> {
        val netRes = runSu("ls /sys/class/net")
        val ifaces = netRes.output.split(Regex("\\s+")).filter { it.isNotBlank() }

        val usbIface = ifaces.firstOrNull {
            it.startsWith("rndis") || it.startsWith("usb") || it.startsWith("ncm")
        } ?: ifaces.firstOrNull { it == "eth0" }

        if (usbIface == null) {
            return Pair(null, "✗ لم يتم العثور على واجهة USB (rndis0/usb0) — تأكد من تفعيل التوصيل عبر USB بالموبايل")
        }

        val log = StringBuilder("✓ تم اكتشاف واجهة الشبكة: $usbIface\n")

        val pullCmd = """
            ip link set $usbIface up
            IP_NOW=${'$'}(ip -4 addr show $usbIface | grep -oE 'inet [0-9.]+' | awk '{print ${'$'}2}' | head -n 1)
            if [ -z "${'$'}IP_NOW" ]; then
                if command -v udhcpc >/dev/null 2>&1; then
                    udhcpc -i $usbIface -n -q -t 5 2>/dev/null
                elif command -v dhcpcd >/dev/null 2>&1; then
                    dhcpcd -n $usbIface 2>/dev/null
                elif command -v dhclient >/dev/null 2>&1; then
                    dhclient $usbIface 2>/dev/null
                fi
            fi
            sleep 1
            IP_FINAL=${'$'}(ip -4 addr show $usbIface | grep -oE 'inet [0-9.]+' | awk '{print ${'$'}2}' | head -n 1)
            GW=${'$'}(ip route show dev $usbIface | awk '/default/{print ${'$'}3}' | head -n 1)
            if [ -z "${'$'}GW" ] && [ -n "${'$'}IP_FINAL" ]; then
                SUBNET=${'$'}(echo "${'$'}IP_FINAL" | cut -d. -f1-3)
                GW="${'$'}{SUBNET}.1"
                ip route replace default via "${'$'}GW" dev $usbIface 2>/dev/null
            fi
            if [ -n "${'$'}GW" ]; then
                ip route replace default via "${'$'}GW" dev $usbIface 2>/dev/null
            fi
            ndc resolver setnetdns $usbIface "" 8.8.8.8 1.1.1.1 2>/dev/null
            setprop net.dns1 8.8.8.8 2>/dev/null
            setprop net.dns2 1.1.1.1 2>/dev/null
            echo "IP=${'$'}IP_FINAL GW=${'$'}GW"
        """.trimIndent()

        val r = runSu(pullCmd, 18)
        log.append("← حالة السحب: ${r.output.ifBlank { "تم التفعيل" }}")
        return Pair(usbIface, log.toString())
    }

    fun startHotspot(ssid: String, pass: String): Pair<String, String> {
        val safeSsid = ssid.replace("\"", "").replace("'", "").ifBlank { "HBox-WiFi" }
        val safePass = if (pass.length >= 8) pass.replace("\"", "").replace("'", "") else "12345678"

        val log = StringBuilder()

        runSu("echo 1 > /proc/sys/net/ipv4/ip_forward")

        val r1 = runSu("cmd wifi set-wifi-enabled disabled 2>/dev/null; sleep 1; cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 2")
        if (r1.exitCode == 0 && !r1.output.contains("Unknown command", true) && !r1.output.contains("Error", true)) {
            log.append("✓ تم تشغيل نقطة الاتصال ($safeSsid) عبر النظام\n")
        } else {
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

            val fallbackCmd = """
                svc wifi disable 2>/dev/null
                killall hostapd dnsmasq 2>/dev/null
                sleep 1
                cat << 'EOF' > /data/local/tmp/hbox_hostapd.conf
$hostapdConf
EOF
                ip link set wlan0 up 2>/dev/null
                ip addr flush dev wlan0 2>/dev/null
                ip addr add 192.168.43.1/24 dev wlan0 2>/dev/null
                if command -v hostapd >/dev/null 2>&1; then
                    hostapd -B /data/local/tmp/hbox_hostapd.conf 2>&1
                fi
                if command -v dnsmasq >/dev/null 2>&1; then
                    dnsmasq --interface=wlan0 --bind-interfaces --dhcp-range=192.168.43.10,192.168.43.200,12h --dhcp-option=3,192.168.43.1 --dhcp-option=6,8.8.8.8,1.1.1.1 --pid-file=/data/local/tmp/hbox_dnsmasq.pid 2>&1
                fi
            """.trimIndent()

            val r2 = runSu(fallbackCmd, 15)
            log.append("✓ محاولة تشغيل الهوتسبوت المباشر (hostapd): ${r2.output.ifBlank { "تم التشغيل" }}\n")
        }

        val apIfaceRes = runSu("ip -4 addr | grep -E 'wlan|ap0|softap|swlan' | head -n 1")
        val apIface = Regex("(wlan\\d+|ap\\d+|softap\\d+|swlan\\d+)").find(apIfaceRes.output)?.value ?: "wlan0"
        log.append("✓ واجهة البث النشطة: $apIface")
        return Pair(apIface, log.toString())
    }

    fun stopHotspot(): String {
        val cmd = """
            cmd wifi stop-softap 2>/dev/null
            killall hostapd dnsmasq 2>/dev/null
        """.trimIndent()
        runSu(cmd)
        return "تم إيقاف البث"
    }

    fun setupNatForwarding(wanIface: String, apIface: String): String {
        val cmd = """
            echo 1 > /proc/sys/net/ipv4/ip_forward
            iptables -P FORWARD ACCEPT
            iptables -t nat -D POSTROUTING -o $wanIface -j MASQUERADE 2>/dev/null
            iptables -t nat -A POSTROUTING -o $wanIface -j MASQUERADE
            iptables -D FORWARD -i $apIface -o $wanIface -j ACCEPT 2>/dev/null
            iptables -A FORWARD -i $apIface -o $wanIface -j ACCEPT
            iptables -D FORWARD -i $wanIface -o $apIface -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null
            iptables -A FORWARD -i $wanIface -o $apIface -m state --state RELATED,ESTABLISHED -j ACCEPT
        """.trimIndent()
        val r = runSu(cmd)
        return if (r.exitCode == 0) "✓ تم تفعيل التوجيه (NAT) بين $wanIface و $apIface"
        else "⚠ ملاحظة NAT: ${r.output}"
    }

    private fun prepareXrayBinary(context: Context): Pair<Boolean, String> {
        val abi = runSu("getprop ro.product.cpu.abi").output.lowercase()
        val arch = runSu("uname -m").output.lowercase()
        val assetsList = try { context.assets.list("")?.toSet() ?: emptySet() } catch (_: Exception) { emptySet() }

        val candidates = if (abi.contains("64") || arch.contains("aarch64") || arch.contains("arm64")) {
            listOf("xray_arm64", "xray_arm32")
        } else {
            listOf("xray_arm32", "xray_arm64")
        }

        val tmpFile = File(context.filesDir, "hbox_xray_tmp")
        var lastErr = "لم يتم العثور على ملفات نواة Xray داخل التطبيق"

        for (assetName in candidates) {
            if (!assetsList.contains(assetName)) continue
            try {
                context.assets.open(assetName).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        input.copyTo(output)
                    }
                }
                val installCmd = """
                    killall hbox_xray 2>/dev/null
                    cp "${tmpFile.absolutePath}" "$XRAY_BIN_PATH"
                    chmod 755 "$XRAY_BIN_PATH"
                    "$XRAY_BIN_PATH" version
                """.trimIndent()
                val res = runSu(installCmd, 10)
                if (res.exitCode == 0 && res.output.contains("Xray", ignoreCase = true)) {
                    return Pair(true, assetName)
                } else {
                    lastErr = "فشل اختبار $assetName: ${res.output}"
                }
            } catch (e: Exception) {
                lastErr = "خطأ استخراج $assetName: ${e.message}"
            }
        }
        return Pair(false, lastErr)
    }

    fun startXrayTransparent(context: Context, vlessUri: String, apIface: String): String {
        stopXrayAndRules()

        val (binOk, binInfo) = prepareXrayBinary(context)
        if (!binOk) {
            return "✗ تعذر تجهيز نواة Xray: $binInfo"
        }

        val parsed = VlessParser.parse(vlessUri)
        val configFile = File(context.filesDir, "xray_config.json")
        configFile.writeText(parsed.configJson)

        val serverIp = VlessParser.resolveServerIp(parsed.serverHost)

        val startXrayCmd = """
            cp "${configFile.absolutePath}" /data/local/tmp/hbox_xray_config.json
            nohup "$XRAY_BIN_PATH" run -c /data/local/tmp/hbox_xray_config.json > /data/local/tmp/hbox_xray.log 2>&1 &
        """.trimIndent()
        runSu("killall hbox_xray 2>/dev/null; $startXrayCmd")
        Thread.sleep(1300)

        val checkAlive = runSu("pidof hbox_xray || ps -A | grep hbox_xray || ps | grep hbox_xray")
        if (checkAlive.output.isBlank()) {
            val errLog = runSu("cat /data/local/tmp/hbox_xray.log | tail -n 10").output
            return "✗ تعذر تشغيل نواة VLESS ($binInfo):\n$errLog"
        }

        val bypassServerRule = if (!serverIp.isNullOrBlank()) {
            "iptables -t nat -A HBOX_VPN -d $serverIp -j RETURN"
        } else ""

        val iptCmd = """
            iptables -t nat -N HBOX_VPN 2>/dev/null
            iptables -t nat -F HBOX_VPN
            iptables -t nat -A HBOX_VPN -m mark --mark 255 -j RETURN
            $bypassServerRule
            iptables -t nat -A HBOX_VPN -d 0.0.0.0/8 -j RETURN
            iptables -t nat -A HBOX_VPN -d 10.0.0.0/8 -j RETURN
            iptables -t nat -A HBOX_VPN -d 127.0.0.0/8 -j RETURN
            iptables -t nat -A HBOX_VPN -d 169.254.0.0/16 -j RETURN
            iptables -t nat -A HBOX_VPN -d 172.16.0.0/12 -j RETURN
            iptables -t nat -A HBOX_VPN -d 192.168.0.0/16 -j RETURN
            iptables -t nat -A HBOX_VPN -d 224.0.0.0/4 -j RETURN
            iptables -t nat -A HBOX_VPN -d 240.0.0.0/4 -j RETURN
            iptables -t nat -A HBOX_VPN -p tcp -j REDIRECT --to-ports 12345

            iptables -t nat -D PREROUTING -i $apIface -p tcp -j HBOX_VPN 2>/dev/null
            iptables -t nat -I PREROUTING -i $apIface -p tcp -j HBOX_VPN
            iptables -t nat -D PREROUTING -i $apIface -p udp --dport 53 -j REDIRECT --to-ports 1053 2>/dev/null
            iptables -t nat -I PREROUTING -i $apIface -p udp --dport 53 -j REDIRECT --to-ports 1053
            iptables -t nat -D OUTPUT -p tcp -j HBOX_VPN 2>/dev/null
            iptables -t nat -A OUTPUT -p tcp -j HBOX_VPN
        """.trimIndent()

        val r = runSu(iptCmd)
        return if (r.exitCode == 0) {
            "✓ اشتغل سيرفر VLESS (${parsed.remark}) بنواة $binInfo وتم تحويل بث الواي فاي بدون بروكسي!"
        } else {
            "⚠ اشتغل VLESS مع ملاحظة بالجدار الناري: ${r.output}"
        }
    }

    fun shareExternalTun0(apIface: String): String {
        val checkTun = runSu("ip link show tun0")
        if (checkTun.exitCode != 0) {
            return "✗ لم يتم العثور على tun0 — شغل الدارك أو النوبستر أولاً"
        }
        val cmd = """
            echo 1 > /proc/sys/net/ipv4/ip_forward
            iptables -P FORWARD ACCEPT
            iptables -t nat -D POSTROUTING -o tun0 -j MASQUERADE 2>/dev/null
            iptables -t nat -A POSTROUTING -o tun0 -j MASQUERADE
            iptables -D FORWARD -i $apIface -o tun0 -j ACCEPT 2>/dev/null
            iptables -I FORWARD -i $apIface -o tun0 -j ACCEPT
            iptables -D FORWARD -i tun0 -o $apIface -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null
            iptables -I FORWARD -i tun0 -o $apIface -m state --state RELATED,ESTABLISHED -j ACCEPT
            ip route replace default dev tun0 table 100 2>/dev/null
            ip rule del iif $apIface table 100 pref 99 2>/dev/null
            ip rule add iif $apIface table 100 pref 99 2>/dev/null
        """.trimIndent()
        runSu(cmd)
        return "✓ تم ربط بث الواي فاي ($apIface) بـ VPN الجهاز (tun0) بدون بروكسي!"
    }

    fun stopXrayAndRules(): String {
        val cmd = """
            killall hbox_xray libxray.so 2>/dev/null
            iptables -t nat -D OUTPUT -p tcp -j HBOX_VPN 2>/dev/null
            for IF in wlan0 ap0 swlan0 softap0; do
                iptables -t nat -D PREROUTING -i ${'$'}IF -p tcp -j HBOX_VPN 2>/dev/null
                iptables -t nat -D PREROUTING -i ${'$'}IF -p udp --dport 53 -j REDIRECT --to-ports 1053 2>/dev/null
                ip rule del iif ${'$'}IF table 100 pref 99 2>/dev/null
            done
            iptables -t nat -F HBOX_VPN 2>/dev/null
            iptables -t nat -X HBOX_VPN 2>/dev/null
        """.trimIndent()
        runSu(cmd)
        return "تم إيقاف الـ VPN وتنظيف قواعد التوجيه"
    }

    fun runDiagnostics(context: Context): String {
        val rootOk = hasRoot()
        val androidVer = runSu("getprop ro.build.version.release").output
        val abi = runSu("getprop ro.product.cpu.abi").output
        val arch = runSu("uname -m").output
        val nets = runSu("ls /sys/class/net").output.replace("\n", " ")
        val curTtl = runSu("cat /proc/sys/net/ipv4/ip_default_ttl").output
        val assetsList = try { context.assets.list("")?.filter { it.startsWith("xray_") } ?: emptyList() } catch (_: Exception) { emptyList() }
        val xtTtl = runSu("iptables -t mangle -S POSTROUTING | grep -i ttl").output
        return buildString {
            appendLine("=== فحص جهاز التي في بوكس ===")
            appendLine("• صلاحية الروت: ${if (rootOk) "مفعّلة ✓" else "غير متوفرة ✗"}")
            appendLine("• أندرويد: $androidVer | ABI: $abi | نواة: $arch")
            appendLine("• نوى Xray المدمجة: ${assetsList.joinToString(", ").ifBlank { "مفقودة ✗" }}")
            appendLine("• الـ TTL الحالي بالنظام: $curTtl")
            appendLine("• واجهات الشبكة: $nets")
            appendLine("• قواعد TTL النشطة: ${xtTtl.ifBlank { "لا يوجد بعد" }}")
        }
    }

    fun listDownloadHboxFiles(): List<String> {
        val r = runSu("ls /sdcard/Download/*.hbox 2>/dev/null")
        return r.output.lines().map { it.trim() }.filter { it.endsWith(".hbox") }
    }

    fun readFileAsRoot(path: String): String {
        return runSu("cat \"$path\"").output
    }

    fun writeFileToDownloads(filename: String, content: String): String {
        val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val fullPath = "/sdcard/Download/$safeName"
        val cmd = "cat << 'HBOX_EOF' > \"$fullPath\"\n$content\nHBOX_EOF"
        val r = runSu(cmd)
        return if (r.exitCode == 0) fullPath else throw RuntimeException(r.output)
    }
}
