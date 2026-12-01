package com.hpplay.btcompat

import android.os.Build
import com.hpplay.network.RootShell
import java.io.IOException

/**
 * 系统蓝牙栈移植（把 Wcast「蓝牙移植」那套流程搬进 Hplay）。
 *
 * 为什么需要它：CarLink / CarLife 在这类车机上连不上，根因常常不在手机端，而是车机自带的
 * Android 蓝牙栈（AOSP Bluetooth.apk + libbluetooth.so）把 BLE 广播、多路 HFP/A2DP 或
 * nFore（NF3303）模块的 SCO 通路裁掉了。Wcast 的独立工具做的就是把这套栈换成移植版：
 *
 *   1. 备份原厂 Bluetooth.apk / libbluetooth*.so / libAudioHfp.so / bt_nForeBluetooth.properties
 *   2. 重新挂载 /system 为可写，写入移植版三件套 + nFore 配置
 *   3. chown root:root、chmod 644、restorecon（不 restorecon 会被 SELinux 拒载）
 *   4. 清理 /data/system/packages.xml 里的**孤儿** <updated-package>（不清理会让 PMS 空指针、
 *      system_server 反复崩、车机开不了机）
 *   5. 重启车机生效
 *
 * 执行通道复用 [RootShell]：车机自带的 adbd 在回环口以 uid 0 监听，不需要 Magisk/su 也能拿到
 * root shell，拿不到时所有操作 fail-closed 并在界面上直说。
 *
 * 移植包来源（按顺序找，不把 15 MB 二进制塞进 Hplay 的 APK）：
 *   - /sdcard/Hplay/bt/bt_Bluetooth.apk（用户自己拷进去的）
 *   - 已安装的 Wcast 蓝牙移植应用（com.wcast.installer）APK 里的 assets/bt_*
 */
object BtStackManager {

    private const val TAG = "hplay-btstack"
    private const val WORK = "/data/local/tmp/hplay-bt"
    private const val PAYLOAD = "$WORK/payload"
    private const val BACKUP = "$WORK/backup"
    private const val WCAST_PKG = "com.wcast.installer"

    /** 移植包里必须齐的文件；缺任何一个都不动手。 */
    private val REQUIRED = listOf(
        "bt_Bluetooth.apk",
        "bt_libbluetooth.so",
        "bt_libbluetooth_jni.so",
        "bt_libAudioHfp.so",
    )

    data class Status(
        val channel: String = "未连接",
        val sdk: String = "?",
        val model: String = "?",
        val btApk: String = "",
        val btApkMd5: String = "",
        val libPath: String = "",
        val libMd5: String = "",
        val orphan: Int = 0,
        val ported: Boolean = false,
        val payloadDir: String = "",
        val payloadMissing: List<String> = emptyList(),
        val backups: Int = 0,
        val error: String? = null,
    ) {
        val ready: Boolean get() = error == null && channel != "未连接"
    }

    // ---- 基础 ----

    fun channel(): String = try {
        val port = RootShell.port()
        if (port > 0) "adb:$port" else "未连接"
    } catch (_: Throwable) {
        "未连接"
    }

    /** 跑一条命令；失败返回空串，绝不抛给调用方（UI 要能一直刷新）。 */
    fun sh(command: String): String = try {
        RootShell.run(command)
    } catch (error: IOException) {
        "ERR:${error.message}"
    } catch (error: Throwable) {
        "ERR:${error.message}"
    }

