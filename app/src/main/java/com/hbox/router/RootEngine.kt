package com.hbox.router

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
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

data class HotspotResult(
    val apIf: String,
    val apIp: String,
    val actualBand: String // e.g. "5 GHz (القناة 36)" or "2.4 GHz"
)

data class ActiveSession(
    val lanIf: String,
    val lanIp: String,
    val apIf: String,
    val apIp: String,
    val actualBand: String,
    val mode: String,
    val ttl: Int,
    val udpMethod: String
)

object RootEngine {
    private const val XRAY_CFG = "/data/local/tmp/hbox_xray_config.json"
    private const val XRAY_LOG = "/data/local/tmp/hbox_xray.log"
    private const val XRAY_TMP_BIN = "/data/local/tmp/hbox_xray"
    private const val TUN_LOG = "/data/local/tmp/hbox_tun2socks.log"
    private const val TUN_TMP_BIN = "/data/local/tmp/hbox_tun2socks"
    private const val HOSTAPD_CFG = "/data/local/tmp/hbox_hostapd.conf"
    private const val MAGISK_BOOT_SCRIPT = "/data/adb/service.d/99_hbox_router_boot.sh"
    private const val AUTOBOOT_FLAG_FILE = "/data/local/tmp/hbox_autoboot.flag"
    private const val BOOT_DAEMON_SCRIPT = "/data/local/tmp/hbox_boot_daemon.sh"
    private const val BOOT_TRACE_LOG = "/data/local/tmp/hbox_boot_trace.log"
    private const val ORIG_HOME_FILE = "/data/local/tmp/hbox_orig_home.txt"
    private const val BOOT_JOB_ID = 6709
    const val WEB_PORT = 8080

    private const val UDP_MARK = "0x08000000/0x08000000"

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
                    try { activeProc.destroy() } catch (_: Exception) {}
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
            val code = try { activeProc.waitFor() } catch (_: Exception) { -1 }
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
     * Pro Max Kernel & Power Stability Tuning:
     * Prevents Android Wi-Fi power-save, SoftAP idle shutdown, Doze throttling, and Double-NAT conntrack stalls!
     */
    fun applyProMaxStabilityTweaks(apIf: String) {
        su(
            """
            # Disable Android SoftAP auto-shutdown & Wi-Fi sleep completely
            settings put global soft_ap_timeout_enabled 0 >/dev/null 2>&1
            settings put global wifi_sleep_policy 2 >/dev/null 2>&1
            settings put global stay_on_while_plugged_in 7 >/dev/null 2>&1
            dumpsys deviceidle disable >/dev/null 2>&1

            # Disable Wi-Fi radio power-save (eliminates micro-drops with T6G wireless bridge!)
            if [ -n "$apIf" ]; then
                iw dev "$apIf" set power_save off >/dev/null 2>&1
                iwconfig "$apIf" power off >/dev/null 2>&1
                sysctl -w net.ipv6.conf.$apIf.disable_ipv6=1 >/dev/null 2>&1
            fi

            # Raise conntrack, socket buffers, and TCP keepalive for multi-device T6G router load
            sysctl -w net.ipv4.ip_forward=1 >/dev/null 2>&1 || echo 1 > /proc/sys/net/ipv4/ip_forward
            sysctl -w net.ipv4.conf.all.rp_filter=0 >/dev/null 2>&1
            sysctl -w net.ipv4.conf.default.rp_filter=0 >/dev/null 2>&1
            sysctl -w net.netfilter.nf_conntrack_max=32768 >/dev/null 2>&1
            sysctl -w net.core.rmem_max=4194304 >/dev/null 2>&1
            sysctl -w net.core.wmem_max=4194304 >/dev/null 2>&1
            sysctl -w net.ipv4.tcp_keepalive_time=60 >/dev/null 2>&1
            sysctl -w net.ipv4.tcp_keepalive_intvl=10 >/dev/null 2>&1
            sysctl -w net.ipv4.tcp_keepalive_probes=6 >/dev/null 2>&1
            sysctl -w net.ipv4.tcp_mtu_probing=1 >/dev/null 2>&1
            """.trimIndent(),
            8
        )
    }

    fun clearSystemRam(log: (String) -> Unit): String {
        val r = su(
            """
            sync
            echo 3 > /proc/sys/vm/drop_caches 2>/dev/null
            am kill-all >/dev/null 2>&1
            awk '/MemTotal|MemAvailable/ {print $1 " " $2}' /proc/meminfo 2>/dev/null
            """.trimIndent(),
            6
        )
        log("🧹 تم تنظيف الرام والذاكرة المؤقتة للتيفي بوكس")
        return r.output
    }

    fun getBootTraceLog(): String {
        return su("tail -n 35 $BOOT_TRACE_LOG 2>/dev/null", 4).output.trim()
    }

    fun getAutoBootStatus(ctx: Context): JSONObject {
        val pkg = ctx.packageName
        val chk = su(
            """
            FLAG=${'$'}(cat $AUTOBOOT_FLAG_FILE 2>/dev/null || echo "0")
            DAEMON=${'$'}([ -x "$BOOT_DAEMON_SCRIPT" ] && echo "1" || echo "0")
            MAGISK=${'$'}([ -f "$MAGISK_BOOT_SCRIPT" ] && echo "1" || echo "0")
            SUD=${'$'}( ([ -f "/su/su.d/99_hbox_router_boot.sh" ] || [ -f "/system/su.d/99_hbox_router_boot.sh" ]) && echo "1" || echo "0")
            INITD=${'$'}([ -f "/system/etc/init.d/99_hbox_router_boot" ] && echo "1" || echo "0")
            RECOV=${'$'}( (grep -q "HBOX_AUTOBOOT_START" /vendor/bin/install-recovery.sh 2>/dev/null || grep -q "HBOX_AUTOBOOT_START" /system/bin/install-recovery.sh 2>/dev/null) && echo "1" || echo "0")
            HOME_ACT=${'$'}(pm resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n1)
            ACC=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            echo "FLAG=${'$'}FLAG"
            echo "DAEMON=${'$'}DAEMON"
            echo "MAGISK=${'$'}MAGISK"
            echo "SUD=${'$'}SUD"
            echo "INITD=${'$'}INITD"
            echo "RECOV=${'$'}RECOV"
            echo "HOME_ACT=${'$'}HOME_ACT"
            echo "ACC=${'$'}ACC"
            """.trimIndent(),
            6
        ).output
        val m = chk.lines().filter { it.contains("=") }.associate {
            val i = it.indexOf('=')
            it.substring(0, i).trim() to it.substring(i + 1).trim()
        }
        val activeLayers = mutableListOf<String>()
        if (Prefs.getAutoBoot(ctx)) activeLayers.add("DirectBootReceiver + PeriodicJob")
        if (m["MAGISK"] == "1") activeLayers.add("Magisk service.d")
        if (m["SUD"] == "1") activeLayers.add("su.d")
        if (m["INITD"] == "1") activeLayers.add("init.d")
        if (m["RECOV"] == "1") activeLayers.add("install-recovery.sh")
        if (m["HOME_ACT"].orEmpty().contains(pkg)) activeLayers.add("HOME Launcher")
        if (m["ACC"].orEmpty().contains(pkg)) activeLayers.add("Accessibility")

        return JSONObject()
            .put("enabled", Prefs.getAutoBoot(ctx))
            .put("flagActive", m["FLAG"] == "1")
            .put("daemonReady", m["DAEMON"] == "1")
            .put("magiskHook", m["MAGISK"] == "1")
            .put("sudHook", m["SUD"] == "1")
            .put("initdHook", m["INITD"] == "1")
            .put("recoveryHook", m["RECOV"] == "1")
            .put("homeLauncher", m["HOME_ACT"].orEmpty().contains(pkg))
            .put("accessibility", m["ACC"].orEmpty().contains(pkg))
            .put("activeHome", m["HOME_ACT"].orEmpty())
            .put("layersText", if (activeLayers.isEmpty()) "غير مفعّل" else activeLayers.joinToString(" • "))
    }

