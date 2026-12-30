package com.lonny.sensorwidget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Persists the desired charging sysfs write across reboots using a Magisk/KernelSU
 * `service.d` late-start script. ColorOS often delays or blocks [BootReceiver], and the
 * charger driver may reset the node during boot / plug negotiation.
 *
 * Safety: the script only writes the pause value when a charger is online and capacity is
 * above [MIN_LEVEL], tries to start [ChargeService], and re-enables charging if the app
 * never takes over within [SAFETY_LOOPS] × 2s.
 */
object ChargeBootPersist {
    private const val DIR = "/data/adb/sensorwidget"
    private const val STATE = "$DIR/charge.state"
    private const val SCRIPT = "/data/adb/service.d/99sensorwidget_charge.sh"
    const val MIN_LEVEL = 20
    const val SAFETY_LOOPS = 60 // ~120s
    const val PKG = "com.lonny.sensorwidget"

    data class StateFile(
        val nodePath: String,
        val pauseValue: String,
        val allowValue: String,
        val minLevel: Int = MIN_LEVEL,
        val pkg: String = PKG,
    ) {
        fun encode(): String = buildString {
            append("NODE_PATH=").append(nodePath).append('\n')
            append("NODE_PAUSE=").append(pauseValue).append('\n')
            append("NODE_ALLOW=").append(allowValue).append('\n')
            append("MIN_LEVEL=").append(minLevel).append('\n')
            append("PKG=").append(pkg).append('\n')
        }

        companion object {
            fun parse(text: String): StateFile? {
                var path: String? = null
                var pause: String? = null
                var allow: String? = null
                var min = MIN_LEVEL
                var pkg = PKG
                for (raw in text.lineSequence()) {
                    val line = raw.trim()
                    when {
                        line.startsWith("NODE_PATH=") -> path = line.removePrefix("NODE_PATH=")
                        line.startsWith("NODE_PAUSE=") -> pause = line.removePrefix("NODE_PAUSE=")
                        line.startsWith("NODE_ALLOW=") -> allow = line.removePrefix("NODE_ALLOW=")
                        // Backward compat with the v1.0.17 state file
                        line.startsWith("NODE_VALUE=") -> pause = line.removePrefix("NODE_VALUE=")
                        line.startsWith("MIN_LEVEL=") -> min = line.removePrefix("MIN_LEVEL=").toIntOrNull() ?: MIN_LEVEL
                        line.startsWith("PKG=") -> pkg = line.removePrefix("PKG=")
                    }
                }
                if (path.isNullOrBlank() || pause.isNullOrBlank()) return null
                return StateFile(path, pause, allow ?: "1", min, pkg)
            }
        }
    }

