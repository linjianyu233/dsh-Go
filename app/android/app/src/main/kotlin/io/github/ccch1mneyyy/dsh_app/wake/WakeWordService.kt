package io.github.ccch1mneyyy.dsh_app.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.ArrayDeque
import kotlin.math.sqrt
import io.github.ccch1mneyyy.dsh_app.DshFlutterEngine
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.nativemedia.MicArbiter

/**
 * The always-on microphone behind 语音唤醒: 16 kHz mono is read here and handed
 * to Dart ([WakeWordPlugin]) where the KWS model runs. It holds the microphone
 * only while nothing else needs it (MicArbiter) and nothing is opening a call
 * (WakeGate); a wake stops the read, opens the app and lets the call page's own
 * capture take over.
 */
class WakeWordService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var stopObserver: (() -> Unit)? = null
    private var listening = false
    private var retries = 0
    private var status: String? = null

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!running) return
            Log.i(TAG, "alive listening=$listening recording=${record != null} gate=${WakeGate.blocked()} busy=${MicArbiter.busy}")
            main.postDelayed(this, 30_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        WakeGate.listener { sync() }
        stopObserver = MicArbiter.observe { sync() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            WakeWordState.setEnabled(this, false)
            WakeWordPlugin.statusChanged()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundSafely()) {
            WakeWordPlugin.failure = "foreground"
            WakeWordState.setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (wakeLock == null) {
            runCatching {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:wake")
                    .also {
                        it.setReferenceCounted(false)
                        it.acquire()
                    }
            }
        }
        // The engine (and with it Dart's KWS listener) is what makes the
        // microphone worth holding; a boot start creates it too.
        runCatching { DshFlutterEngine.getOrCreate(this) }
            .onFailure { WakeWordPlugin.failure = it.javaClass.simpleName }
        WakePrompt.ensureHere(this)
        sync()
        main.removeCallbacks(heartbeat)
        main.postDelayed(heartbeat, 30_000)
        WakeWordPlugin.statusChanged()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        listening = false
        main.removeCallbacks(heartbeat)
        stopCapture()
        stopObserver?.invoke()
        stopObserver = null
        WakeGate.listener(null)
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        WakeWordPlugin.statusChanged()
        super.onDestroy()
    }

    /** Dart says whether a KWS listener is attached; no listener, no microphone. */
    fun setListening(on: Boolean) {
        listening = on
        sync()
    }

    fun updateWords(words: List<String>) {
        notifyState(null)
    }

    /** Dart saw the wake word: answer, then hand over to the call page. */
    fun wakeDetected() {
        if (!running) return
        Log.i(TAG, "wake")
        WakeGate.pause(OPENING)
        sync()
        WakePrompt.play(this)
        // Let 「我在」 finish before the call page opens its own microphone, or
        // the call would hear the prompt as the person's first sentence.
        val delay = if (WakePrompt.hasHere(this)) 900L else 300L
        main.postDelayed({ launchApp() }, delay)
        main.postDelayed({ WakeGate.resume(OPENING) }, delay + OPENING_MS)
    }

    private fun launchApp() {
        if (!running) return
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_WAKE, true)
        try {
            startActivity(intent)
        } catch (error: Throwable) {
            WakeWordPlugin.failure = "launch"
            Log.w(TAG, "launch: $error")
        }
    }

    private fun sync() {
        if (!running) return
        val wanted = listening && !MicArbiter.busy && !WakeGate.blocked()
        if (wanted) startCapture() else stopCapture()
    }

    private fun startCapture() {
        if (record != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notifyState("缺少麦克风权限")
            return
        }
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return
        val r = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, RATE / 5 * 2),
            )
        }.getOrNull()
        if (r == null || r.state != AudioRecord.STATE_INITIALIZED) {
            r?.release()
            retry()
            return
        }
        if (!runCatching { r.startRecording() }.isSuccess) {
            r.release()
            retry()
            return
        }
        record = r
        retries = 0
        thread = Thread({ readLoop(r) }, "dsh-wake-mic").also { it.start() }
        Log.i(TAG, "mic start")
        notifyState(null)
    }

    private fun readLoop(r: AudioRecord) {
        val frame = ShortArray(RATE / 50) // 20 ms
        val bytes = ByteArray(frame.size * 2)
        val batch = ByteArray(BATCH_BYTES)
        val preRoll = ArrayDeque<ByteArray>()
        var batchBytes = 0
        var active = false
        var quietSince = 0L
        var frames = 0
        var peak = 0.0

        fun flush() {
            if (batchBytes > 0) {
                WakeWordPlugin.emitPcm(batch.copyOf(batchBytes), batchBytes)
                batchBytes = 0
            }
        }

        fun add(source: ByteArray, length: Int) {
            var offset = 0
            while (offset < length) {
                val take = minOf(length - offset, batch.size - batchBytes)
                System.arraycopy(source, offset, batch, batchBytes, take)
                batchBytes += take
                offset += take
                if (batchBytes == batch.size) flush()
            }
        }

        try {
            while (running && record === r) {
                val n = r.read(frame, 0, frame.size)
                if (n < 0) break
                if (n == 0) continue
                var energy = 0.0
                for (i in 0 until n) {
                    val sample = frame[i].toInt()
                    energy += sample.toDouble() * sample
                }
                val rms = sqrt(energy / n)
                // Bring speech up to the model's level; leave silence as it is.
                val gain = when {
                    rms < AGC_FLOOR -> 1.0
                    rms < AGC_TARGET -> (AGC_TARGET / rms).coerceAtMost(AGC_MAX)
                    else -> 1.0
                }
                for (i in 0 until n) {
                    val sample = (frame[i] * gain).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    bytes[2 * i] = sample.toByte()
                    bytes[2 * i + 1] = (sample shr 8).toByte()
                }
                frames++
                if (rms > peak) peak = rms
                if (frames % 250 == 0) {
                    Log.i(TAG, "level peak=$peak gate=${if (active) "open" else "closed"}")
                    peak = 0.0
                }
                val now = SystemClock.elapsedRealtime()
                val chunk = bytes.copyOf(n * 2)
                if (rms >= GATE_RMS) {
                    if (!active) {
                        active = true
                        Log.i(TAG, "gate open rms=${rms.toInt()}")
                        for (old in preRoll) add(old, old.size)
                        preRoll.clear()
                    }
                    quietSince = 0
                    add(chunk, chunk.size)
                } else if (active) {
                    add(chunk, chunk.size)
                    if (quietSince == 0L) quietSince = now
                    if (now - quietSince >= SILENCE_MS) {
                        active = false
                        Log.i(TAG, "gate close")
                        flush()
                        WakeWordPlugin.emitReset()
                        quietSince = 0
                    }
                } else {
                    preRoll.addLast(chunk)
                    if (preRoll.size > PRE_ROLL) preRoll.removeFirst()
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "mic: $error")
        } finally {
            flush()
        }
    }

    private fun stopCapture() {
        val r = record
        record = null
        if (r != null) Log.i(TAG, "mic stop")
        if (r != null) {
            runCatching { r.stop() }
            runCatching { r.release() }
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(500) }
    }

    /** The microphone may be held by the call page that just closed; try again shortly. */
    private fun retry() {
        if (retries >= 5) {
            main.postDelayed({ sync() }, 10_000)
            return
        }
        retries++
        main.postDelayed({ if (running) startCapture() }, 400)
    }

    private fun startForegroundSafely(): Boolean = try {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (error: Throwable) {
        Log.w(TAG, "foreground: $error")
        false
    }

    private fun buildNotification(): Notification {
        val channel = "wake"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(channel) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channel, "语音唤醒", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val word = WakeWordState.words(this).firstOrNull() ?: WakeWordState.DEFAULT_WORD
        val builder = Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("语音唤醒")
            .setContentText(status ?: "说「$word」唤醒 DSH Go")
            .setOngoing(true)
            .setContentIntent(open)
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
        return builder.build()
    }

    private fun notifyState(text: String?) {
        if (text != null) status = text
        if (!running) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    companion object {
        private const val TAG = "DshWake"
        private const val RATE = 16000
        private const val CHANNEL = "wake"
        private const val NOTIFICATION_ID = 4242
        private const val OPENING = "opening"
        private const val OPENING_MS = 4_000L

        /** Above speech: silence never reaches the model, so an idle phone costs almost nothing. */
        private const val GATE_RMS = 100.0
        private const val PRE_ROLL = 25
        private const val SILENCE_MS = 1_200L

        /** The phone's mic is quiet at arm's length; the KWS model expects normal speech. */
        private const val AGC_FLOOR = 25.0
        private const val AGC_TARGET = 1_500.0
        private const val AGC_MAX = 8.0
        private const val BATCH_BYTES = RATE / 10 * 2 // 100 ms of PCM16
        const val ACTION_STOP = "io.github.ccch1mneyyy.dsh_app.action.WAKE_STOP"
        const val EXTRA_WAKE = "io.github.ccch1mneyyy.dsh_app.extra.WAKE"

        @Volatile
        var running = false
            private set

        @Volatile
        private var instance: WakeWordService? = null

        fun start(context: Context) {
            val intent = Intent(context, WakeWordService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
        }

        fun listening(context: Context, on: Boolean) = instance?.setListening(on)

        fun wakeDetected(context: Context) = instance?.wakeDetected()

        fun wordsChanged(context: Context) = instance?.updateWords(WakeWordState.words(context))
    }
}
