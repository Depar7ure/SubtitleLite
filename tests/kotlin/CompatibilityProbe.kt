package com.harness.subtitlelite

/**
 * 仅使用 v1.0.0 已公开纯逻辑接口的兼容探针：可在旧基线与新版上运行同一份断言，
 * 用来留下“旧版失败 → 新版通过”的可重复证据。不访问设备、模型或网络。
 */
fun main() {
    test("PROBE-01 新 F 不清空上一条正式翻译的待译状态与合法预览") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFirst.", 10)
        timeline.wire("T\t1\t旧预览", 20)
        timeline.wire("F\t2\tSecond.", 30)
        val first = timeline.history.view().entries[0]
        expect(TranslationState.TRANSLATING, first.translationState, "old pending keeps translating")
        expect("旧预览", first.translation, "old formal preview preserved")
        expect("Second.", timeline.history.snapshot().finalEntry?.original, "live stays newest")
    }

    test("PROBE-02 重复/退化进度不改写历史版本也不报告为已接受状态") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tHELLO.", 1)
        timeline.wire("T\t1\t半截预览", 2)
        expect(CaptionEffect.StatusApplied(1, "translating"), timeline.wire("S\t1\ttranslating", 3), "real progress")
        val before = timeline.history.read()
        val duplicate = timeline.wire("S\t1\ttranslating", 4)
        expect(CaptionEffect.Ignored, duplicate, "empty/repeated progress is not accepted")
        expect(before, timeline.history.read(), "no state churn for ignored status")
        val unknown = CaptionTimeline(true)
        unknown.wire("F\t2\tHELLO.", 1)
        expect(CaptionEffect.Ignored, unknown.wire("S\t2\toffline", 2), "success-source status is not a final")
    }

    test("PROBE-03 T 与旧 V 文本相同也锁定为正式来源，慢 V 不可回滚") {
        val timeline = CaptionTimeline(true)
        timeline.wire("P\tu=21\tr=1\tSame text", 1)
        timeline.wire("V\t21\t1\t1\t1\t0\t9\t同文", 2)
        timeline.wire("F\t4\tu=21\tr=1\tSame text", 3)
        timeline.wire("T\t4\t同文", 4)
        timeline.wire("V\t21\t2\t1\t2\t0\t9\t慢 V", 5)
        val entry = timeline.history.snapshot().finalEntry
        expect("同文", entry?.translation, "equal-text T must not be overwritten by later V")
    }

    test("PROBE-05 追加未译尾词/修正尾词时，已覆盖 UTF-8 区间的 V 不被误清") {
        val timeline = CaptionTimeline(true)
        timeline.wire("P\tu=30\tr=1\tThe central ban", 100)
        timeline.wire("V\t30\t1\t1\t1\t0\t12\t央行", 120)
        timeline.wire("P\tu=30\tr=2\tThe central bin", 130)
        expect("央行", timeline.history.snapshot().liveDraft?.translation,
            "covered [0,12) unchanged, keep V")
        timeline.wire("P\tu=30\tr=3\tA central bin", 140)
        expect(null, timeline.history.snapshot().liveDraft?.translation,
            "changed covered bytes must clear V")
    }

    test("PROBE-06 已确定失败的旧尝试不能由迟到 D 复活为 COMPLETE") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t6\tLong.", 1)
        timeline.wire("S\t6\tmissing", 2)
        val late = timeline.wire("D\t6\tcloud\t迟到成功", 3)
        expect(CaptionEffect.Ignored, late, "late D after missing is ignored")
        val entry = timeline.history.snapshot().finalEntry
        expect(TranslationState.MISSING, entry?.translationState, "terminal failure kept")
        expect(null, entry?.translation, "no late body")
    }
    finishTests("compatibility-probe")
}
