package com.harness.subtitlelite

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

class CaptureService : Service() {
    private enum class Phase { IDLE, STARTING, RECORDING, STOPPING, STOPPED, FAILED }

    internal enum class RecognitionPhase { IDLE, CAPTURE_ONLY, LOADING, READY, FALLBACK, STOPPED }

    internal data class Recognition(
        val phase: RecognitionPhase = RecognitionPhase.IDLE,
        val detail: String = "",
        val firstPartialMs: Long? = null
    )

    private class CloudEvent(val seq:Long, val text:String, val done:Boolean)
    private class DraftCloudEvent(val requestId:Long, val text:String, val done:Boolean)

    private class Session(val withRecognition: Boolean, initialShowTranslation: Boolean) {
        @Volatile var stopRequested = false
        @Volatile var wavRequested = false
        @Volatile var rms = -1
        @Volatile var peak = -1
        @Volatile var rate = 0
        // 采集线程只发布不可变快照；字幕不经 Intent、日志或持久化存储。
        @Volatile var recognition = initialRecognition(withRecognition)
        @Volatile var translationStatus = ""
        @Volatile var seq = 0L
        @Volatile var previewSeen = false
        @Volatile var transport: CloudTransport? = null
        @Volatile var activeFinalSeq = 0L
        val timeline = CaptionTimeline(translationEnabled = false, showTranslation = initialShowTranslation)
        val history: CaptionHistory get() = timeline.history
        var config = TranslationConfig(0,0)
        @Volatile var configLoaded = false
        var hasLocal = false
        var refine = false
        var lastFinalAt = 0L
        val response = AtomicReference<CloudEvent?>(null)
        val draftResponse = ConcurrentLinkedQueue<DraftCloudEvent>()
        val draftTransports = ConcurrentHashMap<Long, CloudTransport>()
        @Volatile var startedAtMs: Long = 0L
        @Volatile var transcriptKey: String = ""
        val checkpointQueued = AtomicBoolean(false)
        @Volatile var lastCheckpointAt: Long = 0L
    }

    // 计时起点是 AudioRecord 已启动；这里不测量标注出词时刻或屏幕呈现时刻。
    private class RecognitionStats(val recordingStartedAt: Long) {
        var partialCount = 0L
        var finalCount = 0L
        var lastEventMs: Long? = null
        private var reportAt = recordingStartedAt + ASR_STATS_INTERVAL_MS

        fun logIfDue(now: Long) {
            if (now < reportAt) return
            log("asr.progress", now)
            reportAt = now + ASR_STATS_INTERVAL_MS
        }

        fun log(event: String, now: Long) {
            DebugLog.event(event, "capture_elapsed_ms=${now - recordingStartedAt} " +
                "partial_events=$partialCount final_events=$finalCount last_event_elapsed_ms=${lastEventMs ?: "none"}")
        }
    }

    internal class Status(
        val detail: String,
        val busy: Boolean,
        val canStop: Boolean,
        val recording: Boolean,
        val rms: Int,
        val peakRms: Int,
        val sampleRate: Int,
        val saving: Boolean,
        val exportDetail: String,
        val recognition: Recognition,
        val captions: CaptionLiveSnapshot,
        val translationStatus: String,
        /** 与 captions 同一次 history.read() 的原子视图，供首页统一展示选择器使用。 */
        val captionRead: CaptionHistoryRead,
        /** 活动会话实际加载的翻译方式 0/1/2；无活动会话为 -1。 */
        val translationMode: Int = -1
    )