    /** Pure script body — unit-tested for safety checks. */
    fun buildScript(
        statePath: String = STATE,
        safetyLoops: Int = SAFETY_LOOPS,
    ): String = """
        #!/system/bin/sh
        # SensorWidget: safe charging bypass after boot (KernelSU / Magisk service.d)
        STATE=$statePath
        [ -f "${'$'}STATE" ] || exit 0
        NODE_PATH=
        NODE_PAUSE=
        NODE_ALLOW=1
        MIN_LEVEL=$MIN_LEVEL
        PKG=$PKG
        while IFS= read -r line || [ -n "${'$'}line" ]; do
          case "${'$'}line" in
            NODE_PATH=*) NODE_PATH=${'$'}{line#NODE_PATH=} ;;
            NODE_PAUSE=*) NODE_PAUSE=${'$'}{line#NODE_PAUSE=} ;;
            NODE_ALLOW=*) NODE_ALLOW=${'$'}{line#NODE_ALLOW=} ;;
            NODE_VALUE=*) NODE_PAUSE=${'$'}{line#NODE_VALUE=} ;;
            MIN_LEVEL=*) MIN_LEVEL=${'$'}{line#MIN_LEVEL=} ;;
            PKG=*) PKG=${'$'}{line#PKG=} ;;
          esac
        done < "${'$'}STATE"
        [ -n "${'$'}NODE_PATH" ] || exit 0
        [ -n "${'$'}NODE_PAUSE" ] || exit 0

        write_node() {
          [ -e "${'$'}NODE_PATH" ] || return 1
          echo "${'$'}1" > "${'$'}NODE_PATH" 2>/dev/null
        }

        is_plugged() {
          for f in /sys/class/power_supply/*/online; do
            [ -e "${'$'}f" ] || continue
            case "${'$'}f" in
              */battery/*) continue ;;
            esac
            v=${'$'}(cat "${'$'}f" 2>/dev/null)
            [ "${'$'}v" = "1" ] && return 0
          done
          return 1
        }

        batt_level() {
          cat /sys/class/power_supply/battery/capacity 2>/dev/null
        }

        app_running() {
          dumpsys activity services "${'$'}PKG/.ChargeService" 2>/dev/null | grep -q "ServiceRecord"
        }

        start_app() {
          am start-foreground-service --user 0 -n "${'$'}PKG/.ChargeService" >/dev/null 2>&1 \
            || am startservice --user 0 -n "${'$'}PKG/.ChargeService" >/dev/null 2>&1 \
            || true
        }

        allow_charging() {
          write_node "${'$'}NODE_ALLOW"
        }

        # Kick the app early; ChargeService will own the node once up.
        start_app

        i=0
        while [ "${'$'}i" -lt $safetyLoops ]; do
          if app_running; then
            # App took over — leave current node value to ChargeService.
            exit 0
          fi
          CAP=${'$'}(batt_level)
          CAP=${'$'}{CAP:-0}
          if is_plugged && [ "${'$'}CAP" -gt "${'$'}MIN_LEVEL" ] 2>/dev/null; then
            write_node "${'$'}NODE_PAUSE"
          else
            # Unplugged or at/below safety floor: never hold pause.
            allow_charging
          fi
          # Re-try start a few times in case CE storage was not ready yet.
          if [ "${'$'}i" -eq 5 ] || [ "${'$'}i" -eq 15 ] || [ "${'$'}i" -eq 30 ]; then
            start_app
          fi
          i=${'$'}((i+1))
          sleep 2
        done

        # Safety timeout: app never took over — re-enable charging.
        if ! app_running; then
          allow_charging
        fi
    """.trimIndent() + "\n"

    /** Install or refresh the boot script for a desired pause value (with allow fallback). */
    suspend fun sync(ctrl: SysfsChargingController, suspended: Boolean): Unit =
        withContext(Dispatchers.IO) {
            if (!suspended) return@withContext
            val n = ctrl.node ?: return@withContext
            if (!RootHelper.probe()) return@withContext
            val pause = ctrl.valueFor(true) ?: return@withContext
            val allow = ctrl.allowChargingValue() ?: return@withContext
            val state = StateFile(n.path, pause, allow).encode()
            val shell = RootHelper.shell
            shell.exec("mkdir -p '$DIR' /data/adb/service.d")
            writeFile(shell, STATE, state)
            writeFile(shell, SCRIPT, buildScript())
            shell.exec("chmod 755 '$SCRIPT' '$DIR' 2>/dev/null; chmod 644 '$STATE' 2>/dev/null")
        }

    /**
     * Remove boot persistence when smart charging is turned off.
     * Uses [NonCancellable] so a cancelled ChargeService scope cannot leave the script behind.
     */
    suspend fun clear(): Unit = withContext(Dispatchers.IO + NonCancellable) {
        if (!RootHelper.probe()) return@withContext
        RootHelper.shell.exec("rm -f '$SCRIPT' '$STATE' 2>/dev/null; rmdir '$DIR' 2>/dev/null")
        Unit
    }

    private fun writeFile(shell: RootShell, path: String, content: String) {
        val b64 = android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        shell.exec("echo '$b64' | base64 -d > '$path'")
    }
}
