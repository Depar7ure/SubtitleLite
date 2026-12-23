package com.harness.subtitlelite

internal object NativeCapture {
    init {
        System.loadLibrary("subtitle_core")
    }

    // 实采速率为 16k 或 48k；本地核心负责统一为 16k、RMS 和内存环形缓冲。
    // JNI 按静态方法绑定到 com.harness.subtitlelite.NativeCapture。
    @JvmStatic external fun create(rate: Int): Long
    // 模型初始化由采集线程在读取 PCM 前发起，后续推理由 Rust 工作线程处理。
    @JvmStatic external fun enableAsr(handle: Long, modelDirectory: String, mode: Int, target: Int,
        local: Boolean, refine: Boolean): Boolean
    @JvmStatic external fun cloudResult(handle: Long, seq: Long, utf8: ByteArray, done: Boolean)
    @JvmStatic external fun push(handle: Long, samples: ShortArray, count: Int): Int
    // P/E 是临时原文和引擎错误；F/R/T/S/C 带句号序列，分别为定稿/精修/译文/状态/网络请求。
    @JvmStatic external fun pollAsr(handle: Long): String?
    @JvmStatic external fun snapshotWav(handle: Long): ByteArray?
    @JvmStatic external fun destroy(handle: Long)
}
