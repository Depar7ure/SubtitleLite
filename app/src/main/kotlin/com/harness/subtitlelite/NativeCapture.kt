package com.harness.subtitlelite

internal object NativeCapture {
    init {
        System.loadLibrary("subtitle_core")
    }

    // 实采速率为 16k 或 48k；本地核心负责统一为 16k、RMS 和内存环形缓冲。
    // JNI 按静态方法绑定到 com.harness.subtitlelite.NativeCapture。
    @JvmStatic external fun create(rate: Int): Long
    // 模型初始化由采集线程在读取 PCM 前发起，后续推理由 Rust 工作线程处理。
    @JvmStatic external fun enableAsr(handle: Long, modelDirectory: String, mode: Int, source: Int, target: Int,
        boundaryProfile: Int,
        local: Boolean, refine: Boolean, allowCloudDraft: Boolean): Boolean
    @JvmStatic external fun cloudResult(handle: Long, seq: Long, utf8: ByteArray, done: Boolean)
    @JvmStatic external fun cloudDraftResult(handle: Long, requestId: Long, utf8: ByteArray, done: Boolean)
    @JvmStatic external fun push(handle: Long, samples: ShortArray, count: Int): Int
    // 线协议：P 临时原文；E 引擎错误；F/R/T/S/C 带 seq，分别为定稿/精修/流式预览/状态/云端请求。
    // D\tseq\tprovider\t正文 是成功终态（正文允许制表符）；O\tcount\tfirstSeq\tlastSeq 是溢出元数据。
    // 原生生产端与这里的事件约定必须成组升级；所有正文都只在内存中交给字幕历史，不写入日志。
    @JvmStatic external fun pollAsr(handle: Long): String?
    @JvmStatic external fun snapshotWav(handle: Long): ByteArray?
    @JvmStatic external fun destroy(handle: Long)
}
