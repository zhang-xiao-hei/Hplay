package com.hpplay.btname

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import com.hpplay.network.RootShell
import java.io.IOException

/**
 * 改车机的蓝牙名称（这台车机对外广播的名字）。
 *
 * 三层写入口，从"最不打扰"往"最暴力"降级，写不进去会明说哪一层失败：
 *
 *  1. 应用内 API：`BluetoothAdapter.setName()`。有 BLUETOOTH_CONNECT 就直接生效；很多车机上
 *     这个权限是 runtime permission 且没有授权弹窗，会抛 SecurityException。
 *  2. `Settings.Secure.bluetooth_name`：AOSP 蓝牙应用的默认名称来源，用 root shell 写进去，
 *     重启蓝牙后生效。
 *  3. nFore / 老 bluedroid 栈把名字落在 `/data/misc/bluedroid/bt_config.conf` 的 `[Adapter]`
 *     段里（这台车机就是这类）。**只改 `[Adapter]` 段**，因为同一个文件里每个配对设备也各有一行
 *     `Name =`，全文件替换会把手机名改成车机名。
 *
 * 写完之后重启用蓝牙（`svc bluetooth disable/enable`）让新名字进广播，再回读校验。
 */
object BluetoothName {

    private const val SECURE_KEY = "bluetooth_name"
    private const val PROP_KEY = "persist.bluetooth.name"
    private val CONFIG_CANDIDATES = listOf(
        "/data/misc/bluedroid/bt_config.conf",
        "/data/misc/bluetooth/bt_config.conf",
        "/data/misc/bluedroid/bt_config.conf.bak",
    )

    data class Snapshot(
        val adapterName: String = "",
        val secureName: String = "",
        val configName: String = "",
        val configPath: String = "",
        val channel: String = "",
    ) {
        /** 界面上展示的那个名字：优先蓝牙栈里真正在用的。 */
        val effective: String
            get() = configName.ifBlank { secureName.ifBlank { adapterName } }
    }

    // ---- 读 ----

    fun snapshot(context: Context): Snapshot {
        val adapter = adapter(context)
        val adapterName = runCatching { adapter?.name }.getOrNull().orEmpty()
        val channel = runCatching { if (RootShell.isAvailable()) "adb:${RootShell.port()}" else "" }
            .getOrElse { "" }
        val secure = if (channel.isEmpty()) "" else shell("settings get secure $SECURE_KEY").trim()
        var configName = ""
        var configPath = ""
        if (channel.isNotEmpty()) {
            for (path in CONFIG_CANDIDATES) {
                if (path.endsWith(".bak")) continue
                val out = shell("test -f '$path' && echo yes || echo no").trim()
                if (out != "yes") continue
                configPath = path
                configName = adapterNameInConfig(path)
                if (configName.isNotEmpty()) break
            }
        }
        return Snapshot(
            adapterName = if (adapterName == "null") "" else adapterName,
            secureName = if (secure == "null") "" else secure,
            configName = configName,
            configPath = configPath,
            channel = channel,
        )
    }

