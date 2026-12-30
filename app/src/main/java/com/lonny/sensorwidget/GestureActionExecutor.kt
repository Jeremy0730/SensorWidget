package com.lonny.sensorwidget

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GestureActionResult(
    val ok: Boolean,
    val summary: String,
    val recordingActive: Boolean = false,
)

data class RecordingEntry(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
)

class GestureActionExecutor(private val ctx: Context) {
    private val appCtx = ctx.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cameraManager = appCtx.getSystemService(CameraManager::class.java)
    private var backCameraId: String? = null
    @Volatile var isTorchOn: Boolean = false
        private set

    private var recorder: MediaRecorder? = null
    private var activeRecordingFile: File? = null
    @Volatile var recordingStartedAtMs: Long = 0L
        private set

    val isRecording: Boolean
        get() = recorder != null

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (backCameraId == null || cameraId == backCameraId) {
                isTorchOn = enabled
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (backCameraId == null || cameraId == backCameraId) {
                isTorchOn = false
            }
        }
    }

    init {
        backCameraId = findBackFlashCamera()
        try {
            cameraManager.registerTorchCallback(torchCallback, mainHandler)
        } catch (_: Exception) {
        }
    }

    fun release() {
        try {
            cameraManager.unregisterTorchCallback(torchCallback)
        } catch (_: Exception) {
        }
        stopRecordingInternal()
    }

    private fun findBackFlashCamera(): String? = try {
        cameraManager.cameraIdList.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    } catch (_: Exception) {
        null
    }

    private fun vibrator(): Vibrator? = try {
        if (Build.VERSION.SDK_INT >= 31) {
            appCtx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appCtx.getSystemService(Vibrator::class.java)
        }
    } catch (_: Exception) {
        null
    }

    fun vibrateSuccess() {
        try {
            vibrator()?.vibrate(VibrationEffect.createOneShot(25L, 230))
        } catch (_: Exception) {
        }
    }

    fun vibrateRecordStart() {
        try {
            vibrator()?.vibrate(VibrationEffect.createOneShot(60L, 240))
        } catch (_: Exception) {
        }
    }

    fun vibrateRecordStop() {
        try {
            vibrator()?.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 25L, 70L, 25L), intArrayOf(0, 220, 0, 220), -1))
        } catch (_: Exception) {
        }
    }

    fun vibrateError() {
        try {
            vibrator()?.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 20L, 50L, 20L), intArrayOf(0, 120, 0, 120), -1))
        } catch (_: Exception) {
        }
    }

    fun execute(
        action: GestureActionType,
        webhook: WebhookConfig,
        onBeforeRecordingStart: () -> Unit,
        onResult: (GestureActionResult) -> Unit,
    ) {
        when (action) {
            GestureActionType.NONE -> Unit
            GestureActionType.TOGGLE_TORCH -> {
                val res = toggleTorch()
                onResult(res)
            }
            GestureActionType.TOGGLE_RECORDING -> {
                val res = toggleRecording(onBeforeRecordingStart)
                onResult(res)
            }
            GestureActionType.HTTP_WEBHOOK -> {
                fireWebhook(webhook, onResult)
            }
        }
    }

    fun toggleTorch(): GestureActionResult {
        val camId = backCameraId ?: findBackFlashCamera().also { backCameraId = it }
        if (camId == null) {
            vibrateError()
            return GestureActionResult(false, "No flash camera")
        }
        val next = !isTorchOn
        // ColorOS may reject CameraManager torch while keyguard is showing; retry + root fallback.
        val err = setTorchWithRetry(camId, next)
        if (err == null) {
            isTorchOn = next
            vibrateSuccess()
            return GestureActionResult(true, if (next) "Torch ON" else "Torch OFF", isRecording)
        }
        if (setTorchViaRoot(next)) {
            isTorchOn = next
            vibrateSuccess()
            return GestureActionResult(true, if (next) "Torch ON (root)" else "Torch OFF (root)", isRecording)
        }
        vibrateError()
        return GestureActionResult(false, "Torch error: $err", isRecording)
    }

    private fun setTorchWithRetry(camId: String, enabled: Boolean): String? {
        var last: String? = null
        repeat(3) { attempt ->
            try {
                cameraManager.setTorchMode(camId, enabled)
                return null
            } catch (e: Exception) {
                last = e.message ?: e.javaClass.simpleName
                if (attempt < 2) {
                    try {
                        Thread.sleep(80L * (attempt + 1))
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        return last
    }

    /** Best-effort: some OEMs expose LED sysfs when CameraManager is blocked on the lock screen. */
    private fun setTorchViaRoot(enabled: Boolean): Boolean {
        val onOff = if (enabled) "1" else "0"
        val paths = listOf(
            "/sys/class/leds/led:torch_0/brightness",
            "/sys/class/leds/torch-light0/brightness",
            "/sys/class/leds/flashlight/brightness",
            "/sys/class/leds/torch_flash/brightness",
        )
        for (path in paths) {
            val readback = RootHelper.shell.exec("echo '$onOff' > '$path' 2>/dev/null; cat '$path' 2>/dev/null")
                ?.trim()
            if (readback == onOff || (enabled && readback != null && readback != "0" && readback.toIntOrNull() != null && readback.toInt() > 0)) {
                return true
            }
        }
        return false
    }

    fun toggleRecording(onBeforeRecordingStart: () -> Unit): GestureActionResult {
        if (isRecording) {
            val saved = stopRecordingInternal()
            vibrateRecordStop()
            return GestureActionResult(true, "Saved ${saved?.name ?: "recording"}", recordingActive = false)
        }
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            vibrateError()
            return GestureActionResult(false, "Missing RECORD_AUDIO permission", recordingActive = false)
        }
        return try {
            onBeforeRecordingStart()
            val dir = recordingsDir(appCtx)
            if (!dir.exists()) dir.mkdirs()
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(dir, "SensorWidget_Rec_$ts.m4a")

            val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(appCtx) else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioSamplingRate(44100)
            rec.setAudioEncodingBitRate(128000)
            rec.setOutputFile(outFile.absolutePath)
            rec.prepare()
            rec.start()

            recorder = rec
            activeRecordingFile = outFile
            recordingStartedAtMs = System.currentTimeMillis()
            vibrateRecordStart()
            GestureActionResult(true, "Recording ${outFile.name}", recordingActive = true)
        } catch (e: Exception) {
            stopRecordingInternal()
            vibrateError()
            GestureActionResult(false, "Rec error: ${e.message ?: e.javaClass.simpleName}", recordingActive = false)
        }
    }

    fun stopRecording(): File? {
        if (!isRecording) return null
        val f = stopRecordingInternal()
        vibrateRecordStop()
        return f
    }

    private fun stopRecordingInternal(): File? {
        val rec = recorder ?: return null
        val file = activeRecordingFile
        recorder = null
        activeRecordingFile = null
        recordingStartedAtMs = 0L
        try {
            rec.stop()
        } catch (_: Exception) {
            // Very short recordings (< 200ms) can throw on stop; remove broken empty file
            if (file != null && file.length() < 256L) file.delete()
        } finally {
            try {
                rec.reset()
                rec.release()
            } catch (_: Exception) {
            }
        }
        return file?.takeIf { it.exists() && it.length() > 0L }
    }

    fun fireWebhook(cfg: WebhookConfig, onResult: (GestureActionResult) -> Unit) {
        val urlStr = cfg.url.trim()
        if (urlStr.isEmpty() || (!urlStr.startsWith("http://") && !urlStr.startsWith("https://"))) {
            vibrateError()
            onResult(GestureActionResult(false, "Invalid Webhook URL", isRecording))
            return
        }
        scope.launch {
            val t0 = System.currentTimeMillis()
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = if (cfg.method.equals("GET", ignoreCase = true)) "GET" else "POST"
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                }
                var hasContentType = false
                for (rawLine in cfg.headers.lines()) {
                    val idx = rawLine.indexOf(':')
                    if (idx > 0) {
                        val k = rawLine.substring(0, idx).trim()
                        val v = rawLine.substring(idx + 1).trim()
                        if (k.isNotEmpty()) {
                            if (k.equals("Content-Type", ignoreCase = true)) hasContentType = true
                            conn.setRequestProperty(k, v)
                        }
                    }
                }
                if (conn.requestMethod == "POST") {
                    if (!hasContentType) conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val payload = cfg.body.toByteArray(Charsets.UTF_8)
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(payload.size)
                    conn.outputStream.use { it.write(payload) }
                }
                val code = conn.responseCode
                val elapsed = System.currentTimeMillis() - t0
                val ok = code in 200..299
                if (ok) vibrateSuccess() else vibrateError()
                val res = GestureActionResult(ok, "HTTP $code · ${elapsed} ms", isRecording)
                mainHandler.post { onResult(res) }
            } catch (e: Exception) {
                vibrateError()
                val res = GestureActionResult(false, "Webhook failed: ${e.message ?: e.javaClass.simpleName}", isRecording)
                mainHandler.post { onResult(res) }
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        fun recordingsDir(ctx: Context): File {
            val ext = ctx.applicationContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            return File(ext ?: ctx.applicationContext.filesDir, "recordings")
        }

        fun listRecordings(ctx: Context): List<RecordingEntry> {
            val dir = recordingsDir(ctx)
            if (!dir.exists()) return emptyList()
            return dir.listFiles { f -> f.isFile && f.name.endsWith(".m4a", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.map { RecordingEntry(it, it.name, it.length(), it.lastModified()) }
                ?: emptyList()
        }

        fun openRecording(ctx: Context, file: File): Boolean = try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "audio/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(intent, file.name))
            true
        } catch (_: Exception) {
            false
        }
    }
}