    companion object {
        private const val TAG = "SubtitleLite"
        private const val START = "com.harness.subtitlelite.START"
        private const val STOP = "com.harness.subtitlelite.STOP"
        private const val RESULT = "result"
        private const val TOKEN = "token"
        private const val WITH_RECOGNITION = "withRecognition"
        private const val STOP_KEY = "stopKey"
        private const val CHANNEL = "capture"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_CHECK_MS = 500L
        private const val CHUNK_MS = 30
        private const val WAV_NAME = "capture-last-10s.wav"
        private const val WAV_HEADER_BYTES = 44
        private const val MAX_ASR_EVENTS_PER_CHUNK = 8
        private const val ASR_STATS_INTERVAL_MS = 5000L
        private val EMPTY_CAPTIONS = CaptionLiveSnapshot(
            sessionId = 0L, partial = "", partialRevision = 0L, finalEntry = null,
            finalCount = 0L, historyVersion = 0L, size = 0, oldestSeq = null, newestSeq = null,
            evictedCount = 0, lastEvictedSeq = null, overflowDropped = 0L,
            overflowFirstSeq = null, overflowLastSeq = null, engineStopped = false, closed = true
        )
        private val EMPTY_VIEW = CaptionListView(
            sessionId = 0L, version = 0L, entries = emptyList(), oldestSeq = null, newestSeq = null,
            evictedCount = 0, lastEvictedSeq = null, engineStopped = false, closed = true
        )
        private val EMPTY_READ = CaptionHistoryRead(EMPTY_CAPTIONS, EMPTY_VIEW)

        // 生命周期和全局状态由主线程维护；采集线程只发布当前 Session 的易变字段。
        private var active: CaptureService? = null
        private var phase = Phase.IDLE
        private var detail = "未开始"
        private var lastPeak = -1
        private var exportBusy = false
        private var exportDetail = ""
        private var inactiveRecognition = Recognition()

        private fun initialRecognition(withRecognition: Boolean): Recognition = if (withRecognition) {
            Recognition(RecognitionPhase.LOADING, "正在准备端侧模型…")
        } else {
            Recognition(RecognitionPhase.CAPTURE_ONLY, "仅采集，本次不识别。")
        }

        internal fun state(): Status {
            val job = active?.session
            val canStop = phase == Phase.STARTING || phase == Phase.RECORDING
            val read = job?.history?.read()
            return Status(
                detail = detail,
                busy = canStop || phase == Phase.STOPPING,
                canStop = canStop,
                recording = phase == Phase.RECORDING,
                rms = job?.rms ?: -1,
                peakRms = job?.peak ?: lastPeak,
                sampleRate = job?.rate ?: 0,
                saving = exportBusy,
                exportDetail = exportDetail,
                recognition = job?.recognition ?: inactiveRecognition,
                captions = read?.live ?: EMPTY_CAPTIONS,
                translationStatus = job?.translationStatus.orEmpty(),
                captionRead = read ?: EMPTY_READ,
                translationMode = if (job?.configLoaded == true) job.config.mode else -1
            )
        }

        internal fun notificationsVisible(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return false
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            if (!manager.areNotificationsEnabled()) return false
            val channel = manager.getNotificationChannel(CHANNEL)
            return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
        }

        internal fun requestStart(context: Context, result: Int, token: Intent, withRecognition: Boolean) {
            // 模型下载、手动导入、移除与采集共用忙锁；模型任务进行中不启动任何采集。
            if (state().busy || ExtraModels.busy.get()) return
            lastPeak = -1
            inactiveRecognition = initialRecognition(withRecognition)
            DebugLog.event("capture.requested", "recognition=$withRecognition")
            setStatus(Phase.STARTING, "正在启动")
            val start = Intent(context, CaptureService::class.java).setAction(START)
                .putExtra(RESULT, result).putExtra(TOKEN, token)
                .putExtra(WITH_RECOGNITION, withRecognition)
            try {
                context.startForegroundService(start)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "无法请求启动前台服务", failure)
                inactiveRecognition = Recognition()
                setStatus(Phase.FAILED, "系统拒绝启动前台服务，请从应用重新授权。")
            }
        }

        internal fun requestStop() {
            val current = active
            if (current != null) {
                current.beginStop("已停止：用户停止。")
            } else if (phase == Phase.STARTING) {
                // 启动请求已经入队；服务启动后不能再使用这次授权。
                setStatus(Phase.STOPPING, "正在取消启动")
            }
        }

        /** 运行时只切换“原文 ↔ 原文+译文”展示；翻译、授权、传输和缓存保持不变。 */
        internal fun setShowTranslation(show: Boolean): Boolean =
            active?.session?.history?.setShowTranslation(show) ?: false

        internal fun requestWav() {
            if (!BuildConfig.DEBUG || phase != Phase.RECORDING || exportBusy) return
            val job = active?.session ?: return
            if (job.rms < 0) return
            exportBusy = true
            exportDetail = "正在保存调试 WAV…"
            job.wavRequested = true
        }

        private fun setStatus(newPhase: Phase, newDetail: String) {
            DebugLog.event("capture.state", "phase=$newPhase reason=$newDetail")
            phase = newPhase
            detail = newDetail
        }

        private fun setExportResult(result: String) {
            DebugLog.event("capture.wav_result", result)
            exportBusy = false
            exportDetail = result
        }