    /** 只取 bt_config.conf 里 `[Adapter]` 段的 Name，不会碰到配对设备的名字。 */
    private fun adapterNameInConfig(path: String): String {
        val out = shell("awk '/^\\[/{sec=\$0} sec==\"[Adapter]\" && /^Name[ ]*=/{sub(/^Name[ ]*=[ ]*/,\"\"); print; exit}' '$path' 2>/dev/null")
        return out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("ERR:") }.orEmpty()
    }

    // ---- 写 ----

    /**
     * 改名字。返回逐条日志，最后一条要么是「✓」要么是「✗ 原因」，界面直接照着显示。
     */
    fun rename(context: Context, rawName: String): List<String> {
        val name = rawName.trim()
        val log = mutableListOf<String>()
        if (name.isEmpty()) return listOf("✗ 名称不能为空")
        if (name.length > 60) return listOf("✗ 名称过长（最多 60 个字符）")

        // 第 1 层：应用内 API
        val adapter = adapter(context)
        val apiOk = runCatching {
            if (adapter == null) false else {
                adapter.name = name
                adapter.name == name
            }
        }.getOrElse { false }
        log.add(if (apiOk) "✓ 应用内 API 已改名" else "· 应用内 API 不可用（缺 BLUETOOTH_CONNECT），改走系统权限")

        // 第 2 层：secure setting
        val channel = runCatching { if (RootShell.isAvailable()) "adb:${RootShell.port()}" else "" }
            .getOrElse { "" }
        if (channel.isEmpty()) {
            log.add(if (apiOk) "✓ 完成（无 adb/root 通道，仅 API 层生效）" else "✗ 既没有 API 权限也没有 adb/root 通道，无法改名")
            return log
        }
        log.add("✓ 执行通道 $channel")
        shell("settings put secure $SECURE_KEY '$name'")
        val secureBack = shell("settings get secure $SECURE_KEY").trim()
        log.add(if (secureBack == name) "✓ settings.secure.bluetooth_name 已写入" else "! secure 写入未回读一致（实际 '$secureBack'）")
        shell("setprop $PROP_KEY '$name' 2>/dev/null")

        // 第 3 层：蓝牙栈配置文件（只动 [Adapter] 段）
        var configOk = false
        for (path in CONFIG_CANDIDATES) {
            if (path.endsWith(".bak")) continue
            if (shell("test -f '$path' && echo yes || echo no").trim() != "yes") continue
            val backup = "$path.hplay-bak"
            shell("cp -f '$path' '$backup' 2>/dev/null")
            val script = "/data/local/tmp/hplay_btname.sh"
            shell(
                "cat > $script <<'EOF'\n" + RENAME_AWK.replace("\$NAME", name.replace("'", "")) + "\nEOF",
            )
            val out = shell("sh $script '$path' 2>&1")
            configOk = out.contains("BTNAME:OK")
            log.add(if (configOk) "✓ $path 的 [Adapter] Name 已改（备份 $backup）" else "! $path 改写失败：${out.take(100)}")
            if (configOk) break
        }
        if (!configOk) log.add("· 没找到可写的 bt_config.conf，仅 secure setting 生效")

        // 重启蓝牙让新名字进广播
        shell("svc bluetooth disable 2>/dev/null; sleep 1; svc bluetooth enable 2>/dev/null")
        Thread.sleep(1200)

        val after = snapshot(context).effective
        log.add(
            if (after == name) "✓ 已生效：$name"
            else "! 需要重启车机才完全生效（当前读到 '$after'）",
        )
        return log
    }

    private fun adapter(context: Context): BluetoothAdapter? = runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
    }.getOrNull()

    private fun shell(command: String): String = try {
        RootShell.run(command)
    } catch (error: IOException) {
        "ERR:${error.message}"
    } catch (error: Throwable) {
        "ERR:${error.message}"
    }

    /**
     * 只替换 `[Adapter]` 段里的 Name 行；其余段落原样输出。
     * 用 awk 而不是 sed，是因为同一个文件里每台配对设备也有一行 `Name =`。
     */
    private val RENAME_AWK = """#!/system/bin/sh
SRC="${'$'}1"
TMP="/data/local/tmp/hplay_btname.conf"
[ -f "${'$'}SRC" ] || { echo BTNAME:NO_FILE; exit 1; }
awk -v newname="${'$'}NAME" '
  /^\[/ { sec = $0 }
  sec == "[Adapter]" && /^Name[ ]*=/ { print "Name = " newname; next }
  { print }
' "${'$'}SRC" > "${'$'}TMP" || { echo BTNAME:AWK_FAIL; exit 1; }
[ -s "${'$'}TMP" ] || { echo BTNAME:EMPTY; exit 1; }
grep -q "^Name = ${'$'}NAME${'$'}" "${'$'}TMP" || { echo BTNAME:NOT_WRITTEN; exit 1; }
cp -f "${'$'}TMP" "${'$'}SRC" || { echo BTNAME:CP_FAIL; exit 1; }
chown bluetooth:bluetooth "${'$'}SRC" 2>/dev/null || chown system:system "${'$'}SRC" 2>/dev/null
chmod 660 "${'$'}SRC" 2>/dev/null
restorecon "${'$'}SRC" 2>/dev/null
sync
echo BTNAME:OK
"""
}
