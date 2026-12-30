package com.harness.subtitlelite

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 应用私有的普通用户日志与会话 TXT 目录；与 DebugJournal（进程内调试快照）分开。 */
internal object Persistence {
    private val initialized = AtomicBoolean(false)

    fun logDirectory(context: Context): File = File(context.applicationContext.filesDir, "run_logs")
    fun transcriptDirectory(context: Context): File = File(context.applicationContext.filesDir, "transcripts")
    fun transcriptStore(context: Context): TranscriptStore = TranscriptStore(transcriptDirectory(context), 5)
    fun logStore(context: Context): RotatingLogStore? {
        return try {
            RunLog.attach(logDirectory(context))
            RunLog.current()
        } catch (_: RuntimeException) {
            null
        }
    }

    /** 首次进入进程时挂接运行日志并幂等恢复残留活动会话检查点；不创建任何外部存储权限。 */
    fun initialize(context: Context) {
        try {
            RunLog.attach(logDirectory(context))
        } catch (_: RuntimeException) {
            // 日志挂接失败只影响运行元数据，不能阻断主界面或记录页。
        }
        if (!initialized.compareAndSet(false, true)) return
        val recovered = try {
            transcriptStore(context).recover()
        } catch (_: Exception) {
            -1
        }
        try {
            DebugLog.event("transcript.recovered", "count=$recovered")
        } catch (_: RuntimeException) {
            // 记录初始化结果本身失败也不能让 Activity 启动失败。
        }
    }
}