    private fun line(out: String): String =
        out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("ERR:") } ?: ""

    fun status(): Status = try {
        val ch = channel()
        if (ch == "未连接") {
            Status(channel = ch, error = "没有 adb/root 通道：本机 adbd 未监听回环口")
        } else {
            val sdk = line(sh("getprop ro.build.version.sdk")).ifEmpty { Build.VERSION.SDK_INT.toString() }
            val model = line(sh("getprop ro.product.model")).ifEmpty { Build.MODEL ?: "?" }
            val apk = line(
                sh(
                    "ls /system/priv-app/*Bluetooth*/*.apk /system/app/*Bluetooth*/*.apk " +
                        "/system/priv-app/Bluetooth/*.apk 2>/dev/null | head -1",
                ),
            )
            val apkMd5 = if (apk.isNotEmpty()) line(sh("md5sum '$apk' 2>/dev/null | cut -d' ' -f1")) else ""
            val lib = line(
                sh(
                    "ls /system/lib64/libbluetooth.so /vendor/lib64/libbluetooth.so " +
                        "/system/lib/libbluetooth.so 2>/dev/null | head -1",
                ),
            )
            val libMd5 = if (lib.isNotEmpty()) line(sh("md5sum '$lib' 2>/dev/null | cut -d' ' -f1")) else ""
            val orphan = line(
                sh("grep -c 'updated-package name=\"$WCAST_PKG\"' /data/system/packages.xml 2>/dev/null || echo 0"),
            ).toIntOrNull() ?: 0
            val payload = findPayload(quiet = true)
            val missing = REQUIRED.filter { !exists("$payload/$it") }
            val backupCount = line(sh("ls -1d $BACKUP/* 2>/dev/null | wc -l")).toIntOrNull() ?: 0
            val ported = payload.isNotEmpty() && missing.isEmpty() &&
                apkMd5.isNotEmpty() && apkMd5 == payloadMd5(payload, "bt_Bluetooth.apk")
            Status(
                channel = ch,
                sdk = sdk,
                model = model,
                btApk = apk,
                btApkMd5 = apkMd5,
                libPath = lib,
                libMd5 = libMd5,
                orphan = orphan,
                ported = ported,
                payloadDir = payload,
                payloadMissing = missing,
                backups = backupCount,
            )
        }
    } catch (error: Throwable) {
        Status(channel = channel(), error = error.message ?: error.javaClass.simpleName)
    }

    private fun exists(path: String): Boolean =
        line(sh("test -e '$path' && echo yes || echo no")) == "yes"

    private fun payloadMd5(dir: String, name: String): String =
        line(sh("md5sum '$dir/$name' 2>/dev/null | cut -d' ' -f1"))

    // ---- 移植包 ----

    /**
     * 定位（必要时解出）移植包，返回目录。找不到就返回空串，调用方据此提示用户。
     */
    fun findPayload(quiet: Boolean = false): String {
        sh("mkdir -p $PAYLOAD")
        // 1) 用户自己拷到 /sdcard/Hplay/bt 的
        if (exists("/sdcard/Hplay/bt/bt_Bluetooth.apk")) {
            sh("cp -f /sdcard/Hplay/bt/bt_* $PAYLOAD/ 2>/dev/null")
            if (REQUIRED.all { exists("$PAYLOAD/$it") }) return PAYLOAD
        }
        // 2) 已安装的 Wcast 蓝牙移植应用里的 assets
        if (exists("$PAYLOAD/bt_Bluetooth.apk") && REQUIRED.all { exists("$PAYLOAD/$it") }) return PAYLOAD
        val apkPath = line(sh("pm path $WCAST_PKG 2>/dev/null | head -1")).removePrefix("package:")
        if (apkPath.isNotEmpty()) {
            sh("cd $WORK && rm -rf assets && mkdir -p assets && unzip -o '$apkPath' 'assets/bt_*' -d assets >/dev/null 2>&1")
            sh("cp -f $WORK/assets/assets/bt_* $PAYLOAD/ 2>/dev/null")
            if (REQUIRED.all { exists("$PAYLOAD/$it") }) return PAYLOAD
        }
        if (!quiet) {
            sh("rm -rf $PAYLOAD")
        }
        return ""
    }

    // ---- 装机 ----

    /**
     * 备份原厂文件 + 写入移植版。返回执行日志；失败时日志里最后一行就是原因。
     * 这里故意不做 reboot：是否重启交给用户在界面上决定。
     */
    fun install(): List<String> {
        val log = mutableListOf<String>()
        fun step(text: String) = log.add(text)
        val payload = findPayload()
        if (payload.isEmpty()) {
            step("✗ 找不到移植包：请把 bt_Bluetooth.apk / bt_libbluetooth.so / bt_libbluetooth_jni.so / bt_libAudioHfp.so 放到 /sdcard/Hplay/bt/，或先装一次 Wcast 蓝牙移植应用")
            return log
        }
        step("✓ 移植包：$payload")

        val btApk = line(sh("ls /system/priv-app/*Bluetooth*/*.apk /system/app/*Bluetooth*/*.apk 2>/dev/null | head -1"))
        if (btApk.isEmpty()) {
            step("✗ 没找到系统 Bluetooth.apk，无法判断落点，已中止")
            return log
        }
        val btDir = btApk.substringBeforeLast('/')
        step("✓ 目标：$btApk")

        val stamp = line(sh("date +%Y%m%d-%H%M%S")).ifEmpty { "manual" }
        val bk = "$BACKUP/$stamp"
        sh("mkdir -p '$bk'")
        sh("cp -a '$btApk' '$bk/Bluetooth.apk' 2>/dev/null")
        for (name in listOf("libbluetooth.so", "libbluetooth_jni.so", "libAudioHfp.so")) {
            sh("cp -a /system/lib64/$name '$bk/$name' 2>/dev/null")
            sh("cp -a /vendor/lib64/$name '$bk/vendor_$name' 2>/dev/null")
        }
        sh("cp -a /vendor/etc/bt_nForeBluetooth.properties '$bk/bt_nForeBluetooth.properties' 2>/dev/null")
        val backedUp = exists("$bk/Bluetooth.apk")
        step(if (backedUp) "✓ 已备份原厂三件套 → $bk" else "! 备份未完成（原文件可能只读），继续但无法一键还原")

        val rw = remount(SystemRw.TARGETS)
        step(if (rw) "✓ /system 已挂成可写" else "✗ /system 无法挂成可写（dm-verity 未关 / 无 root），已中止")
        if (!rw) return log

        // APK
        sh("cp -f '$payload/bt_Bluetooth.apk' '$btApk'")
        val applied = installedApkMd5()
        val want = payloadMd5(payload, "bt_Bluetooth.apk")
        val apkOk = applied.isNotEmpty() && applied == want
        step(if (apkOk) "✓ Bluetooth.apk 已替换（md5 ${applied.take(12)}）" else "✗ Bluetooth.apk 写入校验失败（期望 ${want.take(12)}，实际 ${applied.take(12)}）")
        if (!apkOk) return log
        // libs
        for ((src, dst) in listOf(
            "bt_libbluetooth.so" to "/system/lib64/libbluetooth.so",
            "bt_libbluetooth_jni.so" to "/system/lib64/libbluetooth_jni.so",
            "bt_libAudioHfp.so" to "/system/lib64/libAudioHfp.so",
        )) {
            sh("cp -f '$payload/$src' '$dst'")
            sh("chown root:root '$dst' 2>/dev/null; chmod 644 '$dst'")
            sh("restorecon -RF '$dst' 2>/dev/null || restorecon '$dst' 2>/dev/null")
        }
        // 如果原厂库在 /vendor/lib64，一并覆盖（某些车机 dock 在 vendor）
        for ((src, name) in listOf(
            "bt_libbluetooth.so" to "libbluetooth.so",
            "bt_libbluetooth_jni.so" to "libbluetooth_jni.so",
            "bt_libAudioHfp.so" to "libAudioHfp.so",
        )) {
            if (exists("/vendor/lib64/$name")) {
                remount(listOf("/vendor"))
                sh("cp -f '$payload/$src' '/vendor/lib64/$name'")
                sh("chown root:root '/vendor/lib64/$name'; chmod 644 '/vendor/lib64/$name'")
                sh("restorecon -RF '/vendor/lib64/$name' 2>/dev/null")
                step("· 同时覆盖了 /vendor/lib64/$name")
            }
        }
        // nFore 配置（有就写，写不进去不算失败）
        if (exists("$payload/bt_nForeBluetooth.properties")) {
            remount(listOf("/vendor"))
            sh("cp -f '$payload/bt_nForeBluetooth.properties' /vendor/etc/bt_nForeBluetooth.properties 2>/dev/null")
            sh("chown root:root /vendor/etc/bt_nForeBluetooth.properties 2>/dev/null; chmod 644 /vendor/etc/bt_nForeBluetooth.properties 2>/dev/null")
            sh("restorecon -RF /vendor/etc/bt_nForeBluetooth.properties 2>/dev/null")
            step("· nFore 配置已写入（若 /vendor 只读则跳过）")
        }
        sh("chown root:root '$btApk'; chmod 644 '$btApk'; restorecon -RF '$btDir' 2>/dev/null")
        sh("sync")

        // 孤儿记录：必须在重启前清掉，否则 PMS 空指针会让车机起不来
        val orphanFix = fixOrphanRecords()
        step(orphanFix)

        step("✓ 写入完成；请重启车机生效")
        return log
    }

    /** 写完之后 /system 上那个 APK 的 md5，用来在界面上判断是否真的换成功了。 */
    fun installedApkMd5(): String {
        val btApk = line(sh("ls /system/priv-app/*Bluetooth*/*.apk /system/app/*Bluetooth*/*.apk 2>/dev/null | head -1"))
        return if (btApk.isEmpty()) "" else line(sh("md5sum '$btApk' 2>/dev/null | cut -d' ' -f1"))
    }

    private fun btDirOf(path: String): String = path.substringBeforeLast('/')

    private fun remount(targets: List<String>): Boolean {
        for (target in targets) {
            sh("mount -o rw,remount '$target' 2>/dev/null")
            sh("mount -o rw,remount -t auto '$target' '$target' 2>/dev/null")
            if (line(sh("touch '$target/.hplay_rw_probe' 2>/dev/null && echo yes || echo no")) == "yes") {
                sh("rm -f '$target/.hplay_rw_probe'")
                return true
            }
        }
        return false
    }

    private object SystemRw {
        val TARGETS = listOf("/system", "/")
    }

    /**
     * 清 packages.xml 里的孤儿 <updated-package> 块。
     *
     * 判据只看 `updated-package name="com.wcast.installer"` 这个块本身，不能按包名出现次数判断
     * （正常 <package> 和 <shared-user> 里也会出现包名，按次数会永远误报）。
     */
    fun fixOrphanRecords(): String {
        val xml = "/data/system/packages.xml"
        if (!exists(xml)) return "· 没有 packages.xml，跳过孤儿清理"
        val before = line(sh("grep -c 'updated-package name=\"$WCAST_PKG\"' $xml 2>/dev/null || echo 0")).toIntOrNull() ?: 0
        if (before == 0) return "✓ packages.xml 无孤儿记录"
        val script = "$WORK/fixpkg.sh"
        sh("cat > $script <<'EOF'\n" + FIXPKG_SCRIPT + "\nEOF")
        sh("chmod 755 $script")
        val out = sh("sh $script 2>&1")
        val ok = out.contains("FIXPKG:OK")
        return if (ok) "✓ 已清理 $before 条孤儿记录" else "✗ 孤儿记录清理失败：${out.take(120)}"
    }

    // ---- 还原 ----

    fun restore(): List<String> {
        val log = mutableListOf<String>()
        val latest = line(sh("ls -1d $BACKUP/* 2>/dev/null | sort | tail -1"))
        if (latest.isEmpty()) {
            log.add("✗ 没有备份可用：Hplay 没在这台车机上装过移植包")
            return log
        }
        log.add("✓ 使用备份：$latest")
        if (!remount(SystemRw.TARGETS)) {
            log.add("✗ /system 无法挂成可写，已中止")
            return log
        }
        val btApk = line(sh("ls /system/priv-app/*Bluetooth*/*.apk /system/app/*Bluetooth*/*.apk 2>/dev/null | head -1"))
        if (btApk.isNotEmpty() && exists("$latest/Bluetooth.apk")) {
            sh("cp -f '$latest/Bluetooth.apk' '$btApk'")
            sh("chown root:root '$btApk'; chmod 644 '$btApk'; restorecon -RF '${btDirOf(btApk)}' 2>/dev/null")
            log.add("✓ Bluetooth.apk 已还原")
        }
        for (name in listOf("libbluetooth.so", "libbluetooth_jni.so", "libAudioHfp.so")) {
            if (exists("$latest/$name")) {
                sh("cp -f '$latest/$name' '/system/lib64/$name'")
                sh("chown root:root '/system/lib64/$name'; chmod 644 '/system/lib64/$name'; restorecon -RF '/system/lib64/$name' 2>/dev/null")
            }
            if (exists("$latest/vendor_$name") && exists("/vendor/lib64/$name")) {
                remount(listOf("/vendor"))
                sh("cp -f '$latest/vendor_$name' '/vendor/lib64/$name'")
                sh("chown root:root '/vendor/lib64/$name'; chmod 644 '/vendor/lib64/$name'; restorecon -RF '/vendor/lib64/$name' 2>/dev/null")
            }
        }
        if (exists("$latest/bt_nForeBluetooth.properties")) {
            remount(listOf("/vendor"))
            sh("cp -f '$latest/bt_nForeBluetooth.properties' /vendor/etc/bt_nForeBluetooth.properties 2>/dev/null")
        }
        sh("sync")
        log.add("✓ 还原完成；请重启车机生效")
        return log
    }

    fun reboot(): Boolean =
        sh("svc power reboot 2>/dev/null || reboot 2>/dev/null || echo FAIL").let { !it.contains("FAIL") && !it.startsWith("ERR:") }

    /** 界面上一眼能看懂的状态摘要。 */
    fun summary(status: Status): String = buildString {
        append("通道 ").append(status.channel)
        append(" · Android ").append(status.sdk)
        append(" · ").append(status.model)
        if (status.btApk.isNotEmpty()) {
            append("\n蓝牙 APK ").append(status.btApk)
            if (status.btApkMd5.isNotEmpty()) append("  md5 ").append(status.btApkMd5.take(12))
        }
        if (status.libPath.isNotEmpty()) append("\n库 ").append(status.libPath)
        append("\n孤儿记录 ").append(status.orphan).append(" 条 · 备份 ").append(status.backups).append(" 份")
        if (status.payloadDir.isNotEmpty()) {
            append("\n移植包 ").append(status.payloadDir)
            if (status.payloadMissing.isNotEmpty()) append("（缺 ").append(status.payloadMissing.joinToString()).append("）")
        } else {
            append("\n移植包 未找到")
        }
        status.error?.let { append("\n⚠ ").append(it) }
    }

    private val FIXPKG_SCRIPT = """#!/system/bin/sh
SRC=/data/system/packages.xml
TMP=/data/local/tmp/hplay_p.xml
[ -f "${'$'}SRC" ] || { echo FIXPKG:NO_FILE; exit 0; }
before=${'$'}(grep -c 'updated-package name="com.wcast.installer"' "${'$'}SRC" 2>/dev/null)
echo "FIXPKG:found=${'$'}before"
[ "${'$'}before" = "0" ] && { echo FIXPKG:OK_NOTHING_TO_DO; exit 0; }
awk '
  /updated-package name="com\.wcast\.installer"/ { skip=1 }
  skip==1 && /\/updated-package>/ { skip=0; next }
  skip==0 { print }
' "${'$'}SRC" > "${'$'}TMP" || { echo FIXPKG:AWK_FAIL; exit 1; }
[ -s "${'$'}TMP" ] || { echo FIXPKG:EMPTY; exit 1; }
head -1 "${'$'}TMP" | grep -q xml || { echo FIXPKG:BAD_HEAD; exit 1; }
after=${'$'}(grep -c 'updated-package name="com.wcast.installer"' "${'$'}TMP" 2>/dev/null)
echo "FIXPKG:before=${'$'}before after=${'$'}after"
[ "${'$'}after" = "0" ] || { echo FIXPKG:STILL_PRESENT; exit 1; }
cp -f "${'$'}TMP" "${'$'}SRC" || { echo FIXPKG:CP_FAIL; exit 1; }
chown system:system "${'$'}SRC"; chmod 660 "${'$'}SRC"
rm -f /data/system/packages-backup.xml
sync
echo FIXPKG:OK
"""
}