    fun getSystemTelemetry(ctx: Context): JSONObject {
        val cur = RouterService.activeSession
        val raw = su(
            """
            MEM_TOT=${'$'}(awk '/MemTotal/ {print ${'$'}2}' /proc/meminfo 2>/dev/null)
            MEM_AVL=${'$'}(awk '/MemAvailable/ {print ${'$'}2}' /proc/meminfo 2>/dev/null)
            if [ -z "${'$'}MEM_AVL" ]; then
                MEM_AVL=${'$'}(awk '/MemFree/ {print ${'$'}2}' /proc/meminfo 2>/dev/null)
            fi
            UP_SEC=${'$'}(cut -d. -f1 /proc/uptime 2>/dev/null)
            TEMP=${'$'}(cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null)
            TTL_NOW=${'$'}(cat /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null)
            LAN_IP=${'$'}(ip -4 addr show dev eth0 2>/dev/null | awk '/inet / {print ${'$'}2}' | cut -d/ -f1 | head -n1)
            echo "MEM_TOT=${'$'}MEM_TOT"
            echo "MEM_AVL=${'$'}MEM_AVL"
            echo "UP_SEC=${'$'}UP_SEC"
            echo "TEMP=${'$'}TEMP"
            echo "TTL_NOW=${'$'}TTL_NOW"
            echo "LAN_IP=${'$'}LAN_IP"
            """.trimIndent(),
            5
        ).output

        val map = raw.lines().filter { it.contains("=") }.associate {
            val i = it.indexOf('=')
            it.substring(0, i).trim() to it.substring(i + 1).trim()
        }

        val totKb = map["MEM_TOT"]?.toLongOrNull() ?: 0L
        val avlKb = map["MEM_AVL"]?.toLongOrNull() ?: 0L
        val usedPct = if (totKb > 0) (((totKb - avlKb) * 100) / totKb).toInt().coerceIn(0, 100) else 0
        val tempRaw = map["TEMP"]?.toIntOrNull() ?: 0
        val tempC = if (tempRaw > 1000) tempRaw / 1000 else tempRaw

        val apIf = cur?.apIf?.ifBlank { RouterService.standbyApIf } ?: RouterService.standbyApIf.ifBlank { "wlan0" }
        val apIp = cur?.apIp?.ifBlank { RouterService.standbyApIp } ?: RouterService.standbyApIp.ifBlank { "192.168.43.1" }
        val band = cur?.actualBand?.ifBlank { RouterService.standbyBand } ?: RouterService.standbyBand
        val blockedSet = Prefs.getBlockedMacs(ctx)

        val devRaw = su("ip neigh show dev $apIf 2>/dev/null | grep -E 'REACHABLE|STALE|DELAY|PROBE'", 4).output
        val devices = JSONArray()
        devRaw.lines().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 4 && parts[0].contains(".")) {
                val macIdx = parts.indexOf("lladdr")
                val mac = if (macIdx > 0 && macIdx + 1 < parts.size) parts[macIdx + 1].lowercase() else "--"
                val st = parts.lastOrNull().orEmpty()
                devices.put(
                    JSONObject()
                        .put("ip", parts[0])
                        .put("mac", mac)
                        .put("state", st)
                        .put("blocked", blockedSet.contains(mac))
                )
            }
        }

        return JSONObject()
            .put("memTotalMb", totKb / 1024)
            .put("memUsedMb", (totKb - avlKb) / 1024)
            .put("memUsedPct", usedPct)
            .put("uptimeSec", map["UP_SEC"]?.toLongOrNull() ?: 0L)
            .put("tempC", tempC)
            .put("ttl", map["TTL_NOW"]?.toIntOrNull() ?: Prefs.getTtl(ctx))
            .put("lanIp", cur?.lanIp?.ifBlank { map["LAN_IP"].orEmpty() } ?: map["LAN_IP"].orEmpty())
            .put("apIp", apIp)
            .put("apIf", apIf)
            .put("actualBand", band)
            .put("udpMethod", cur?.udpMethod ?: "none")
            .put("xrayAlive", isXrayAlive())
            .put("tunAlive", isTun2SocksAlive())
            .put("hotspotAlive", isHotspotAlive(apIf))
            .put("devices", devices)
    }

    /**
     * 7-Layer Ironclad Auto-Boot Persistence (works on ALL rooted TV Boxes — with OR without Magisk, WITH OR WITHOUT HDMI screen!):
     * 1) DirectBoot DeviceProtectedStorage mirror + /data/local/tmp/hbox_autoboot.flag
     * 2) DirectBoot BootReceiver (LOCKED_BOOT_COMPLETED + BOOT_COMPLETED + USER_UNLOCKED + QUICKBOOT)
     * 3) Periodic Persisted JobScheduler (survives every reboot — fixes v3 one-shot expiration bug!)
     * 4) DirectBoot AutoStartAccessibilityService
     * 5) Default HOME Launcher role (optional fallback)
     * 6) Root Boot Daemon (/data/local/tmp/hbox_boot_daemon.sh) calling `am start-foreground-service` directly headless!
     * 7) Multi-path Root Boot Hooks: Magisk (/data/adb/service.d), SuperSU (/su/su.d, /system/su.d), init.d (/system/etc/init.d),
     *    and Factory-Rooted TV Box install-recovery.sh (/vendor/bin or /system/bin)!
     */
    fun installAutoStartPersistence(ctx: Context, enable: Boolean, quiet: Boolean = false, log: (String) -> Unit) {
        val pkg = ctx.packageName
        val homeComp = "$pkg/$pkg.MainActivity"
        val svcComp = "$pkg/$pkg.RouterService"
        val accService = "$pkg/$pkg.AutoStartAccessibilityService"

        Prefs.syncToDirectBoot(ctx)

        // Periodic Persisted JobScheduler (survives every reboot)
        try {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            if (js != null) {
                js.cancel(BOOT_JOB_ID)
                if (enable) {
                    val info = JobInfo.Builder(BOOT_JOB_ID, ComponentName(ctx, BootJobService::class.java))
                        .setPersisted(true)
                        .setPeriodic(15L * 60L * 1000L)
                        .build()
                    js.schedule(info)
                }
            }
        } catch (_: Exception) {}

        if (!enable) {
            su("echo 0 > $AUTOBOOT_FLAG_FILE 2>/dev/null", 4)
            restoreOriginalLauncher(ctx, log)
            return
        }

        val bootDaemonBody = """
#!/system/bin/sh
FLAG=${'$'}(cat $AUTOBOOT_FLAG_FILE 2>/dev/null)
[ "${'$'}FLAG" = "1" ] || exit 0

echo "${'$'}(date '+%Y-%m-%d %H:%M:%S') [DAEMON] Root boot daemon started" >> $BOOT_TRACE_LOG

W=0
while [ "${'$'}(getprop sys.boot_completed)" != "1" ] && [ "${'$'}W" -lt 45 ]; do
    sleep 2
    W=${'$'}((W + 1))
done
sleep 6

dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1
cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1
cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
cmd appops set $pkg START_FOREGROUND allow >/dev/null 2>&1
cmd appops set $pkg AUTO_START allow >/dev/null 2>&1
cmd appops set $pkg BOOT_COMPLETED allow >/dev/null 2>&1
am set-inactive $pkg false >/dev/null 2>&1
pm set-app-standby-bucket $pkg active >/dev/null 2>&1

TRY=1
while [ "${'$'}TRY" -le 10 ]; do
    if grep -q ':1F90 ' /proc/net/tcp /proc/net/tcp6 2>/dev/null; then
        echo "${'$'}(date '+%Y-%m-%d %H:%M:%S') [DAEMON] Confirmed port 8080 UP (try ${'$'}TRY)" >> $BOOT_TRACE_LOG
        exit 0
    fi
    echo "${'$'}(date '+%Y-%m-%d %H:%M:%S') [DAEMON] Launching RouterService headless (try ${'$'}TRY)" >> $BOOT_TRACE_LOG
    am start-foreground-service --user 0 -n $svcComp -a ${RouterService.ACTION_BOOT_START} >/dev/null 2>&1 || \
        am startservice --user 0 -n $svcComp -a ${RouterService.ACTION_BOOT_START} >/dev/null 2>&1
    if [ "${'$'}TRY" -ge 3 ]; then
        am start --user 0 -n $homeComp >/dev/null 2>&1
    fi
    sleep 10
    TRY=${'$'}((TRY + 1))
done
        """.trimIndent()

        val hookLine = "sh $BOOT_DAEMON_SCRIPT </dev/null >/dev/null 2>&1 &"

        val script = """
            echo 1 > $AUTOBOOT_FLAG_FILE
            chmod 644 $AUTOBOOT_FLAG_FILE

            cat << 'DAEMON_EOF' > $BOOT_DAEMON_SCRIPT
$bootDaemonBody
DAEMON_EOF
            chmod 755 $BOOT_DAEMON_SCRIPT

            HOOKS=""

            # Hook A: Magisk / KernelSU / APatch service.d
            if [ -d /data/adb/service.d ]; then
                printf '#!/system/bin/sh\n%s\n' "$hookLine" > $MAGISK_BOOT_SCRIPT
                chmod 755 $MAGISK_BOOT_SCRIPT
                HOOKS="${'$'}HOOKS Magisk"
            fi

            # Hook B: SuperSU su.d
            for SUD in /su/su.d /system/su.d; do
                if [ -d "${'$'}SUD" ]; then
                    printf '#!/system/bin/sh\n%s\n' "$hookLine" > "${'$'}SUD/99_hbox_router_boot.sh" 2>/dev/null && \
                    chmod 755 "${'$'}SUD/99_hbox_router_boot.sh" 2>/dev/null && HOOKS="${'$'}HOOKS su.d"
                fi
            done

            # Hook C: /data/local/userinit.sh (Cyanogen/Lineage/AOSP TV Box init hook)
            if [ -w /data/local ]; then
                if ! grep -q "HBOX_AUTOBOOT_START" /data/local/userinit.sh 2>/dev/null; then
                    printf '\n# HBOX_AUTOBOOT_START\n[ -x "%s" ] && %s\n# HBOX_AUTOBOOT_END\n' "$BOOT_DAEMON_SCRIPT" "$hookLine" >> /data/local/userinit.sh 2>/dev/null
                    chmod 755 /data/local/userinit.sh 2>/dev/null
                fi
                if grep -q "HBOX_AUTOBOOT_START" /data/local/userinit.sh 2>/dev/null; then
                    HOOKS="${'$'}HOOKS userinit"
                fi
            fi

            # Hook D: init.d
            if [ -d /system/etc/init.d ]; then
                (printf '#!/system/bin/sh\n%s\n' "$hookLine" > /system/etc/init.d/99_hbox_router_boot 2>/dev/null || \
                 (mount -o rw,remount /system 2>/dev/null; printf '#!/system/bin/sh\n%s\n' "$hookLine" > /system/etc/init.d/99_hbox_router_boot 2>/dev/null; mount -o ro,remount /system 2>/dev/null))
                if [ -f /system/etc/init.d/99_hbox_router_boot ]; then
                    chmod 755 /system/etc/init.d/99_hbox_router_boot 2>/dev/null
                    HOOKS="${'$'}HOOKS init.d"
                fi
            fi

            # Hook E: Factory-Rooted TV Box install-recovery.sh & preinstall.sh
            for IR in /vendor/bin/install-recovery.sh /system/bin/install-recovery.sh /vendor/bin/preinstall.sh /system/bin/preinstall.sh; do
                if [ -f "${'$'}IR" ]; then
                    if ! grep -q "HBOX_AUTOBOOT_START" "${'$'}IR" 2>/dev/null; then
                        PART="/system"
                        case "${'$'}IR" in /vendor/*) PART="/vendor" ;; esac
                        mount -o rw,remount "${'$'}PART" 2>/dev/null || mount -o rw,remount / 2>/dev/null
                        (
                            printf '\n# HBOX_AUTOBOOT_START\n[ -x "%s" ] && %s\n# HBOX_AUTOBOOT_END\n' "$BOOT_DAEMON_SCRIPT" "$hookLine" >> "${'$'}IR"
                        ) 2>/dev/null
                        mount -o ro,remount "${'$'}PART" 2>/dev/null
                    fi
                    if grep -q "HBOX_AUTOBOOT_START" "${'$'}IR" 2>/dev/null; then
                        HOOKS="${'$'}HOOKS sys-boot"
                        break
                    fi
                fi
            done

            # Save original launcher once before setting HOME
            CUR_HOME=${'$'}(cmd shortcut get-default-launcher 2>/dev/null | grep -oE '[a-zA-Z0-9._]+/[a-zA-Z0-9._]+' | head -n1)
            if [ -z "${'$'}CUR_HOME" ]; then
                CUR_HOME=${'$'}(pm resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n1)
            fi
            if [ -n "${'$'}CUR_HOME" ] && [ "${'$'}CUR_HOME" != "$homeComp" ] && [ ! -f $ORIG_HOME_FILE ]; then
                echo "${'$'}CUR_HOME" > $ORIG_HOME_FILE
            fi

            pm enable $pkg/$pkg.BootReceiver >/dev/null 2>&1
            pm enable $pkg/$pkg.RouterService >/dev/null 2>&1
            pm enable $pkg/$pkg.BootJobService >/dev/null 2>&1
            pm enable $pkg/$pkg.AutoStartAccessibilityService >/dev/null 2>&1

            cmd role add-role-holder --user 0 android.app.role.HOME $pkg >/dev/null 2>&1
            cmd role add-role-holder android.app.role.HOME $pkg >/dev/null 2>&1
            cmd package set-home-activity $homeComp >/dev/null 2>&1
            pm set-home-activity $homeComp >/dev/null 2>&1

            dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1
            cmd appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1
            cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg START_FOREGROUND allow >/dev/null 2>&1
            cmd appops set $pkg AUTO_START allow >/dev/null 2>&1
            cmd appops set $pkg BOOT_COMPLETED allow >/dev/null 2>&1
            am set-inactive $pkg false >/dev/null 2>&1
            pm set-app-standby-bucket $pkg active >/dev/null 2>&1

            CUR_ACC=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            case ":${'$'}CUR_ACC:" in
                *":$accService:"*) ;;
                *)
                    if [ -z "${'$'}CUR_ACC" ] || [ "${'$'}CUR_ACC" = "null" ]; then
                        settings put secure enabled_accessibility_services "$accService" >/dev/null 2>&1
                    else
                        settings put secure enabled_accessibility_services "${'$'}CUR_ACC:$accService" >/dev/null 2>&1
                    fi
                    ;;
            esac
            settings put secure accessibility_enabled 1 >/dev/null 2>&1

            NEW_HOME=${'$'}(pm resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n1)
            echo "ACTIVE_HOME=${'$'}NEW_HOME"
            echo "HOOKS=${'$'}HOOKS"
        """.trimIndent()

        val r = su(script, 14)
        if (!quiet) {
            val hooksLine = r.output.lines().firstOrNull { it.startsWith("HOOKS=") }?.removePrefix("HOOKS=")?.trim().orEmpty()
            val homeOk = r.output.contains("ACTIVE_HOME=$pkg")
            val parts = mutableListOf("DirectBoot+Job")
            if (hooksLine.isNotBlank()) parts.add("Root:$hooksLine")
            if (homeOk) parts.add("HOME")
            parts.add("Accessibility")
            log("🚀 تم تفعيل الإقلاع الذاتي PRO MAX v6 (${parts.joinToString(" + ")})")
        }
    }

    fun restoreOriginalLauncher(ctx: Context, log: (String) -> Unit) {
        val pkg = ctx.packageName
        val accService = "$pkg/$pkg.AutoStartAccessibilityService"
        val script = """
            echo 0 > $AUTOBOOT_FLAG_FILE 2>/dev/null
            rm -f $MAGISK_BOOT_SCRIPT /su/su.d/99_hbox_router_boot.sh /system/su.d/99_hbox_router_boot.sh /system/etc/init.d/99_hbox_router_boot 2>/dev/null
            for IR in /vendor/bin/install-recovery.sh /system/bin/install-recovery.sh; do
                if [ -f "${'$'}IR" ] && grep -q "HBOX_AUTOBOOT_START" "${'$'}IR" 2>/dev/null; then
                    PART="/system"
                    case "${'$'}IR" in /vendor/*) PART="/vendor" ;; esac
                    mount -o rw,remount "${'$'}PART" 2>/dev/null || mount -o rw,remount / 2>/dev/null
                    sed -i '/# HBOX_AUTOBOOT_START/,/# HBOX_AUTOBOOT_END/d' "${'$'}IR" 2>/dev/null
                    mount -o ro,remount "${'$'}PART" 2>/dev/null
                fi
            done
            ORIG=${'$'}(cat $ORIG_HOME_FILE 2>/dev/null | head -n1)
            cmd role remove-role-holder --user 0 android.app.role.HOME $pkg >/dev/null 2>&1
            cmd role remove-role-holder android.app.role.HOME $pkg >/dev/null 2>&1
            pm clear-package-preferred-activities $pkg >/dev/null 2>&1
            if [ -n "${'$'}ORIG" ]; then
                ORIG_PKG=${'$'}(echo "${'$'}ORIG" | cut -d/ -f1)
                cmd role add-role-holder --user 0 android.app.role.HOME "${'$'}ORIG_PKG" >/dev/null 2>&1
                cmd package set-home-activity "${'$'}ORIG" >/dev/null 2>&1
                pm set-home-activity "${'$'}ORIG" >/dev/null 2>&1
                echo "RESTORED=${'$'}ORIG"
            fi
            CUR=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            NEW=${'$'}(echo "${'$'}CUR" | sed "s|$accService||g; s|::|:|g; s|^:||; s|:${'$'}||")
            settings put secure enabled_accessibility_services "${'$'}NEW" >/dev/null 2>&1
        """.trimIndent()
        val r = su(script, 10)
        if (r.output.contains("RESTORED=")) {
            log("🏠 تمت استعادة واجهة التيفي بوكس الأصلية وإيقاف سكربتات الإقلاع")
        } else {
            log("🏠 تم إلغاء تعيين التطبيق كواجهة رئيسية")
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
                IW_INFO=${'$'}(iw dev "$apIf" info 2>/dev/null)
                # CRITICAL: NEVER treat Wi-Fi Client (STA / type managed) as a Hotspot!
                if echo "${'$'}IW_INFO" | grep -qi "type managed"; then
                    echo "AP_STA_CONFLICT"
                    exit 0
                fi
                IP=${'$'}(ip -4 addr show dev "$apIf" 2>/dev/null | awk '/inet / {print ${'$'}2}' | head -n1)
                if [ -n "${'$'}IP" ]; then
                    if echo "${'$'}IW_INFO" | grep -qi "type AP" || [ "$apIf" != "wlan0" ] || pidof hostapd >/dev/null 2>&1 || dumpsys wifi 2>/dev/null | grep -qiE "curState=StartedState|WifiApState: 13|mWifiApState=13|AP_STATE_ENABLED|ActiveSoftAp"; then
                        echo "AP_UP=${'$'}IP"
                    fi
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
            # 1) Prefer Ethernet LAN (eth0) if cable is plugged or has IP
            for i in eth0 eth1 enp0s0; do
                if [ -d "/sys/class/net/${'$'}i" ]; then
                    ip link set "${'$'}i" up >/dev/null 2>&1
                    C=${'$'}(cat "/sys/class/net/${'$'}i/carrier" 2>/dev/null || echo "0")
                    CUR_IP=${'$'}(ip -4 addr show dev "${'$'}i" 2>/dev/null | awk '/inet / {print ${'$'}2}' | head -n1)
                    if [ "${'$'}C" = "1" ] || [ -n "${'$'}CUR_IP" ]; then
                        LAN_IF="${'$'}i"
                        break
                    fi
                fi
            done
            # 2) Fallback to USB Tethering (rndis0 / usb0 / ncm0) if LAN cable isn't plugged
            if [ -z "${'$'}LAN_IF" ]; then
                for u in rndis0 usb0 ncm0; do
                    if [ -d "/sys/class/net/${'$'}u" ]; then
                        LAN_IF="${'$'}u"
                        break
                    fi
                done
            fi
            # 3) Otherwise report eth0 as primary expected interface
            if [ -z "${'$'}LAN_IF" ]; then
                for i in eth0 eth1; do
                    if [ -d "/sys/class/net/${'$'}i" ]; then
                        LAN_IF="${'$'}i"
                        break
                    fi
                done
            fi
            echo "IFACE=${'$'}LAN_IF"
            if [ -n "${'$'}LAN_IF" ]; then
                ip link set "${'$'}LAN_IF" up >/dev/null 2>&1
                CARRIER=${'$'}(cat "/sys/class/net/${'$'}LAN_IF/carrier" 2>/dev/null || echo "0")
                if [ "${'$'}CARRIER" != "1" ]; then
                    sleep 1
                    CARRIER=${'$'}(cat "/sys/class/net/${'$'}LAN_IF/carrier" 2>/dev/null || echo "0")
                fi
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
                if [ -z "${'$'}GW" ] && [ -n "${'$'}IP" ]; then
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

        val res = su(detectScript, 13)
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
                log("✓ منفذ الإنترنت متصل ($iface) | IP: $ip | GW: ${gw.ifBlank { "تلقائي" }}")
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
        if (ipv4Regex.matches(host)) return listOf(host)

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
            log("✓ IP السيرفر ($host): ${result.joinToString(", ")}")
        } else {
            log("⚠ تعذر حل الدومين ($host) مسبقاً — سيحاول Xray الاتصال مباشرة")
        }
        return result.toList()
    }

    private fun prepareNativeBinary(ctx: Context, libName: String, tmpPath: String, versionFlag: String): String? {
        val nativeBin = File(ctx.applicationInfo.nativeLibraryDir, libName)
        if (nativeBin.exists() && nativeBin.length() > 100_000) {
            val testDirect = su("\"${nativeBin.absolutePath}\" $versionFlag 2>&1 | head -n1", 6)
            if (testDirect.code == 0 && testDirect.output.isNotBlank()) return nativeBin.absolutePath
            su("cp \"${nativeBin.absolutePath}\" $tmpPath && chmod 755 $tmpPath", 8)
            val testTmp = su("$tmpPath $versionFlag 2>&1 | head -n1", 6)
            if (testTmp.code == 0 && testTmp.output.isNotBlank()) return tmpPath
        }
        return null
    }

    private fun checkKernelTproxySupport(): Boolean {
        val r = su(
            """
            iptables -t mangle -N HBOX_TP_TEST 2>/dev/null
            iptables -t mangle -A HBOX_TP_TEST -p udp -j TPROXY --on-port 12346 --tproxy-mark $UDP_MARK 2>/dev/null && echo "TPROXY=OK" || echo "TPROXY=NO"
            iptables -t mangle -F HBOX_TP_TEST 2>/dev/null
            iptables -t mangle -X HBOX_TP_TEST 2>/dev/null
            """.trimIndent(),
            6
        )
        return r.output.contains("TPROXY=OK")
    }

    /**
     * Reads current Wi-Fi client (STA) IP on wlan0 BEFORE starting SoftAP so we NEVER mistake home Wi-Fi for our Hotspot!
     */
    private fun getCurrentStaIp(): String {
        val r = su(
            """
            IW_INFO=${'$'}(iw dev wlan0 info 2>/dev/null)
            if echo "${'$'}IW_INFO" | grep -qi "type AP"; then
                exit 0
            fi
            # If wlan0 is connected to an upstream router (type managed or dumpsys CONNECTED)
            if echo "${'$'}IW_INFO" | grep -qi "type managed" || dumpsys wifi 2>/dev/null | grep -qi "state: CONNECTED/CONNECTED"; then
                ip -4 addr show dev wlan0 2>/dev/null | awk '/inet / {print ${'$'}2}' | cut -d/ -f1 | head -n1
            fi
            """.trimIndent(),
            4
        ).output.trim()
        return r.lines().firstOrNull { it.contains(".") }.orEmpty()
    }

    /**
     * Waits ONLY for a GENUINE Access Point (Hotspot) interface — NEVER fooled by old Wi-Fi Client (STA) IP!
     * Returns Triple(apIf, apIp, needsDhcp)
     */
    private fun waitForRealApInterface(oldStaIp: String, confirmedState13: Boolean, maxAttempts: Int = 10): Triple<String, String, Boolean> {
        var apNoIpIface = ""
        for (attempt in 1..maxAttempts) {
            val check = su(
                """
                for cand in ap0 swlan0 softap0 uap0 wlan1 wlan0; do
                    if [ -d "/sys/class/net/${'$'}cand" ]; then
                        IW_INFO=${'$'}(iw dev "${'$'}cand" info 2>/dev/null)
                        if echo "${'$'}IW_INFO" | grep -qi "type managed"; then
                            continue
                        fi
                        IP=${'$'}(ip -4 addr show dev "${'$'}cand" 2>/dev/null | awk '/inet / {print ${'$'}2}' | cut -d/ -f1 | head -n1)
                        # Reject old home Wi-Fi STA IP unconditionally!
                        if [ -n "$oldStaIp" ] && [ "${'$'}IP" = "$oldStaIp" ] && [ "${'$'}cand" = "wlan0" ]; then
                            continue
                        fi
                        IS_AP="0"
                        if echo "${'$'}IW_INFO" | grep -qi "type AP"; then
                            IS_AP="1"
                        elif [ "${'$'}cand" != "wlan0" ]; then
                            IS_AP="1"
                        elif [ "${if (confirmedState13) "1" else "0"}" = "1" ]; then
                            IS_AP="1"
                        elif pgrep -f hbox_hostapd.conf >/dev/null 2>&1 || dumpsys wifi 2>/dev/null | grep -qiE "curState=StartedState|WifiApState: 13|mWifiApState=13|AP_STATE_ENABLED|ActiveSoftAp"; then
                            IS_AP="1"
                        fi
                        if [ "${'$'}IS_AP" = "1" ]; then
                            if [ -n "${'$'}IP" ]; then
                                echo "AP_READY=${'$'}cand=${'$'}IP"
                                exit 0
                            else
                                echo "AP_NOIP=${'$'}cand"
                            fi
                        fi
                    fi
                done
                """.trimIndent(),
                5
            ).output.trim()

            val readyLine = check.lines().firstOrNull { it.startsWith("AP_READY=") }
            if (readyLine != null) {
                val p = readyLine.removePrefix("AP_READY=").split("=")
                if (p.size >= 2 && p[0].isNotBlank() && p[1].isNotBlank()) {
                    return Triple(p[0].trim(), p[1].trim(), false)
                }
            }
            val noIpLine = check.lines().firstOrNull { it.startsWith("AP_NOIP=") }
            if (noIpLine != null) {
                apNoIpIface = noIpLine.removePrefix("AP_NOIP=").trim()
            }
            Thread.sleep(500)
        }
        if (apNoIpIface.isNotBlank()) {
            return Triple(apNoIpIface, "", true)
        }
        return Triple("", "", false)
    }

    private fun startDnsmasqOnAp(apIf: String, apIp: String = "192.168.43.1") {
        su(
            """
            ip link set "$apIf" up >/dev/null 2>&1
            ip addr flush dev "$apIf" >/dev/null 2>&1
            ip addr add $apIp/24 dev "$apIf" >/dev/null 2>&1
            pkill -f hbox_dnsmasq.pid >/dev/null 2>&1
            DNSMASQ_BIN=${'$'}(command -v dnsmasq 2>/dev/null)
            [ -z "${'$'}DNSMASQ_BIN" ] && [ -x /system/bin/dnsmasq ] && DNSMASQ_BIN=/system/bin/dnsmasq
            [ -z "${'$'}DNSMASQ_BIN" ] && [ -x /vendor/bin/dnsmasq ] && DNSMASQ_BIN=/vendor/bin/dnsmasq
            if [ -n "${'$'}DNSMASQ_BIN" ]; then
                nohup "${'$'}DNSMASQ_BIN" --interface="$apIf" --bind-interfaces --dhcp-range=192.168.43.10,192.168.43.200,24h --dhcp-option=3,$apIp --dhcp-option=6,$apIp --pid-file=/data/local/tmp/hbox_dnsmasq.pid </dev/null >/dev/null 2>&1 &
            fi
            """.trimIndent(),
            8
        )
    }

    private fun detectActualBand(apIf: String, requestedBand: String): String {
        val iwOut = su("iw dev $apIf info 2>/dev/null | grep -i channel", 4).output.trim()
        val freqMatch = Regex("""\((\d{4})\s*MHz\)""").find(iwOut)
        val chMatch = Regex("""channel\s+(\d+)""", RegexOption.IGNORE_CASE).find(iwOut)
        val freq = freqMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val ch = chMatch?.groupValues?.getOrNull(1)
        if (freq != null) {
            return if (freq >= 5000) "5 GHz (CH ${ch ?: "?"} • ${freq}MHz)" else "2.4 GHz (CH ${ch ?: "?"} • ${freq}MHz)"
        }
        return if (requestedBand == "5ghz") "5 GHz" else "2.4 GHz"
    }

    private fun trySoftApCommands(
        commands: List<Pair<String, String>>,
        oldStaIp: String
    ): Triple<String, String, String> {
        var lastErr = ""
        for ((label, cmd) in commands) {
            val res = su(cmd, 12)
            val out = res.output.trim()
            val hasState14 = out.contains("state: 14", true) || out.contains("failed", true) || (out.contains("failure reason:", true) && !out.contains("failure reason: 0", true))
            val hasState13 = out.contains("state: 13", true) || out.contains("state: 12", true)
            val errLike = hasState14 ||
                out.contains("Unknown", true) ||
                out.contains("Invalid", true) ||
                out.contains("Exception", true) ||
                out.contains("Error", true) ||
                out.contains("Usage:", true) ||
                out.contains("not found", true)

            if (res.code == 0 && !errLike) {
                val (foundIf, foundIp, needsDhcp) = waitForRealApInterface(oldStaIp, hasState13, maxAttempts = 10)
                if (foundIf.isNotEmpty()) {
                    if (needsDhcp || foundIp.isBlank()) {
                        startDnsmasqOnAp(foundIf, "192.168.43.1")
                        return Triple(foundIf, "192.168.43.1", "$label+DHCP")
                    }
                    return Triple(foundIf, foundIp, label)
                }
            } else if (out.isNotBlank()) {
                lastErr = out.lines().firstOrNull { it.isNotBlank() }.orEmpty()
            }
            su("cmd wifi stop-softap >/dev/null 2>&1", 5)
            Thread.sleep(1600)
        }
        return Triple("", "", lastErr)
    }

    /**
     * PRO MAX v6 HAL-Safe Real-AP Hotspot Engine:
     * - NEVER kills Android's vendor/bin/hw/hostapd HAL service (which caused `state: 14 failure reason: 0`!).
     * - Clears any forced country code (`cmd wifi force-country-code disabled`).
     * - Cleanly runs `cmd wifi start-softap` with safe parameter order & 1.6s HAL cooldown.
     * - If initial pass fails, performs a clean Wi-Fi state recovery cycle (enable/disable) and retries.
     * - Only uses standalone `hostapd` if the binary actually supports `-B` (not HIDL HAL).
     */
    fun startHotspot(
        ssid: String,
        password: String,
        band: String,
        channel: Int,
        hidden: Boolean,
        log: (String) -> Unit
    ): HotspotResult {
        val safeSsid = ssid.replace("\"", "").ifBlank { "HBox-5G" }
        val safePass = password.replace("\"", "").let { if (it.length >= 8) it else "12345678" }

        // STEP 1: HAL-SAFE preparation — NEVER `killall hostapd` or `svc wifi disable` here!
        su(
            """
            cmd wifi force-country-code disabled >/dev/null 2>&1
            cmd wifi stop-softap >/dev/null 2>&1
            pkill -f hbox_hostapd.conf >/dev/null 2>&1
            pkill -f hbox_dnsmasq.pid >/dev/null 2>&1
            """.trimIndent(),
            6
        )
        Thread.sleep(1500)

        val oldStaIp = getCurrentStaIp()
        val want5g = band == "5ghz" || band == "auto"

        // Build clean command list — NO `-l 36` first because TV Box drivers reject explicit channel params!
        val commands = mutableListOf<Pair<String, String>>()
        if (want5g) {
            if (hidden) {
                commands.add("5GHz-Hidden" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 5 -x 2>&1")
            }
            commands.add("5GHz" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 5 2>&1")
        }
        if (hidden) {
            commands.add("2.4GHz-Hidden" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 2 -x 2>&1")
        }
        commands.add("2.4GHz" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 2 2>&1")
        commands.add("SoftAP-Native" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" 2>&1")

        // PASS 1: Direct HAL-safe SoftAP (exact proven v2.4 path + 5GHz first!)
        var (apIf, apIp, usedLabel) = trySoftApCommands(commands, oldStaIp)

        // PASS 2: If Pass 1 failed (e.g., Wi-Fi STA holding chip OR Wi-Fi module powered off), do clean HAL recovery!
        if (apIf.isEmpty()) {
            log("ℹ إعادة تهيئة نظيفة لوحدة الواي فاي ($usedLabel)...")
            // Sub-pass 2A: Disable Wi-Fi client cleanly, wait 3s for full HAL transition, then try simple SoftAP
            su("cmd wifi set-wifi-enabled disabled >/dev/null 2>&1", 6)
            Thread.sleep(3000)
            val simpleCmds = mutableListOf<Pair<String, String>>()
            if (want5g) simpleCmds.add("5GHz-Rec" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 5 2>&1")
            simpleCmds.add("2.4GHz-Rec" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 2 2>&1")
            simpleCmds.add("Native-Rec" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" 2>&1")
            val r2a = trySoftApCommands(simpleCmds, "")
            apIf = r2a.first; apIp = r2a.second; usedLabel = r2a.third
        }

        if (apIf.isEmpty()) {
            // Sub-pass 2B: Some TV Boxes unload the Wi-Fi kernel module when disabled — enable Wi-Fi to load driver, then start SoftAP!
            su("cmd wifi set-wifi-enabled enabled >/dev/null 2>&1", 6)
            Thread.sleep(3000)
            val freshStaIp = getCurrentStaIp()
            val simpleCmds = mutableListOf<Pair<String, String>>()
            if (want5g) simpleCmds.add("5GHz-Wake" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" -b 5 2>&1")
            simpleCmds.add("Native-Wake" to "cmd wifi start-softap \"$safeSsid\" wpa2 \"$safePass\" 2>&1")
            val r2b = trySoftApCommands(simpleCmds, freshStaIp)
            apIf = r2b.first; apIp = r2b.second; usedLabel = r2b.third
        }

        // PASS 3: True standalone hostapd ONLY (skip HIDL /vendor/bin/hw/hostapd which doesn't support -B)
        if (apIf.isEmpty()) {
            val lastErr = usedLabel
            log("ℹ محاولة hostapd المستقل ($lastErr)...")
            val ch2 = if (channel in 1..11) channel else 6
            val hConf2 = """
                interface=wlan0
                driver=nl80211
                ssid=$safeSsid
                ignore_broadcast_ssid=${if (hidden) 1 else 0}
                hw_mode=g
                channel=$ch2
                ieee80211n=1
                wmm_enabled=1
                wpa=2
                wpa_passphrase=$safePass
                wpa_key_mgmt=WPA-PSK
                rsn_pairwise=CCMP
            """.trimIndent()

            val hRes = su(
                """
                HOSTAPD_BIN=""
                for p in /system/bin/hostapd /vendor/bin/hostapd; do
                    if [ -x "${'$'}p" ] && "${'$'}p" -h 2>&1 | grep -q -- "-B"; then
                        HOSTAPD_BIN="${'$'}p"
                        break
                    fi
                done
                if [ -z "${'$'}HOSTAPD_BIN" ]; then
                    echo "NO_STANDALONE_HOSTAPD"
                    exit 1
                fi
                cmd wifi set-wifi-enabled disabled >/dev/null 2>&1
                sleep 2
                cat << 'EOF' > $HOSTAPD_CFG
$hConf2
EOF
                chmod 644 $HOSTAPD_CFG
                ip link set wlan0 up >/dev/null 2>&1
                ip addr flush dev wlan0 >/dev/null 2>&1
                ip addr add 192.168.43.1/24 dev wlan0 >/dev/null 2>&1
                nohup "${'$'}HOSTAPD_BIN" -B $HOSTAPD_CFG </dev/null >/data/local/tmp/hbox_hostapd.log 2>&1 &
                sleep 2
                if pgrep -f hbox_hostapd.conf >/dev/null 2>&1; then
                    echo "HOSTAPD_OK"
                else
                    echo "HOSTAPD_FAIL:"
                    tail -n 3 /data/local/tmp/hbox_hostapd.log 2>/dev/null
                fi
                """.trimIndent(),
                12
            )
            if (hRes.output.contains("HOSTAPD_OK")) {
                startDnsmasqOnAp("wlan0", "192.168.43.1")
                apIf = "wlan0"
                apIp = "192.168.43.1"
                usedLabel = "hostapd-2.4GHz"
            } else if (hRes.output.contains("HOSTAPD_FAIL")) {
                log("⚠ فشل hostapd: ${hRes.output.substringAfter("HOSTAPD_FAIL:").trim()}")
            }
        }

        if (apIf.isNotEmpty()) {
            applyProMaxStabilityTweaks(apIf)
            val actualBand = detectActualBand(apIf, band)
            val hidTag = if (hidden) " • مخفية" else ""
            log("✅ تم تشغيل بث الواي فاي الحقيقي ($safeSsid$hidTag) [$usedLabel] | $actualBand | $apIf ($apIp)")
            if (band == "5ghz" && actualBand.startsWith("2.4")) {
                log("ℹ شريحة الواي فاي اشتغلت على 2.4GHz تلقائياً لأن الدرايفر لا يدعم 5GHz AP")
            }
            return HotspotResult(apIf, apIp, actualBand)
        }

        log("❌ تعذّر تشغيل البث — جرّب زر (إعادة تشغيل البوكس) لتنشيط كارت الواي فاي من الصفر")
        return HotspotResult("", "", "")
    }

    fun clearFirewallRules() {
        su(
            """
            while iptables -t nat -D PREROUTING -j HBOX_PRE 2>/dev/null; do :; done
            for cand in wlan0 wlan1 ap0 swlan0 softap0; do
                while iptables -t nat -D PREROUTING -i ${'$'}cand -j HBOX_PRE 2>/dev/null; do :; done
                while iptables -t mangle -D PREROUTING -i ${'$'}cand -p udp -j HBOX_UDP 2>/dev/null; do :; done
                while iptables -t mangle -D PREROUTING -i ${'$'}cand -j HBOX_UDP 2>/dev/null; do :; done
            done
            while iptables -t nat -D OUTPUT -j HBOX_OUT 2>/dev/null; do :; done
            while iptables -D INPUT -j HBOX_IN 2>/dev/null; do :; done
            while iptables -D FORWARD -j HBOX_FWD 2>/dev/null; do :; done
            while iptables -t mangle -D FORWARD -j HBOX_MSS 2>/dev/null; do :; done
            while iptables -t mangle -D PREROUTING -j HBOX_UDP 2>/dev/null; do :; done

            iptables -t nat -F HBOX_PRE 2>/dev/null; iptables -t nat -X HBOX_PRE 2>/dev/null
            iptables -t nat -F HBOX_OUT 2>/dev/null; iptables -t nat -X HBOX_OUT 2>/dev/null
            iptables -t mangle -F HBOX_UDP 2>/dev/null; iptables -t mangle -X HBOX_UDP 2>/dev/null
            iptables -t mangle -F HBOX_MSS 2>/dev/null; iptables -t mangle -X HBOX_MSS 2>/dev/null
            iptables -F HBOX_IN 2>/dev/null; iptables -X HBOX_IN 2>/dev/null
            iptables -F HBOX_FWD 2>/dev/null; iptables -X HBOX_FWD 2>/dev/null
            while iptables -D FORWARD -j HBOX_BLOCK 2>/dev/null; do :; done
            iptables -F HBOX_BLOCK 2>/dev/null; iptables -X HBOX_BLOCK 2>/dev/null
            iptables -t nat -D POSTROUTING -o hbox0 -j MASQUERADE 2>/dev/null

            for prio in 9900 9901 9902 10040 10050; do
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

    fun applyBlockedDevicesRules(ctx: Context, apIf: String) {
        val blocked = Prefs.getBlockedMacs(ctx)
        val macRules = blocked.joinToString("\n") { mac ->
            "iptables -A HBOX_BLOCK -i $apIf -m mac --mac-source $mac -j DROP 2>/dev/null"
        }
        val cmd = """
            while iptables -D FORWARD -j HBOX_BLOCK 2>/dev/null; do :; done
            iptables -N HBOX_BLOCK 2>/dev/null || iptables -F HBOX_BLOCK
            $macRules
            if [ -n "$macRules" ]; then
                iptables -I FORWARD 1 -j HBOX_BLOCK
            fi
        """.trimIndent()
        su(cmd, 8)
    }

    /**
     * Keeps Web Admin Control Panel (8080 & http://hbox.local -> 8080) 100% reachable
     * even when VPN is stopped (standby) or waiting for LAN!
     */
    fun ensureAdminAccessFirewall(apIf: String, apIp: String, lanIf: String = "eth0") {
        val safeApIp = apIp.ifBlank { "192.168.43.1" }
        val safeApIf = apIf.ifBlank { "wlan0" }
        val safeLanIf = lanIf.ifBlank { "eth0" }
        val cmd = """
            iptables -N HBOX_IN 2>/dev/null || iptables -F HBOX_IN
            iptables -A HBOX_IN -i $safeApIf -p tcp --dport $WEB_PORT -j ACCEPT
            iptables -A HBOX_IN -i $safeLanIf -p tcp --dport $WEB_PORT -j ACCEPT
            iptables -A HBOX_IN -i $safeApIf -p tcp --dport 80 -j ACCEPT
            iptables -A HBOX_IN -i $safeApIf -p udp --dport 67:68 -j ACCEPT
            while iptables -D INPUT -j HBOX_IN 2>/dev/null; do :; done
            iptables -I INPUT 1 -j HBOX_IN

            iptables -t nat -N HBOX_PRE 2>/dev/null || iptables -t nat -F HBOX_PRE
            iptables -t nat -A HBOX_PRE -d $safeApIp -p tcp --dport 80 -j REDIRECT --to-ports $WEB_PORT
            iptables -t nat -A HBOX_PRE -d $safeApIp -p tcp --dport $WEB_PORT -j RETURN
            while iptables -t nat -D PREROUTING -i $safeApIf -j HBOX_PRE 2>/dev/null; do :; done
            iptables -t nat -I PREROUTING 1 -i $safeApIf -j HBOX_PRE
        """.trimIndent()
        su(cmd, 8)
    }

    /**
     * Stops ONLY Xray + tun2socks + VPN routing rules while KEEPING the 5GHz Wi-Fi Hotspot
     * and Browser Admin Panel (port 8080) 100% ALIVE so you never lose remote access!
     */
    fun stopVpnOnly(ctx: Context, apIf: String, apIp: String, lanIf: String, log: (String) -> Unit) {
        clearFirewallRules()
        su(
            """
            pkill -f hbox_xray_config.json >/dev/null 2>&1
            killall libxray.so hbox_xray >/dev/null 2>&1
            pkill -f hbox0 >/dev/null 2>&1
            killall libtun2socks.so hbox_tun2socks >/dev/null 2>&1
            """.trimIndent(),
            8
        )
        ensureAdminAccessFirewall(apIf, apIp, lanIf)
        applyBlockedDevicesRules(ctx, apIf.ifBlank { "wlan0" })
        log("⏸ تم إيقاف الـ VPN فقط — شبكة البث ($apIf) ولوحة التحكم بالمتصفح (8080) ما زالتا شغالتين!")
    }

    fun pullHboxFromDownload(ctx: Context, log: (String) -> Unit): JSONObject {
        val findRes = su("ls -t /sdcard/Download/*.hbox /storage/emulated/0/Download/*.hbox 2>/dev/null | head -n1", 6)
        val path = findRes.output.trim()
        if (path.isEmpty()) {
            log("⚠ لا يوجد ملف .hbox داخل مجلد Download")
            return JSONObject().put("ok", false).put("error", "لا يوجد ملف .hbox داخل مجلد Download")
        }
        val content = su("cat \"$path\"", 6).output.trim()
        return try {
            val dec = CryptoHbox.decrypt(content)
            val entry = Prefs.addOrUpdateServer(ctx, dec)
            val fname = File(path).name
            log("✓ تم سحب وفك تشفير الملف: $fname")
            JSONObject().put("ok", true).put("file", fname).put("uri", dec).put("server", entry)
        } catch (e: Exception) {
            log("❌ خطأ بفك التشفير: ${e.message}")
            JSONObject().put("ok", false).put("error", e.message ?: "خطأ بفك التشفير")
        }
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
            pkill -f hbox_hostapd.conf >/dev/null 2>&1; pkill -f hbox_dnsmasq.pid >/dev/null 2>&1
            """.trimIndent(),
            10
        )
        log("⏹ تم إيقاف الراوتر ونواة Xray ونفق الألعاب وتنظيف قواعد التوجيه")
    }

    /**
     * Surgical VPN + Firewall activation WITHOUT restarting the Wi-Fi hotspot!
     * Allows instant server switching from the phone browser with ZERO Wi-Fi disconnect for T6G!
     */
    fun activateVpnStack(
        ctx: Context,
        lanIf: String,
        lanIp: String,
        apIf: String,
        apIp: String,
        actualBand: String,
        log: (String) -> Unit
    ): ActiveSession? {
        clearFirewallRules()
        su("pkill -f hbox_xray_config.json >/dev/null 2>&1; killall libxray.so hbox_xray libtun2socks.so hbox_tun2socks >/dev/null 2>&1", 6)

        val ttl = Prefs.getTtl(ctx)
        val ssid = Prefs.getSsid(ctx)
        val mode = Prefs.getVpnMode(ctx)
        val enableGameUdp = Prefs.getGameUdp(ctx)

        applyTtl(ttl, log)

        // Always allow Web Admin Control Panel (8080 & port 80 -> 8080) from both AP (T6G) and LAN!
        val webAllowRules = """
            iptables -N HBOX_IN 2>/dev/null || iptables -F HBOX_IN
            iptables -A HBOX_IN -i $apIf -p tcp --dport $WEB_PORT -j ACCEPT
            iptables -A HBOX_IN -i $lanIf -p tcp --dport $WEB_PORT -j ACCEPT
            iptables -A HBOX_IN -i $apIf -p tcp --dport 80 -j ACCEPT
            iptables -A HBOX_IN -i $apIf -p tcp --dport 12345 -j ACCEPT
            iptables -A HBOX_IN -i $apIf -p udp --dport 1053 -j ACCEPT
            iptables -A HBOX_IN -i $apIf -p tcp --dport 1053 -j ACCEPT
            iptables -A HBOX_IN -i $apIf -p udp --dport 12346 -j ACCEPT
            iptables -A HBOX_IN -i $apIf -p udp --dport 67:68 -j ACCEPT
            iptables -I INPUT 1 -j HBOX_IN

            # Clamp TCP MSS on FORWARD to prevent double-NAT stalls behind T6G!
            iptables -t mangle -N HBOX_MSS 2>/dev/null || iptables -t mangle -F HBOX_MSS
            iptables -t mangle -A HBOX_MSS -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
            iptables -t mangle -I FORWARD 1 -j HBOX_MSS
        """.trimIndent()

        when (mode) {
            "vless" -> {
                val rawUri = Prefs.getVlessUri(ctx)
                if (rawUri.isBlank()) {
                    log("❌ لا يوجد رابط سيرفر (VLESS / VMess / Trojan)!")
                    return null
                }

                val parsed = try {
                    VlessParser.parseMeta(rawUri)
                } catch (e: Exception) {
                    log("❌ خطأ في صيغة الرابط: ${e.message}")
                    return null
                }

                val xrayBin = prepareNativeBinary(ctx, "libxray.so", XRAY_TMP_BIN, "version")
                if (xrayBin == null) {
                    log("❌ نواة Xray غير موجودة (${Build.SUPPORTED_ABIS.joinToString()})")
                    return null
                }

                val verOut = su("\"$xrayBin\" version 2>&1 | head -n1", 5).output.trim()
                log("✓ نواة Xray: $verOut")

                val serverIps = resolveServerIpv4(parsed.address, log)

                val tunBin = if (enableGameUdp) prepareNativeBinary(ctx, "libtun2socks.so", TUN_TMP_BIN, "-version") else null
                val fallbackTproxy = enableGameUdp && (tunBin == null) && checkKernelTproxySupport()

                val configJson = VlessParser.buildXrayConfig(
                    rawUri = rawUri,
                    resolvedServerIp = serverIps.firstOrNull(),
                    apIp = apIp.ifBlank { "192.168.43.1" },
                    enableUdpTproxy = fallbackTproxy
                )
                val cfgFile = File(ctx.cacheDir, "hbox_xray_config.json")
                cfgFile.writeText(configJson, Charsets.UTF_8)

                // Launch Xray with tuned Go GC + high file descriptor limit for T6G multi-client load!
                su(
                    """
                    cp "${cfgFile.absolutePath}" $XRAY_CFG
                    chmod 644 $XRAY_CFG
                    rm -f $XRAY_LOG
                    ulimit -n 16384 2>/dev/null
                    GOGC=40 GOMEMLIMIT=180MiB nohup "$xrayBin" run -c $XRAY_CFG </dev/null > $XRAY_LOG 2>&1 &
                    """.trimIndent(),
                    8
                )

                Thread.sleep(1400)
                val xrayLogContent = su("cat $XRAY_LOG 2>/dev/null", 5).output.trim()

                if (!isXrayAlive() || xrayLogContent.contains("Failed to start", ignoreCase = true)) {
                    log("❌ تعذر تشغيل نواة Xray:")
                    if (xrayLogContent.isNotEmpty()) log(xrayLogContent)
                    return null
                }

                log("✓ النواة تعمل بنجاح (${parsed.protocol.uppercase()} | بورت ${parsed.port} | ${parsed.security.uppercase()} | ${parsed.type.uppercase()})")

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
                val safeApIp = apIp.ifBlank { "192.168.43.1" }

                val fwScript = """
                    $webAllowRules

                    # Hotspot clients (PREROUTING on $apIf)
                    iptables -t nat -N HBOX_PRE 2>/dev/null || iptables -t nat -F HBOX_PRE
                    # Redirect http://hbox.local (port 80 to TV Box AP IP) -> Web Admin Panel 8080!
                    iptables -t nat -A HBOX_PRE -d $safeApIp -p tcp --dport 80 -j REDIRECT --to-ports $WEB_PORT
                    iptables -t nat -A HBOX_PRE -d $safeApIp -p tcp --dport $WEB_PORT -j RETURN
                    # Redirect client DNS to Xray DNS-over-TCP (port 1053)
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

                    # Drop QUIC UDP 443 so browsers use fast TCP
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -p udp --dport 443 -j DROP
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD

                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                """.trimIndent()
                su(fwScript, 12)

                // Full Game UDP Tunnel (strictly isolated from TCP!)
                var activeUdpMethod = "none"
                if (enableGameUdp) {
                    if (tunBin != null) {
                        val startTunScript = """
                            mkdir -p /dev/net
                            if [ ! -e /dev/net/tun ] && [ -e /dev/tun ]; then ln -sf /dev/tun /dev/net/tun; fi
                            rm -f $TUN_LOG
                            ulimit -n 16384 2>/dev/null
                            GOGC=40 GOMEMLIMIT=90MiB nohup "$tunBin" -device tun://hbox0 -proxy socks5://127.0.0.1:10808 -mtu 1400 -udp-timeout 30s -loglevel warning </dev/null > $TUN_LOG 2>&1 &
                        """.trimIndent()
                        su(startTunScript, 8)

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

                                AP_SUBNET=${'$'}(ip -4 route show table all dev "$apIf" proto kernel 2>/dev/null | awk '{print ${'$'}1}' | grep '/' | head -n1)
                                ip route flush table 101 2>/dev/null
                                if [ -n "${'$'}AP_SUBNET" ]; then
                                    ip route replace "${'$'}AP_SUBNET" dev "$apIf" table 101
                                fi
                                ip route replace default dev hbox0 table 101

                                iptables -t mangle -N HBOX_UDP 2>/dev/null || iptables -t mangle -F HBOX_UDP
                                iptables -t mangle -A HBOX_UDP -p udp --dport 53 -j RETURN
                                iptables -t mangle -A HBOX_UDP -p udp --dport 67:68 -j RETURN
                                iptables -t mangle -A HBOX_UDP -p udp --dport 443 -j RETURN
                                for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4 255.255.255.255/32; do
                                    iptables -t mangle -A HBOX_UDP -d ${'$'}net -j RETURN
                                done
                                $bypassServerUdp
                                iptables -t mangle -A HBOX_UDP -p udp -j MARK --set-xmark $UDP_MARK
                                iptables -t mangle -A PREROUTING -i $apIf -p udp -j HBOX_UDP

                                ip rule add iif $apIf fwmark $UDP_MARK lookup 101 priority 9900
                                if [ -n "${'$'}AP_SUBNET" ]; then
                                    ip rule add iif hbox0 to "${'$'}AP_SUBNET" lookup 101 priority 9901
                                fi

                                iptables -I HBOX_FWD 2 -i $apIf -o hbox0 -j ACCEPT
                                iptables -I HBOX_FWD 3 -i hbox0 -o $apIf -j ACCEPT
                                iptables -t nat -C POSTROUTING -o hbox0 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o hbox0 -j MASQUERADE
                            """.trimIndent()
                            su(tunRouteScript, 10)
                            activeUdpMethod = "tun2socks"
                            log("🎮 نفق الألعاب UDP (ببجي/مكالمات) يعمل عبر hbox0")
                        }
                    } else if (fallbackTproxy) {
                        val tproxyScript = """
                            sysctl -w net.ipv4.conf.all.route_localnet=1 >/dev/null 2>&1
                            sysctl -w net.ipv4.conf.$apIf.route_localnet=1 >/dev/null 2>&1
                            iptables -t mangle -N HBOX_UDP 2>/dev/null || iptables -t mangle -F HBOX_UDP
                            iptables -t mangle -A HBOX_UDP -p udp --dport 53 -j RETURN
                            iptables -t mangle -A HBOX_UDP -p udp --dport 67:68 -j RETURN
                            iptables -t mangle -A HBOX_UDP -p udp --dport 443 -j RETURN
                            for net in 0.0.0.0/8 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 240.0.0.0/4 255.255.255.255/32; do
                                iptables -t mangle -A HBOX_UDP -d ${'$'}net -j RETURN
                            done
                            $bypassServerUdp
                            iptables -t mangle -A HBOX_UDP -p udp -j TPROXY --on-port 12346 --tproxy-mark $UDP_MARK
                            iptables -t mangle -A PREROUTING -i $apIf -p udp -j HBOX_UDP
                            ip route replace local 0.0.0.0/0 dev lo table 100
                            ip rule add iif $apIf fwmark $UDP_MARK table 100 priority 9900
                        """.trimIndent()
                        su(tproxyScript, 10)
                        activeUdpMethod = "tproxy"
                        log("🎮 نفق الألعاب UDP يعمل عبر TPROXY")
                    }
                }

                log("🌐 لوحة التحكم بالمتصفح: http://hbox.local أو http://$safeApIp:$WEB_PORT (وعبر LAN: http://$lanIp:$WEB_PORT)")
                applyBlockedDevicesRules(ctx, apIf)
                log("✅ الراوتر يعمل 24/7 — الشبكة: $ssid ($actualBand) | TTL: $ttl")
                return ActiveSession(lanIf, lanIp, apIf, safeApIp, actualBand, mode, ttl, activeUdpMethod)
            }

            "tun0" -> {
                su(
                    """
                    $webAllowRules
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -o tun0 -j ACCEPT
                    iptables -A HBOX_FWD -i tun0 -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD
                    iptables -t nat -C POSTROUTING -o tun0 -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o tun0 -j MASQUERADE
                    ip rule add iif $apIf lookup tun0 priority 10050 2>/dev/null
                    """.trimIndent(),
                    8
                )
                applyBlockedDevicesRules(ctx, apIf)
                log("✅ تم توجيه البث ($apIf) عبر VPN خارجي (tun0)")
                return ActiveSession(lanIf, lanIp, apIf, apIp, actualBand, mode, ttl, "none")
            }

            else -> {
                su(
                    """
                    $webAllowRules
                    iptables -N HBOX_FWD 2>/dev/null || iptables -F HBOX_FWD
                    iptables -A HBOX_FWD -i $apIf -o $lanIf -j ACCEPT
                    iptables -A HBOX_FWD -i $lanIf -o $apIf -m state --state RELATED,ESTABLISHED -j ACCEPT
                    iptables -I FORWARD 1 -j HBOX_FWD
                    iptables -t nat -C POSTROUTING -o $lanIf -j MASQUERADE 2>/dev/null || iptables -t nat -A POSTROUTING -o $lanIf -j MASQUERADE
                    """.trimIndent(),
                    8
                )
                applyBlockedDevicesRules(ctx, apIf)
                log("✅ البث المباشر من الـ LAN ($lanIf) بدون VPN نشط")
                return ActiveSession(lanIf, lanIp, apIf, apIp, actualBand, mode, ttl, "none")
            }
        }
    }

    fun startRouter(ctx: Context, log: (String) -> Unit): ActiveSession? {
        if (!hasRoot()) {
            log("❌ صلاحية الروت (SU) غير متوفرة!")
            return null
        }

        installAutoStartPersistence(ctx, Prefs.getAutoBoot(ctx), log = log)

        val lan = detectAndPrepareLan(Prefs.getAutoLan(ctx), quiet = false, log = log)
        if (lan.ip.isBlank()) {
            log("⏳ الـ LAN لم يسحب IP بعد — بانتظار راوتر الشريحة...")
            return null
        }

        val hs = startHotspot(
            ssid = Prefs.getSsid(ctx),
            password = Prefs.getPassword(ctx),
            band = Prefs.getWifiBand(ctx),
            channel = Prefs.getWifiChannel(ctx),
            hidden = Prefs.getWifiHidden(ctx),
            log = log
        )
        if (hs.apIf.isBlank()) return null

        return activateVpnStack(ctx, lan.iface, lan.ip, hs.apIf, hs.apIp, hs.actualBand, log)
    }

    fun rebootTvBox(log: (String) -> Unit) {
        log("🔄 جاري إعادة تشغيل التيفي بوكس عن بُعد...")
        su("svc power reboot || reboot", 5)
    }

    private fun testSocks5Udp(): Long {
        val ctrl = Socket()
        var udp: DatagramSocket? = null
        return try {
            val t0 = System.currentTimeMillis()
            ctrl.connect(InetSocketAddress("127.0.0.1", 10808), 3000)
            ctrl.soTimeout = 4000
            val out = ctrl.getOutputStream()
            val inp = ctrl.getInputStream()

            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val gResp = ByteArray(2)
            if (inp.read(gResp) != 2 || gResp[0].toInt() != 5 || gResp[1].toInt() != 0) return -1L

            out.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()
            val uResp = ByteArray(10)
            if (inp.read(uResp) < 10 || uResp[1].toInt() != 0) return -1L
            val relayPort = ((uResp[8].toInt() and 0xFF) shl 8) or (uResp[9].toInt() and 0xFF)

            val dnsQuery = byteArrayOf(
                0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x06, 'g'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'g'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
                0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0x00,
                0x00, 0x01, 0x00, 0x01
            )
            val payload = byteArrayOf(0, 0, 0, 1, 8, 8, 8, 8, 0, 53) + dnsQuery
            udp = DatagramSocket()
            udp.soTimeout = 4000
            udp.send(DatagramPacket(payload, payload.size, InetAddress.getByName("127.0.0.1"), relayPort))

            val recvBuf = ByteArray(512)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            udp.receive(recvPkt)
            if (recvPkt.length > 12) System.currentTimeMillis() - t0 else -1L
        } catch (_: Exception) {
            -1L
        } finally {
            try { udp?.close() } catch (_: Exception) {}
            try { ctrl.close() } catch (_: Exception) {}
        }
    }

    fun testInternet(ctx: Context, log: (String) -> Unit): JSONObject {
        var tcpMs = -1L
        var udpMs = -1L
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
                tcpMs = ms
                log("🌐 فحص الإنترنت (TCP): ممتاز! (${ms}ms)")
            } else {
                log("⚠ فحص الإنترنت: استجابة HTTP $code")
            }
        } catch (e: Exception) {
            log("❌ فحص الإنترنت: فشل (${e.message})")
        }

        if (tcpMs > 0) {
            udpMs = testSocks5Udp()
            if (udpMs > 0) {
                log("🎮 فحص نفق الألعاب (UDP): ممتاز! (${udpMs}ms)")
            } else {
                log("⚠ فحص UDP عبر السيرفر لم يستجب")
            }
        }
        return JSONObject().put("tcpMs", tcpMs).put("udpMs", udpMs)
    }

    fun runDiagnostics(ctx: Context): String {
        val root = hasRoot()
        val nativeXray = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")
        val nativeTun = File(ctx.applicationInfo.nativeLibraryDir, "libtun2socks.so")
        val xrayVer = if (nativeXray.exists()) su("\"${nativeXray.absolutePath}\" version 2>&1 | head -n1", 5).output.trim() else "غير موجود"
        val tunOk = if (nativeTun.exists()) "✅ متوفر" else "❌ غير موجود"
        val info = su(
            """
            echo "Android: ${'$'}(getprop ro.build.version.release) (SDK ${'$'}(getprop ro.build.version.sdk)) | ABI: ${'$'}(getprop ro.product.cpu.abi)"
            echo "TTL: ${'$'}(cat /proc/sys/net/ipv4/ip_default_ttl 2>/dev/null) | SoftAP Timeout: ${'$'}(settings get global soft_ap_timeout_enabled 2>/dev/null)"
            echo "دعم 5GHz بالهاردوير:"
            iw list 2>/dev/null | grep -E "Band 2|5180 MHz|5745 MHz" | head -n3 || echo "  (غير متاح عبر iw)"
            echo "حالة كارت الواي فاي:"
            iw dev wlan0 info 2>/dev/null | grep -E "type|channel|ssid" || echo "  (غير متاح عبر iw)"
            echo "واجهات الشبكة:"
            ip -4 -o addr show 2>/dev/null | awk '{print "  - " ${'$'}2 ": " ${'$'}4}'
            """.trimIndent(),
            8
        ).output
        return buildString {
            val ab = getAutoBootStatus(ctx)
            appendLine("=== فحص PRO MAX v4 ===")
            appendLine("الإقلاع الذاتي: ${ab.optString("layersText")}")
            appendLine("الروت: ${if (root) "✅ متوفر" else "❌ غير متوفر"} | Xray: $xrayVer | tun2socks: $tunOk")
            appendLine("حالة الخدمة: ${RouterService.currentState} | لوحة المتصفح: شغالة على بورت $WEB_PORT")
            appendLine(info)
        }.trim()
    }
}
