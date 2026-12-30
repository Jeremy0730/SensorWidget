package com.lonny.sensorwidget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Persists the desired charging sysfs write across reboots using a Magisk/KernelSU
 * `service.d` late-start script. ColorOS often delays or blocks [BootReceiver], and the
 * charger driver may reset the node during boot / plug negotiation — the script
 * re-applies for ~60s so bypass is already correct before the app process starts.
 */
object ChargeBootPersist {
    private const val DIR = "/data/adb/sensorwidget"
    private const val STATE = "$DIR/charge.state"
    private const val SCRIPT = "/data/adb/service.d/99sensorwidget_charge.sh"

    private val scriptBody = """
        #!/system/bin/sh
        # SensorWidget: re-apply charging sysfs after boot (KernelSU / Magisk service.d)
        STATE=$STATE
        [ -f "${'$'}STATE" ] || exit 0
        NODE_PATH=
        NODE_VALUE=
        while IFS= read -r line || [ -n "${'$'}line" ]; do
          case "${'$'}line" in
            NODE_PATH=*) NODE_PATH=${'$'}{line#NODE_PATH=} ;;
            NODE_VALUE=*) NODE_VALUE=${'$'}{line#NODE_VALUE=} ;;
          esac
        done < "${'$'}STATE"
        [ -n "${'$'}NODE_PATH" ] || exit 0
        i=0
        while [ "${'$'}i" -lt 30 ]; do
          if [ -e "${'$'}NODE_PATH" ]; then
            echo "${'$'}NODE_VALUE" > "${'$'}NODE_PATH" 2>/dev/null
          fi
          i=${'$'}((i+1))
          sleep 2
        done
    """.trimIndent() + "\n"

    /** Install or refresh the boot script for the current desired sysfs value. */
    suspend fun sync(ctrl: SysfsChargingController, suspended: Boolean): Unit = withContext(Dispatchers.IO) {
        val n = ctrl.node ?: return@withContext
        if (!RootHelper.probe()) return@withContext
        val value = ctrl.valueFor(suspended) ?: return@withContext
        val state = "NODE_PATH=${n.path}\nNODE_VALUE=$value\n"
        val shell = RootHelper.shell
        shell.exec("mkdir -p '$DIR' /data/adb/service.d")
        writeFile(shell, STATE, state)
        writeFile(shell, SCRIPT, scriptBody)
        shell.exec("chmod 755 '$SCRIPT' '$DIR' 2>/dev/null; chmod 644 '$STATE' 2>/dev/null")
    }

    /** Remove boot persistence when smart charging is turned off. */
    suspend fun clear(): Unit = withContext(Dispatchers.IO) {
        if (!RootHelper.probe()) return@withContext
        RootHelper.shell.exec("rm -f '$SCRIPT' '$STATE' 2>/dev/null; rmdir '$DIR' 2>/dev/null")
        Unit
    }

    private fun writeFile(shell: RootShell, path: String, content: String) {
        val b64 = android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        shell.exec("echo '$b64' | base64 -d > '$path'")
    }
}