        private val transcriptIo = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "SubtitleLite-Transcript").apply { isDaemon = true }
        }

        /** 把已组装好的不可变快照交给单线程落盘；调用方只为活动会话的唯一一次结算提交任务。 */
        internal fun submitTranscript(task: () -> Unit) {
            try {
                transcriptIo.execute(task)
            } catch (_: RuntimeException) {
                DebugLog.warn("transcript.save_failed", "stage=executor")
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var foreground = false
    private var destroyed = false
    private var stopDetail: String? = null
    private var stopFailed = false
    private var stopKey: String? = null
    private var overlay: SubtitleOverlay? = null
    @Volatile private var transcriptSettlementStarted = false
    private val drawCaptions = object: Runnable {
        override fun run() {
            val job = session ?: return
            if (active !== this@CaptureService || job.stopRequested || !job.withRecognition) return
            val r = job.recognition
            if (r.phase == RecognitionPhase.READY) {
                overlay?.render()
            } else if (r.phase == RecognitionPhase.FALLBACK) {
                overlay?.onRecognitionStopped()
            }
            main.postDelayed(this, 50L)
        }
    }

    private fun closeOverlay() {
        main.removeCallbacks(drawCaptions)
        overlay?.close()
        overlay = null
    }

    private val verifyNotification = object : Runnable {
        override fun run() {
            if (active !== this@CaptureService || session?.stopRequested != false) return
            if (!notificationsVisible(this@CaptureService)) {
                beginStop("已停止：采集通知被关闭。")
                return
            }
            main.postDelayed(this, NOTIFICATION_CHECK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 普通用户运行日志目录与残留会话检查点恢复；恢复本身幂等，日志与字幕分目录。
        Persistence.initialize(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> {
                val key = stopKey
                if (active === this && key != null && key == intent.getStringExtra(STOP_KEY)) {
                    beginStop("已停止：用户从通知停止。")
                } else if (active == null && phase != Phase.STARTING && phase != Phase.STOPPING) {
                    stopSelf(startId)
                }
            }
            START -> if (active == null) startCapture(intent)
            else -> if (active == null && phase != Phase.STARTING && phase != Phase.STOPPING) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        val cancelled = phase == Phase.STOPPING
        active = this
        transcriptSettlementStarted = false
        // 进程中允许重用尚未销毁的 Service 实例；停止状态必须属于当前会话。
        stopDetail = null
        stopFailed = false
        try {
            // Android 14+ 要求先提升为 mediaProjection 前台服务，再取得投影对象。
            val key = UUID.randomUUID().toString()
            stopKey = key
            showForegroundNotification(key)
            if (cancelled) {
                beginStop("已停止：用户取消启动。")
                return
            }
            if (!notificationsVisible(this) ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                beginStop("启动失败：录音或采集通知权限已关闭。", failed = true)
                return
            }
            val result = intent.getIntExtra(RESULT, Activity.RESULT_CANCELED)
            val token = extractToken(intent)
            intent.removeExtra(TOKEN)
            if (result != Activity.RESULT_OK || token == null) {
                beginStop("启动失败：缺少本次系统投屏授权。", failed = true)
                return
            }
            val manager = getSystemService(MediaProjectionManager::class.java)
            if (manager == null) {
                beginStop("启动失败：设备没有提供系统投屏服务。", failed = true)
                return
            }
            val authorized = manager.getMediaProjection(result, token)
            if (authorized == null) {
                beginStop("启动失败：系统未提供投屏授权。", failed = true)
                return
            }
            projection = authorized
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (active === this@CaptureService && projection === authorized) {
                        beginStop("已停止：系统投屏授权已撤销。")
                    }
                }
            }
            projectionCallback = callback
            authorized.registerCallback(callback, main)
            val config = AudioPlaybackCaptureConfiguration.Builder(authorized)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val next = Session(
                intent.getBooleanExtra(WITH_RECOGNITION, false),
                OverlaySettings.read(this).showTranslation
            )
            next.startedAtMs = System.currentTimeMillis()
            next.transcriptKey = TranscriptStore.token(next.startedAtMs, next.history.sessionId)
            Thread({ capture(next, config) }, "SubtitleLite-capture").start()
            session = next
            if (next.withRecognition) {
                overlay = SubtitleOverlay(this, next.history) { text ->
                    if (!next.configLoaded) null else LanguageSettings.resolve(
                        next.config.source, next.config.target, text, next.config.mode == 2
                    )?.label
                }
                main.post(drawCaptions)
            }
            main.postDelayed(verifyNotification, NOTIFICATION_CHECK_MS)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "投屏或前台服务启动失败", failure)
            beginStop("启动失败：系统拒绝前台服务或投屏，请重新授权。", failed = true)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractToken(intent: Intent): Intent? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(TOKEN, Intent::class.java)
    } else {
        intent.getParcelableExtra<Intent>(TOKEN)
    }

    private fun showForegroundNotification(key: String) {
        val manager = checkNotNull(getSystemService(NotificationManager::class.java)) {
            "NotificationManager unavailable"
        }
        val channel = NotificationChannel(CHANNEL, "播放音频采集", NotificationManager.IMPORTANCE_LOW)
        channel.description = "采集其他应用允许捕获的播放音频时显示"
        manager.createNotificationChannel(channel)

        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openApp = PendingIntent.getActivity(this, 1, open, piFlags)
        val stopIntent = Intent(this, CaptureService::class.java).setAction(STOP)
            .setIdentifier(key).putExtra(STOP_KEY, key)
        val stopCapture = PendingIntent.getService(this, 2, stopIntent, piFlags)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_capture)
            .setContentTitle("SubtitleLite 正在使用播放音频采集")
            .setContentText("仅处理允许采集的播放音频，不录麦克风或画面")
            .setContentIntent(openApp)
            // 部分系统允许划走 ongoing 通知：把这一操作也视为用户停止。
            .setDeleteIntent(stopCapture)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(Notification.Action.Builder(null, "停止采集", stopCapture).build())
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        startForeground(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        foreground = true
    }

    private fun beginStop(reason: String, failed: Boolean = false) {
        if (active !== this || stopDetail != null) return
        stopDetail = reason
        stopFailed = failed
        closeOverlay()
        main.removeCallbacks(verifyNotification)
        val job = session
        if (job == null) {
            finishStop()
        } else {
            // 非阻塞读取允许采集线程在读操作之间安全地关闭 AudioRecord。
            job.stopRequested = true
            // 先拿不可变快照再关闭历史（close 会清空内存字幕）；活动会话 id 保证只结算一次。
            settleTranscript(job)
            job.history.close()
            job.response.set(null)
            job.transport?.cancel()
            job.activeFinalSeq = 0L
            job.draftTransports.values.forEach { it.cancel() }
            job.draftTransports.clear()
            job.draftResponse.clear()
            setStatus(Phase.STOPPING, "正在停止采集")
        }
    }

    private fun finishStop() {
        if (active !== this) return
        // 采集线程因错误自行结束时不经过 beginStop，这里补一次幂等结算。
        session?.let { settleTranscript(it) }
        closeOverlay()
        main.removeCallbacks(verifyNotification)
        session?.history?.close()
        session?.let { lastPeak = it.peak }
        inactiveRecognition = session?.recognition?.let { state ->
            when (state.phase) {
                RecognitionPhase.CAPTURE_ONLY, RecognitionPhase.FALLBACK ->
                    state.copy(firstPartialMs = null)
                else -> Recognition(RecognitionPhase.STOPPED, "本次识别已结束。", firstPartialMs = state.firstPartialMs)
            }
        } ?: Recognition()
        session = null
        projection?.let { authorized ->
            try {
                projectionCallback?.let { authorized.unregisterCallback(it) }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "无法注销投屏回调", failure)
            }
            try {
                authorized.stop()
            } catch (failure: RuntimeException) {
                Log.w(TAG, "无法停止投屏对象", failure)
            }
        }
        projectionCallback = null
        projection = null
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        active = null
        stopKey = null
        setStatus(if (stopFailed) Phase.FAILED else Phase.STOPPED, stopDetail ?: "已停止")
        if (!destroyed) stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        beginStop("已停止：应用任务已移除。")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        beginStop("已停止：系统结束了采集服务。")
        super.onDestroy()
    }

    private fun capture(job: Session, config: AudioPlaybackCaptureConfiguration) {
        var record: AudioRecord? = null
        var handle = 0L
        var samples: ShortArray? = null
        var error: String? = null
        var stats: RecognitionStats? = null
        try {
            if (job.stopRequested) return
            val modelDirectory = validatedModelDirectory(job)
            if (modelDirectory != null && !job.stopRequested) {
                job.config = TranslationSettings.load(this)
                job.timeline.setTranslationEnabled(job.config.mode != 0)
                job.configLoaded = true
                job.hasLocal = job.config.mode != 0 && ExtraModels.verified(this,false)
                job.refine = !job.stopRequested && ExtraModels.enabled(this) && ExtraModels.verified(this,true)
                job.translationStatus = when (DraftRouting.route(
                    job.config.mode, job.hasLocal, job.config.allowCloudDraft
                )) {
                    DraftRoute.NONE -> if (job.config.mode == 0) "仅显示原文"
                        else if (job.config.mode == 2) "云端翻译 · 只发送定稿文字（无实时保证）"
                        else "未安装翻译模型 · 当前只显示原文"
                    DraftRoute.CLOUD -> "云端翻译 · 已单独授权临时片段预译"
                    DraftRoute.LOCAL -> if (job.config.mode == 2) "云端终译 · 端侧短语预译"
                        else "端侧翻译已启用 · 短语预译"
                }
                DebugLog.event("mt.config", "mode=${job.config.mode} target=${job.config.target} local=${job.hasLocal} refine=${job.refine}")
            }
            var recordingStartedAt = 0L
            for (rate in intArrayOf(16_000, 48_000)) {
                if (job.stopRequested) return
                val candidate = buildRecord(config, rate) ?: continue
                record = candidate
                handle = NativeCapture.create(rate)
                if (handle == 0L) {
                    error = "启动失败：无法初始化音频处理核心。"
                    return
                }
                if (job.stopRequested) return
                if (modelDirectory != null && job.recognition.phase != RecognitionPhase.FALLBACK) {
                    enableRecognition(job, handle, modelDirectory)
                }
                if (job.stopRequested) return
                if (startRecording(candidate)) {
                    recordingStartedAt = SystemClock.elapsedRealtime()
                    break
                }
                closeRecord(candidate)
                record = null
                val released = destroyHandle(handle)
                handle = 0L
                if (!released) {
                    error = "启动失败：无法释放未启动的音频处理核心。"
                    return
                }
            }
            val source = record
            if (job.stopRequested) return
            if (source == null) {
                error = "启动失败：设备无法以 16 kHz 或 48 kHz 单声道采集播放音频。"
                return
            }
            val rate = source.sampleRate
            DebugLog.event("capture.format", "input_hz=$rate output_hz=16000 channels=1 chunk_ms=$CHUNK_MS")
            if (job.recognition.phase == RecognitionPhase.READY) {
                stats = RecognitionStats(recordingStartedAt)
            }
            job.rate = rate
            val chunk = ShortArray(rate * CHUNK_MS / 1000)
            samples = chunk
            main.post {
                if (session === job && !job.stopRequested) {
                    setStatus(Phase.RECORDING, "正在采集播放音频")
                }
            }
            var filled = 0
            var meterAt = SystemClock.elapsedRealtime() + 5000L
            var windowPeak = 0
            while (!job.stopRequested) {
                val count = source.read(chunk, filled, chunk.size - filled, AudioRecord.READ_NON_BLOCKING)
                if (job.stopRequested) break
                if (count < 0) {
                    error = "采集失败：读取播放音频失败（$count）。"
                    break
                }
                filled += count
                if (filled == chunk.size) {
                    val value = NativeCapture.push(handle, chunk, filled)
                    if (value !in 0..32768) {
                        error = "采集失败：音频处理核心返回无效结果。"
                        break
                    }
                    job.peak = maxOf(job.peak, value)
                    job.rms = value
                    if (stats != null && !job.stopRequested && job.recognition.phase == RecognitionPhase.READY) {
                        pollRecognition(job, handle, stats)
                        if (BuildConfig.DEBUG) stats.logIfDue(SystemClock.elapsedRealtime())
                    }
                    if (BuildConfig.DEBUG) {
                        windowPeak = maxOf(windowPeak, value)
                        val now = SystemClock.elapsedRealtime()
                        if (now >= meterAt) {
                            DebugLog.event("capture.meter", "window_peak_rms=$windowPeak session_peak_rms=${job.peak}")
                            meterAt = now + 5000L
                            windowPeak = 0
                        }
                    }
                    filled = 0
                } else {
                    // 分段累积 30 ms 再处理，短睡避免空转。
                    SystemClock.sleep(5L)
                }
                if (BuildConfig.DEBUG && job.wavRequested && !job.stopRequested) {
                    job.wavRequested = false
                    snapshotAndSave(handle)
                }
            }
        } catch (failure: LinkageError) {
            DebugLog.warn("capture.native_error", failure.javaClass.simpleName)
            Log.e(TAG, "音频处理核心无法加载", failure)
            error = "采集失败：音频处理核心不可用。"
        } catch (failure: RuntimeException) {
            DebugLog.warn("capture.system_error", failure.javaClass.simpleName)
            Log.w(TAG, "播放音频采集失败", failure)
            error = "采集失败：系统拒绝或中断了播放音频采集。"
        } finally {
            val recordingFinishedAt = SystemClock.elapsedRealtime()
            job.stopRequested = true
            job.transport?.cancel()
            record?.let { closeRecord(it) }
            stats?.log("asr.summary", recordingFinishedAt)
            if (handle != 0L && !destroyHandle(handle) && error == null) {
                error = "停止时音频处理核心清理失败。"
            }
            samples?.fill(0)
            val failure = error
            main.post { finishCapture(job, failure) }
        }
    }

    private fun validatedModelDirectory(job: Session): File? {
        if (!job.withRecognition) return null
        job.recognition = Recognition(RecognitionPhase.LOADING, "正在校验端侧模型…")
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            // 识别前确保私有 models 根已初始化/旧目录迁移完成，并与安装共用同一原子发布结果。
            ModelStoragePolicy.initialize(filesDir)
            val directory = ModelPack.installedDir(this)
            val valid = ModelPack.isInstalled(this)
            DebugLog.event("asr.model_check", "valid=$valid elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
            if (valid) return directory
            if (directory.exists()) {
                fallbackRecognition(job, "model_invalid", "已安装模型校验失败；为保护既有文件，不会自动覆盖。")
            } else {
                fallbackRecognition(job, "model_missing", "未安装模型，请先在模型中心下载或导入本版模型 ZIP。")
            }
            null
        } catch (failure: ModelPolicyException) {
            fallbackRecognition(job, "model_storage", "模型目录初始化未完成：${failure.message ?: "请重试。"} 原模型文件未被覆盖。")
            null
        } catch (failure: RuntimeException) {
            fallbackRecognition(job, "model_check_failed", "无法校验模型文件。")
            null
        }
    }

    private fun enableRecognition(job: Session, handle: Long, modelDirectory: File) {
        job.recognition = Recognition(RecognitionPhase.LOADING, "正在加载端侧模型…")
        val startedAt = SystemClock.elapsedRealtime()
        val ready = try {
            NativeCapture.enableAsr(handle, modelDirectory.absolutePath, job.config.mode, job.config.source,
                job.config.target, OverlaySettings.read(this).visual.boundaryProfile,
                job.hasLocal, job.refine, job.config.allowCloudDraft)
        } catch (failure: LinkageError) {
            fallbackRecognition(job, "engine_unavailable", "端侧识别组件不可用。")
            return
        } catch (failure: RuntimeException) {
            fallbackRecognition(job, "engine_exception", "端侧识别组件无法初始化。")
            return
        }
        DebugLog.event("asr.engine_init", "ready=$ready elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        if (job.stopRequested) return
        if (ready) {
            job.recognition = Recognition(RecognitionPhase.READY, "端侧识别已就绪。")
        } else {
            fallbackRecognition(job, "engine_init_failed", "端侧模型加载失败。")
        }
    }

    private fun pollRecognition(job: Session, handle: Long, stats: RecognitionStats) {
        job.response.getAndSet(null)?.let { response ->
            // 活动请求身份由 Rust Lane 的执行者校验，不再按最新显示 seq（job.seq）过滤旧回包。
            if (!job.stopRequested) {
                NativeCapture.cloudResult(handle,response.seq,response.text.toByteArray(Charsets.UTF_8),response.done)
            }
        }
        while (true) {
            val response = job.draftResponse.poll() ?: break
            if (!job.stopRequested) {
                NativeCapture.cloudDraftResult(handle, response.requestId,
                    response.text.toByteArray(Charsets.UTF_8), response.done)
            }
        }
        repeat(MAX_ASR_EVENTS_PER_CHUNK) {
            if (job.stopRequested) return
            val line = try {
                NativeCapture.pollAsr(handle) ?: return
            } catch (failure: LinkageError) {
                fallbackRecognition(job, "poll_unavailable", "端侧识别组件不可用。")
                return
            } catch (failure: RuntimeException) {
                fallbackRecognition(job, "poll_failed", "端侧识别结果读取失败。")
                return
            }
            if (job.stopRequested) return
            val event = CaptionProtocol.decode(line) ?: return@repeat
            val now = SystemClock.elapsedRealtime()
            val elapsedMs = now - stats.recordingStartedAt
            when (val effect = job.timeline.apply(event, now)) {
                is CaptionEffect.PartialAccepted -> {
                    val current = job.recognition
                    stats.partialCount++
                    stats.lastEventMs = elapsedMs
                    if (current.firstPartialMs == null) DebugLog.event("asr.first_partial", "capture_elapsed_ms=$elapsedMs")
                    job.recognition = current.copy(firstPartialMs = current.firstPartialMs ?: elapsedMs)
                }
                is CaptionEffect.FinalAccepted -> {
                    stats.finalCount++
                    stats.lastEventMs = elapsedMs
                    job.seq = effect.seq
                    job.lastFinalAt = now
                    job.previewSeen = false
                    // 新 F 不再取消/覆盖上一段正式翻译；Rust FIFO 按段收尾，旧段 D 只补历史。
                    job.translationStatus = if (job.config.mode != 0) "等待译文…" else ""
                    if (stats.finalCount == 1L) DebugLog.event("asr.first_final", "capture_elapsed_ms=$elapsedMs")
                }
                is CaptionEffect.RefineApplied -> DebugLog.event("asr.refined", "id=${effect.seq}")
                is CaptionEffect.PreviewApplied -> {
                    if (!job.previewSeen) {
                        job.previewSeen = true
                        DebugLog.event("mt.first", "id=${effect.seq} after_final_ms=${now - job.lastFinalAt}")
                    }
                }
                is CaptionEffect.StatusApplied -> {
                    val code = effect.code
                    // Rust 已结束/回退该活动正式请求：取消对应真实传输，迟到回调在 Rust 不再有效。
                    if (effect.seq == job.activeFinalSeq && job.transport != null &&
                        (code == "loading" || code == "translating" || isTerminalTranslation(code))) {
                        job.transport?.cancel()
                        job.transport = null
                        job.response.set(null)
                        job.activeFinalSeq = 0L
                    }
                    // 只有当前可见的最新段能更新顶部总状态；旧段状态只由历史层就地展示。
                    if (effect.seq == job.seq) {
                        job.translationStatus = when (code) {
                            "loading" -> "正在加载端侧翻译模型…"
                            "translating" -> "正在本地翻译…"
                            "cloud" -> "云端翻译"
                            "offline" -> "端侧翻译"
                            "fallback" -> "云端不可用 · 已改用端侧翻译"
                            "cache" -> "本次会话缓存"
                            "missing" -> "未安装翻译模型 · 仅显示原文"
                            "off" -> "仅显示原文"
                            "queue_overflow" -> "翻译排队已满 · 本段未翻译"
                            "incomplete_steps", "incomplete_timeout", "incomplete_input",
                            "incomplete_decode", "incomplete" -> "译文不完整 · 本段未译出全文"
                            else -> "翻译暂不可用 · 保留原文"
                        }
                        val logCode = if (code in setOf("cloud", "offline", "fallback", "cache", "missing",
                                "loading", "translating", "off", "queue_overflow", "incomplete_steps",
                                "incomplete_timeout", "incomplete_input", "incomplete_decode")) code else "unavailable"
                        DebugLog.event("mt.state", "id=${effect.seq} code=$logCode")
                    }
                }
                is CaptionEffect.DoneApplied -> {
                    if (effect.seq == job.activeFinalSeq) {
                        job.transport?.cancel()
                        job.transport = null
                        job.response.set(null)
                        job.activeFinalSeq = 0L
                    }
                    if (effect.seq == job.seq) {
                        job.translationStatus = when (effect.provider) {
                            "cache" -> "本次会话缓存"
                            "cloud" -> "云端翻译"
                            "offline" -> "端侧翻译"
                            "fallback" -> "云端不可用 · 已改用端侧翻译"
                            else -> "翻译完成"
                        }
                        DebugLog.event("mt.done", "id=${effect.seq} provider=${providerLogName(effect.provider)}")
                    }
                }
                is CaptionEffect.CloudRequested -> {
                    // 正式翻译由单个执行者顺序请求；按活动请求身份路由，不因最新可见 seq 变化丢弃旧 C。
                    if (job.config.mode == 2 && TranslationCapabilities.cloudSupports(effect.direction)) {
                        runCloud(job, effect.seq, effect.direction, effect.text)
                    } else {
                        DebugLog.warn("mt.cloud_rejected", "id=${effect.seq} reason=capability_gate")
                    }
                }
                is CaptionEffect.DraftCancelRequested -> {
                    job.draftTransports.remove(effect.requestId)?.cancel()
                    DebugLog.event("draft.cancelled", "request=${effect.requestId} reason=${if (effect.reason == "deadline") "deadline" else "other"}")
                }
                is CaptionEffect.EngineStopped -> {
                    // 不把 JNI 载荷传到日志或 UI，即使当前实现只返回固定错误文本。
                    fallbackRecognition(job, "engine_runtime_failed", "端侧识别发生错误。")
                    return
                }
                is CaptionEffect.OverflowReported -> DebugLog.warn(
                    "caption.overflow",
                    "dropped=${effect.dropped} first=${effect.firstSeq ?: "none"} last=${effect.lastSeq ?: "none"}"
                )
                is CaptionEffect.DraftApplied ->
                    DebugLog.event("draft.applied", "id=${effect.utteranceId} span=${effect.spanId}")
                is CaptionEffect.DraftCloudRequested -> {
                    if (DraftRouting.mayTransmitDraft(
                            DraftRouting.route(job.config.mode, job.hasLocal, job.config.allowCloudDraft),
                            job.config.mode == 2, job.config.allowCloudDraft
                        )) {
                        if (TranslationCapabilities.cloudSupports(effect.direction)) {
                            runDraftCloud(job, effect.requestId, effect.direction, effect.text)
                        } else {
                            DebugLog.warn("mt.draft_rejected", "request=${effect.requestId} reason=capability_gate")
                        }
                    }
                }
                CaptionEffect.Ignored -> Unit
            }
            // 有字幕变化时节流写活动检查点；真正的完成文件只在会话结束时原子产生。
            scheduleCheckpoint(job)
        }
    }

    private fun providerLogName(provider: String): String = when (provider) {
        "cache", "cloud", "offline", "fallback" -> provider
        else -> "other"
    }

    private fun isTerminalTranslation(code: String): Boolean =
        code in setOf("missing", "unavailable", "off", "disabled", "queue_overflow", "draft_failed", "incomplete") ||
            code.startsWith("incomplete_")

    /**
     * 单执行者顺序发起正式云端请求：按活动请求身份（seq）路由，新 F 不清响应/不取消旧 C。
     * 正式请求结束、回退或终态失败后旧回调失效；停止/撤权时由会话统一取消全部传输。
     */
    private fun runCloud(job: Session, id: Long, direction: TranslationDirection, source: String) {
        if (job.stopRequested || job.config.mode != 2 ||
            !TranslationCapabilities.cloudSupports(direction)) return
        job.transport?.cancel()
        job.response.set(null)
        val call = CloudTransport(job.config)
        job.transport = call
        job.activeFinalSeq = id
        fun publish(text: String, done: Boolean) {
            if (!job.stopRequested && job.transport === call && job.activeFinalSeq == id) {
                job.response.set(CloudEvent(id, text, done))
                if (done) {
                    job.transport = null
                    job.activeFinalSeq = 0L
                }
            }
        }
        val work = Runnable {
            if (job.stopRequested || job.transport !== call || job.activeFinalSeq != id) return@Runnable
            try { publish(call.translate(source, direction) { publish(it, false) }, true) }
            catch (_: Exception) { publish("", true) }
        }
        try { Thread(work, "SubtitleLite-cloud").start() }
        catch (_: RuntimeException) { publish("", true) }
    }

    /** 独立请求号路由云端预译；不读写正式请求的单槽，不因新 F 取消旧草稿。 */
    private fun runDraftCloud(job: Session, requestId: Long, direction: TranslationDirection, source: String) {
        if (job.stopRequested || !DraftRouting.mayTransmitDraft(
                DraftRouting.route(job.config.mode, job.hasLocal, job.config.allowCloudDraft),
                job.config.mode == 2, job.config.allowCloudDraft
            ) || !TranslationCapabilities.cloudSupports(direction)) return
        val call = CloudTransport(job.config)
        if (job.draftTransports.putIfAbsent(requestId, call) != null) return
        fun publish(text: String, done: Boolean) {
            if (!job.stopRequested && job.draftTransports[requestId] === call) {
                job.draftResponse.add(DraftCloudEvent(requestId, text, done))
                if (done) job.draftTransports.remove(requestId, call)
            }
        }
        val work = Runnable {
            if (job.stopRequested || job.draftTransports[requestId] !== call) return@Runnable
            try {
                publish(call.translate(source, direction) { publish(it, false) }, true)
            } catch (_: Exception) {
                publish("", true)
            }
        }
        try {
            Thread(work, "SubtitleLite-draft-cloud").start()
        } catch (_: RuntimeException) {
            publish("", true)
        }
    }

    private fun transcriptSnapshot(job: Session, now: Long): TranscriptSession {
        val loaded = job.configLoaded
        val config = job.config
        val mode = if (loaded) config.mode else TranslationSettings.mode(this)
        val source = if (loaded) config.source else TranslationSettings.source(this)
        val target = if (loaded) config.target else TranslationSettings.target(this)
        val modeLabel = when (mode) {
            0 -> "仅原文"
            1 -> "本地翻译"
            else -> "云端翻译"
        }
        val direction = if (mode == 0) "不翻译（仅原文）" else LanguageSettings.describe(source, target)
        return TranscriptSession(
            key = job.transcriptKey,
            sessionId = job.history.sessionId,
            startedAtMs = job.startedAtMs,
            endedAtMs = now,
            modeLabel = modeLabel,
            directionLabel = direction,
            entries = job.history.transcriptEntries()
        )
    }

    /** 主线程在历史关闭前调用；单线程执行器保证与之前排队的检查点保持顺序，同 key 只结算一次。 */
    private fun settleTranscript(job: Session) {
        if (transcriptSettlementStarted) return
        transcriptSettlementStarted = true
        if (job.transcriptKey.isEmpty()) return
        val snapshot = try {
            transcriptSnapshot(job, System.currentTimeMillis())
        } catch (_: RuntimeException) {
            DebugLog.warn("transcript.save_failed", "stage=snapshot")
            return
        }
        val store = Persistence.transcriptStore(applicationContext)
        val count = snapshot.entries.size
        submitTranscript {
            try {
                val saved = store.complete(snapshot)
                if (saved == null) DebugLog.event("transcript.not_saved", "reason=empty")
                else DebugLog.event("transcript.saved", "entries=$count")
            } catch (_: Exception) {
                DebugLog.warn("transcript.save_failed", "stage=complete")
            }
        }
    }

    /** 采集线程调用，最多每秒提交一次；执行时若已进入结算则跳过，由完成文件覆盖/淘汰活动检查点。 */
    private fun scheduleCheckpoint(job: Session) {
        if (job.stopRequested || transcriptSettlementStarted || job.transcriptKey.isEmpty()) return
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed - job.lastCheckpointAt < 1_000L) return
        if (!job.checkpointQueued.compareAndSet(false, true)) return
        job.lastCheckpointAt = elapsed
        val snapshot = try {
            transcriptSnapshot(job, System.currentTimeMillis())
        } catch (_: RuntimeException) {
            job.checkpointQueued.set(false)
            return
        }
        if (snapshot.entries.isEmpty()) {
            job.checkpointQueued.set(false)
            return
        }
        val store = Persistence.transcriptStore(applicationContext)
        submitTranscript {
            try {
                if (!job.stopRequested && !transcriptSettlementStarted) store.checkpoint(snapshot)
            } catch (_: Exception) {
                DebugLog.warn("transcript.checkpoint_failed", "stage=write")
            } finally {
                job.checkpointQueued.set(false)
            }
        }
    }

    private fun fallbackRecognition(job: Session, reason: String, detail: String) {
        DebugLog.warn("asr.fallback", "reason=$reason")
        job.history.onEngineStopped(SystemClock.elapsedRealtime())
        job.transport?.cancel()
        job.transport = null
        job.activeFinalSeq = 0L
        job.response.set(null)
        job.draftTransports.values.forEach { it.cancel() }
        job.draftTransports.clear()
        job.draftResponse.clear()
        job.recognition = job.recognition.copy(
            phase = RecognitionPhase.FALLBACK,
            detail = detail
        )
    }

    private fun finishCapture(job: Session, failure: String?) {
        if (session !== job) return
        DebugLog.event("capture.summary", "input_hz=${job.rate} peak_rms=${job.peak}")
        // 和 UI 请求在同一线程上取消，避免遗漏 worker 结束时晚到的按钮点击。
        if (job.wavRequested) {
            job.wavRequested = false
            setExportResult("未保存 WAV：采集已停止。")
        }
        if (failure != null) {
            stopFailed = true
            stopDetail = failure
        }
        finishStop()
    }

    private fun buildRecord(config: AudioPlaybackCaptureConfiguration, rate: Int): AudioRecord? {
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return null
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        var record: AudioRecord? = null
        var usable = false
        try {
            val candidate = AudioRecord.Builder().setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimum * 2, 4096))
                .setAudioPlaybackCaptureConfig(config).build()
            record = candidate
            usable = candidate.state == AudioRecord.STATE_INITIALIZED && candidate.sampleRate == rate &&
                candidate.channelCount == 1 && candidate.audioFormat == AudioFormat.ENCODING_PCM_16BIT
            return if (usable) candidate else null
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "设备无法以 $rate Hz 采集播放音频", failure)
            return null
        } catch (failure: IllegalStateException) {
            Log.w(TAG, "设备无法以 $rate Hz 采集播放音频", failure)
            return null
        } finally {
            if (!usable) record?.let { closeRecord(it) }
        }
    }

    private fun startRecording(record: AudioRecord): Boolean = try {
        record.startRecording()
        record.recordingState == AudioRecord.RECORDSTATE_RECORDING
    } catch (failure: IllegalArgumentException) {
        Log.w(TAG, "设备无法以 ${record.sampleRate} Hz 开始采集播放音频", failure)
        false
    } catch (failure: IllegalStateException) {
        Log.w(TAG, "设备无法以 ${record.sampleRate} Hz 开始采集播放音频", failure)
        false
    }

    private fun closeRecord(record: AudioRecord) {
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "AudioRecord 停止失败，继续释放", failure)
        } finally {
            try {
                record.release()
            } catch (failure: RuntimeException) {
                Log.e(TAG, "AudioRecord 释放失败", failure)
            }
        }
    }

    private fun destroyHandle(handle: Long): Boolean {
        try {
            NativeCapture.destroy(handle)
            return true
        } catch (failure: LinkageError) {
            Log.e(TAG, "音频处理核心清理失败", failure)
        } catch (failure: RuntimeException) {
            Log.e(TAG, "音频处理核心清理失败", failure)
        }
        return false
    }

    private fun snapshotAndSave(handle: Long) {
        // Rust 句柄只由采集线程拥有；推送、轮询、快照和销毁始终串行。
        var wav: ByteArray? = null
        var passedToWriter = false
        try {
            val snapshot = NativeCapture.snapshotWav(handle)
            wav = snapshot
            if (snapshot == null) {
                publishExport("未保存 WAV：生成快照失败。")
                return
            }
            if (snapshot.size <= WAV_HEADER_BYTES) {
                publishExport("未保存 WAV：没有可保存的 PCM 数据。")
                return
            }
            // 任何时刻只允许一次手动快照；磁盘 I/O 不阻塞采集或主线程。
            Thread({ writeWav(snapshot) }, "SubtitleLite-WAV").start()
            passedToWriter = true
        } catch (failure: LinkageError) {
            Log.w(TAG, "生成调试 WAV 失败", failure)
            publishExport("未保存 WAV：无法生成调试快照。")
        } catch (failure: RuntimeException) {
            Log.w(TAG, "生成调试 WAV 失败", failure)
            publishExport("未保存 WAV：无法生成调试快照。")
        } finally {
            if (!passedToWriter) wav?.fill(0)
        }
    }

    private fun writeWav(wav: ByteArray) {
        var staging: File? = null
        var result = "未保存 WAV：应用私有存储写入失败。"
        try {
            val dir = noBackupFilesDir ?: throw IOException("No private directory available for WAV export")
            val target = File(dir, WAV_NAME)
            val temporary = File(dir, "$WAV_NAME.new")
            staging = temporary
            FileOutputStream(temporary).use { output ->
                output.write(wav)
                output.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            staging = null
            result = "已保存 16 kHz WAV：应用私有目录 no_backup/$WAV_NAME"
        } catch (failure: IOException) {
            Log.w(TAG, "写入调试 WAV 失败", failure)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "写入调试 WAV 失败", failure)
        } finally {
            staging?.let { deleteStaging(it) }
            wav.fill(0)
            publishExport(result)
        }
    }

    private fun deleteStaging(file: File) {
        try {
            Files.deleteIfExists(file.toPath())
        } catch (failure: IOException) {
            Log.w(TAG, "无法清理应用私有目录中的 WAV 暂存文件", failure)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "无法清理应用私有目录中的 WAV 暂存文件", failure)
        }
    }

    private fun publishExport(result: String) {
        main.post { setExportResult(result) }
    }
}
