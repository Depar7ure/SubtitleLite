package com.harness.subtitlelite

import java.io.File
import java.nio.file.Files

private fun formatterSamples(): List<Pair<String, String>> = listOf(
    "HELLO, i AM HERE. ARE YOU? yes!" to "Hello, I am here. Are you? Yes!",
    "“i’M READY,” i SAID. i'LL GO." to "“I’m ready,” I said. I'll go.",
    "TEST 2.5 IS LIVE. we USE WIFI AND NASA" to "Test 2.5 is live. We use wifi and nasa",
    "今天用 AI。hello 世界！i LOVE it" to "今天用 ai。Hello 世界！I love it",
    "I" to "I",
    "INSIDE i" to "Inside I",
    "INSIDE IS QUIET" to "Inside is quiet"
)

private fun formattingTests() {
    test("A1 表驱动原文样本与幂等性") {
        for ((input, expected) in formatterSamples()) {
            expect(expected, CaptionFormatter.format(input), "format($input)")
            expect(expected, CaptionFormatter.format(expected), "idempotent($expected)")
        }
    }
    test("A1 标点、换行、括号和数字小数边界") {
        expect("One. Two\nThree. I'm ready", CaptionFormatter.format("ONE. two\nTHREE. i'm ready"), "newline sentence")
        expect("(Hello) I’m here", CaptionFormatter.format("(hello) i’m HERE"), "brackets")
        expect("1.5 is ok", CaptionFormatter.format("1.5 IS ok"), "decimal stays one sentence")
        expect("Version 2.5! Then ok", CaptionFormatter.format("VERSION 2.5! THEN OK"), "terminal vs decimal")
        expect("Hello, world", CaptionFormatter.format("HELLO, WORLD"), "comma does not recapitalize")
        expect("I'm ready. I—ok", CaptionFormatter.format("i'm READY. i—OK"), "punctuation glyph preserved")
        expect("今天 ai 可用。Next", CaptionFormatter.format("今天 AI 可用。NEXT"), "Chinese begins sentence")
        expect("We know I’ve done it. I’ll go", CaptionFormatter.format("we know i’VE DONE IT. i’LL GO"), "curly contractions")
        expect("Ios inside wifi", CaptionFormatter.format("iOS inside WIFI"), "iOS only word start is sentence-cased")
        expect("Inside wifi. Is it?", CaptionFormatter.format("INSIDE WIFI. IS IT?"), "no proper-noun guesses")
    }
    test("A1 首帧即格式化，翻译正文和输入不改") {
        val timeline = CaptionTimeline(true)
        expect(CaptionEffect.PartialAccepted(1), timeline.wire("P\tI", 100L), "first partial")
        expect("I", timeline.history.snapshot().partial, "first frame")
        timeline.wire("P\tINSIDE i", 110L)
        expect("Inside I", timeline.history.snapshot().partial, "recased whole partial")
        timeline.wire("F\t1\tINSIDE IS QUIET", 120L)
        val entry = timeline.history.view().entries.single()
        expect("Inside is quiet", entry.original, "final formatted")
        expect("", timeline.history.snapshot().partial, "final clears temporary")
        timeline.wire("T\t1\ti'M NASA and WIFI", 130L)
        expect("i'M NASA and WIFI", timeline.history.snapshot().finalEntry?.translation, "preview untouched")
        timeline.wire("D\t1\tcache\ti'M NASA and WIFI", 140L)
        expect("i'M NASA and WIFI", timeline.history.snapshot().finalEntry?.translation, "translation untouched")
        val refined = CaptionTimeline(false)
        refined.wire("F\t1\tHELLO, i AM HERE.", 10)
        refined.wire("R\t1\t“i’M READY,” i SAID.", 20)
        val e = refined.history.view().entries.single()
        expect("“I’m ready,” I said.", e.original, "R shared display formatting")
        expect(TranslationState.ORIGINAL_ONLY, e.translationState, "R still works with translation off")
    }
}

private fun historyCoreTests() {
    test("A2 两句同文、精修、预览与 D 终态、迟到 T1") {
        val timeline = CaptionTimeline(true)
        expect(CaptionEffect.FinalAccepted(1), timeline.wire("F\t1\tHELLO, i AM HERE.", 10), "F1")
        expect(CaptionEffect.RefineApplied(1, true),
            timeline.wire("R\t1\tHELLO, i AM HERE. ARE YOU? YES!", 11), "R1")
        timeline.wire("T\t1\t云端半句", 12)
        expect(TranslationState.TRANSLATING, timeline.history.snapshot().finalEntry?.translationState, "preview not done")
        val versionBeforePreview = timeline.history.view().version
        timeline.wire("T\t1\t云端半句还在生成", 13)
        expect(versionBeforePreview, timeline.history.view().version, "streaming preview does not rebuild list version")
        expect(TranslationState.TRANSLATING, timeline.history.snapshot().finalEntry?.translationState, "T stays preview")
        expect(CaptionEffect.DoneApplied(1, "cloud"),
            timeline.wire("D\t1\tcloud\t第一句最终\t译文包含制表符", 14), "D1")
        expect(CaptionEffect.FinalAccepted(2), timeline.wire("F\t2\tHELLO, i AM HERE. ARE YOU? YES!", 15), "F2 same text")
        timeline.wire("T\t2\t第二句半句", 16)
        expect(CaptionEffect.DoneApplied(2, "offline"),
            timeline.wire("D\t2\toffline\t第二句最终", 17), "D2")
        val version = timeline.history.view().version
        val beforeLate = timeline.history.read()
        expect(CaptionEffect.Ignored, timeline.wire("T\t1\t迟到的预览", 18), "late T1 dropped")
        expect(version, timeline.history.view().version, "late T does not publish list")
        expect(beforeLate, timeline.history.read(), "late T does not mutate snapshots")
        expect(CaptionEffect.Ignored, timeline.wire("R\t1\tSHOULD NOT APPLY", 19), "R after confirmed final rejected")
        val view = timeline.history.view()
        expect(2, view.entries.size, "exactly two segments")
        expect("Hello, I am here. Are you? Yes!", view.entries[0].original, "refined first original")
        expect("第一句最终\t译文包含制表符", view.entries[0].translation, "first final full text with tab")
        expect(TranslationState.COMPLETE, view.entries[0].translationState, "first complete")
        expect("Hello, I am here. Are you? Yes!", view.entries[1].original, "same text different seq retained")
        expect("第二句最终", view.entries[1].translation, "second independent final")
        expect(2L, timeline.history.snapshot().finalEntry?.seq, "live stays at second")
        expect("", timeline.history.snapshot().partial, "live has no temporary")
        expect(2, timeline.history.view().newestSeq, "list newest seq remains 2")
    }
    test("A2 F 去重、R 清失配译文、旧段可收结果但不覆盖实时") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFIRST.", 10)
        timeline.wire("P\tNEW LIVE", 11)
        timeline.wire("F\t1\tSTALE DUPLICATE", 12)
        expect("New live", timeline.history.snapshot().partial, "duplicate or older F does not clear live partial")
        expect(1, timeline.history.view().entries.size, "duplicate F does not append")
        timeline.wire("T\t1\t旧译文预览", 13)
        timeline.wire("R\t1\tFIRST, REFINED.", 14)
        val first = timeline.history.view().entries.single()
        expect("First, refined.", first.original, "R updates original in place")
        expect(null, first.translation, "R clears mismatched old translation")
        expect(TranslationState.WAITING, first.translationState, "R waits for fresh translation")
        timeline.wire("F\t2\tSECOND.", 15)
        // 新策略：新 F 只入队，不取消/清空上一条正式翻译；旧段仍在等待自己的终态。
        expect(TranslationState.WAITING, timeline.history.view().entries[0].translationState, "new F does not cancel old pending")
        expect(null, timeline.history.view().entries[0].translation, "old pending has no borrowed preview")
        expect(CaptionEffect.DoneApplied(1, "fallback"), timeline.wire("D\t1\tfallback\t旧段最终译文", 17), "old existing accepts final")
        expect(CaptionEffect.Ignored, timeline.wire("T\t1\t迟到旧预览", 18), "late preview after complete is ignored")
        val entries = timeline.history.view().entries
        expect("旧段最终译文", entries[0].translation, "old translation paired by seq")
        expect(TranslationState.COMPLETE, entries[0].translationState, "old final remains complete")
        expect("Second.", timeline.history.snapshot().finalEntry?.original, "old D does not overwrite live sentence")
        expect(null, timeline.history.snapshot().finalEntry?.translation, "live second still has no borrowed translation")
        expect(2L, timeline.history.snapshot().finalEntry?.seq, "live stays second")
        timeline.wire("D\t99\tcloud\t无对应段", 18)
        expect(2, timeline.history.view().entries.size, "D without segment never creates history")
    }
    test("A3 关闭翻译、缺模型、失败终态与无正文成功状态") {
        val off = CaptionTimeline(false)
        off.wire("F\t1\tHELLO.", 1)
        off.wire("T\t1\t不应进入", 2)
        off.wire("D\t1\tcloud\t不应进入", 3)
        off.wire("S\t1\tmissing", 4)
        val originalOnly = off.history.view().entries.single()
        expect(TranslationState.ORIGINAL_ONLY, originalOnly.translationState, "translation off")
        expect(null, originalOnly.translation, "no translation when off")
        off.wire("R\t1\tHELLO, REFINED.", 5)
        expect("Hello, refined.", off.history.view().entries.single().original, "R still works when off")

        val missing = CaptionTimeline(true)
        missing.wire("F\t1\tHELLO.", 1)
        missing.wire("S\t1\tmissing", 2)
        expect(TranslationState.MISSING, missing.history.snapshot().finalEntry?.translationState, "missing terminal")
        missing.wire("T\t1\t不应作为译文", 3)
        expect(null, missing.history.snapshot().finalEntry?.translation, "missing keeps original only")
        expect(TranslationState.MISSING, missing.history.snapshot().finalEntry?.translationState, "missing does not loop")

        val legacyStatus = CaptionTimeline(true)
        legacyStatus.wire("F\t1\tHELLO.", 1)
        legacyStatus.wire("S\t1\toffline", 2)
        expect(TranslationState.WAITING, legacyStatus.history.snapshot().finalEntry?.translationState, "source status alone is not final text")
        expect(null, legacyStatus.history.snapshot().finalEntry?.translation, "never guess body from status")
        legacyStatus.wire("D\t1\tcloud\t", 3)
        expect(TranslationState.WAITING, legacyStatus.history.snapshot().finalEntry?.translationState, "blank D cannot complete")
        legacyStatus.wire("D\t1\tcloud\t完整译文", 4)
        expect("完整译文", legacyStatus.history.snapshot().finalEntry?.translation, "D text completes")
    }
    test("A3 云端残片转本地被清除，最终只用本地译文") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tHELLO.", 1)
        timeline.wire("T\t1\t云端半截", 2)
        expect("云端半截", timeline.history.snapshot().finalEntry?.translation, "cloud preview")
        timeline.wire("S\t1\ttranslating", 3)
        expect(null, timeline.history.snapshot().finalEntry?.translation, "fallback clears cloud fragment")
        expect(TranslationState.TRANSLATING, timeline.history.snapshot().finalEntry?.translationState, "still in progress")
        timeline.wire("T\t1\t本地半截", 4)
        timeline.wire("D\t1\tfallback\t本地最终全文", 5)
        val entry = timeline.history.view().entries.single()
        expect("本地最终全文", entry.translation, "fallback final only")
        expect(TranslationState.COMPLETE, entry.translationState, "fallback complete")
        expect(1, timeline.history.view().entries.size, "D never appends")
    }
    test("A3 缓存命中、新句保留旧待译并各自收敛、溢出元数据") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tOLD.", 1)
        timeline.wire("T\t1\t旧预览", 2)
        timeline.wire("F\t2\tNEW.", 3)
        expect(TranslationState.TRANSLATING, timeline.history.view().entries[0].translationState, "old pending keeps translating")
        expect("旧预览", timeline.history.view().entries[0].translation, "old preview not cleared by new F")
        timeline.wire("T\t2\t缓存预览", 4)
        expect(CaptionEffect.DoneApplied(2, "cache"), timeline.wire("D\t2\tcache\t缓存最终", 5), "cache D")
        expect("缓存最终", timeline.history.snapshot().finalEntry?.translation, "cache final stored")
        expect(CaptionEffect.DoneApplied(1, "offline"), timeline.wire("D\t1\toffline\t旧段完成", 5), "late old D fills only its history")
        expect("旧段完成", timeline.history.view().entries[0].translation, "old final stored by seq")
        val before = timeline.history.read()
        val effects = listOf(
            timeline.wire("O\t3\t1\t3", 6),
            timeline.wire("S\t2\toffline", 7),
            timeline.wire("T\t2\t已完成后的旧预览", 8)
        )
        check(effects.first() is CaptionEffect.OverflowReported, "overflow decoded")
        expect(before.view.version, timeline.history.view().version, "overflow/duplicate preview do not rebuild rows")
        expect(3L, timeline.history.snapshot().overflowDropped, "dropped count observable")
        expect(1L, timeline.history.snapshot().overflowFirstSeq, "first gap")
        expect(3L, timeline.history.snapshot().overflowLastSeq, "last gap")
        expect("缓存最终", timeline.history.snapshot().finalEntry?.translation, "late preview cannot overwrite final")
    }
    test("共享样本 Kotlin 解码与 Rust 发出字段一致") {
        val vectors = wireVectors()
        expect(15, vectors.size, "shared fixture rows")
        for (vector in vectors) {
            val decoded = CaptionProtocol.decode(vector.wire)
            check(decoded != null, "decode ${vector.name}")
            when (vector.kind) {
                "P" -> {
                    if (vector.payload.startsWith("u=")) {
                        val f = vector.payload.split('\t', limit = 3)
                        expect(NativeEvent.Partial(f[2], f[0].removePrefix("u=").toLong(),
                            f[1].removePrefix("r=").toLong()), decoded, vector.name)
                    } else expect(NativeEvent.Partial(vector.payload), decoded, vector.name)
                }
                "E" -> expect(NativeEvent.EngineError(vector.payload), decoded, vector.name)
                "O" -> expect(NativeEvent.Overflow(3, 1, 3), decoded, vector.name)
                "F", "R", "T", "S" -> {
                    val parts = vector.payload.split('\t', limit = 2)
                    val seq = parts[0].toLong()
                    val rest = parts[1]
                    val expected = when (vector.kind) {
                        "F" -> if (rest.startsWith("u=")) {
                            val marker = rest.split('\t', limit = 3)
                            NativeEvent.Final(seq, marker[2], marker[0].removePrefix("u=").toLong(),
                                marker[1].removePrefix("r=").toLong())
                        } else NativeEvent.Final(seq, rest)
                        "R" -> NativeEvent.Refine(seq, rest)
                        "T" -> NativeEvent.Preview(seq, rest)
                        else -> NativeEvent.Status(seq, rest)
                    }
                    expect(expected, decoded, vector.name)
                }
                "D" -> {
                    val parts = vector.payload.split('\t', limit = 3)
                    expect(NativeEvent.Done(parts[0].toLong(), parts[1], parts[2]), decoded, vector.name)
                }
                "C" -> {
                    val parts = vector.payload.split('\t', limit = 4)
                    val direction = TranslationDirection(
                        LanguageCode.fromWire(parts[1]) ?: error("source code"),
                        LanguageCode.fromWire(parts[2]) ?: error("target code")
                    )
                    expect(NativeEvent.CloudRequest(parts[0].toLong(), direction, parts[3]), decoded, vector.name)
                }
                "V" -> {
                    val f = vector.payload.split('\t', limit = 7)
                    expect(NativeEvent.Draft(f[0].toLong(), f[1].toLong(), f[2].toLong(),
                        f[3].toLong(), f[4].toInt(), f[5].toInt(), f[6]), decoded, vector.name)
                }
                "Q" -> {
                    val f = vector.payload.split('\t', limit = 8)
                    val direction = TranslationDirection(
                        LanguageCode.fromWire(f[3]) ?: error("source code"),
                        LanguageCode.fromWire(f[4]) ?: error("target code")
                    )
                    expect(NativeEvent.DraftCloudRequest(f[0].toLong(), f[1].toLong(), f[2].toLong(),
                        direction, f[5].toInt(), f[6].toInt(), f[7]), decoded, vector.name)
                }
            }
        }
        expect("D\t2\tcloud\tHe said:\thello", fixtureWire("done_body_tabs"), "tabs retained")
        expect(null, CaptionProtocol.decode("D\t1\tcache"), "missing final text is malformed")
        expect(null, CaptionProtocol.decode("Z\t1\ttext"), "unknown kind")
    }
}

private fun capacityAndLifecycleTests() {
    test("A7 第 201 段淘汰最旧、序号与计数正确、旧段不复活") {
        val timeline = CaptionTimeline(true)
        for (seq in 1..201) {
            expect(CaptionEffect.FinalAccepted(seq.toLong()), timeline.wire("F\t$seq\tSENTENCE $seq.", seq.toLong()), "F$seq")
            if (seq % 3 == 0) timeline.wire("R\t$seq\tREFINED SENTENCE $seq.", seq + 1000L)
            if (seq % 2 == 0) timeline.wire("D\t$seq\tcloud\t翻译 $seq", seq + 2000L)
        }
        val view = timeline.history.view()
        expect(200, view.entries.size, "capacity")
        expect(2L, view.oldestSeq, "oldest after eviction")
        expect(201L, view.newestSeq, "newest")
        expect(1, view.evictedCount, "evicted count")
        expect(1L, view.lastEvictedSeq, "last evicted")
        expect("Sentence 2.", view.entries.first().original, "second retained")
        val version = view.version
        timeline.wire("R\t1\tRESURRECT", 9000)
        timeline.wire("T\t1\tRESURRECT", 9001)
        timeline.wire("D\t1\tcloud\tRESURRECT", 9002)
        expect(version, timeline.history.view().version, "evicted old events cannot resurrect")
        expect(200, timeline.history.view().entries.size, "still bounded")
        expect(null, timeline.history.snapshot().overflowFirstSeq, "normal eviction is not native overflow")
    }
    test("A7 原文、译文、临时文本各限 2000 UTF-16 单元且不拆代理对") {
        val ascii = "A".repeat(2500)
        expect(2000, CaptionText.clamp(ascii).length, "ASCII clamp")
        val emoji = "x" + "😀".repeat(1200)
        val clamped = CaptionText.clamp(emoji)
        expect(1999, clamped.length, "surrogate boundary backs off to 1999")
        check(!Character.isHighSurrogate(clamped.last()), "must not end with lone high surrogate")
        check(clamped.all { it <= '\uFFFF' } && clamped.isNotEmpty(), "non-empty")
        expect(clamped, CaptionText.clamp(clamped), "repeat clamp stable")
        val timeline = CaptionTimeline(true)
        timeline.wire("P\t$emoji", 1)
        expect(1999, timeline.history.snapshot().partial.length, "partial clamp")
        timeline.wire("F\t1\t${"b".repeat(2500)}", 2)
        expect(2000, timeline.history.snapshot().finalEntry?.original?.length, "final original clamp")
        timeline.wire("D\t1\tcloud\t${"译".repeat(2500)}", 3)
        expect(2000, timeline.history.snapshot().finalEntry?.translation?.length, "translation clamp")
        expect(2000, timeline.history.view().entries.single().original.length, "history original clamp")
    }
    test("A7 同会话关闭重开仍有历史，新会话从空开始") {
        val sessionOne = CaptionTimeline(true)
        sessionOne.wire("F\t1\tFIRST.", 10)
        sessionOne.wire("D\t1\tcloud\t第一句", 20)
        val reader = OverlayReader(sessionOne.history)
        reader.observe(30)
        reader.onHidden()
        reader.onShown()
        val reopened = reader.observe(40)
        expect(1, reopened.size, "same session history survives hide/show")
        expect("First.", reopened.displayedEntry?.original, "same session text survives")
        val sessionTwo = CaptionTimeline(true)
        sessionTwo.wire("P\tNEW", 50)
        expect(null, sessionTwo.history.snapshot().finalEntry, "new session starts empty")
        expect(0, sessionTwo.history.view().entries.size, "new session no old rows")
        check(sessionOne.history.sessionId != sessionTwo.history.sessionId, "session identity differs")
    }
    test("A8 停止清空、关闭后拒绝迟到事件；E 结束等待且保留已有原文") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFIRST.", 10)
        timeline.wire("D\t1\tcloud\t第一句", 11)
        timeline.wire("F\t2\tSECOND.", 12)
        timeline.wire("T\t2\t半截预览", 13)
        timeline.wire("P\t临时", 14)
        val finished = timeline.wire("E\toverloaded", 15)
        check(finished is CaptionEffect.EngineStopped, "E decoded")
        expect(TranslationState.UNAVAILABLE, timeline.history.snapshot().finalEntry?.translationState, "E ends pending wait")
        expect(null, timeline.history.snapshot().finalEntry?.translation, "E clears incomplete preview")
        expect("", timeline.history.snapshot().partial, "E clears live temporary")
        expect("Second.", timeline.history.view().entries.last().original, "E keeps original")
        expect("第一句", timeline.history.view().entries.first().translation, "E keeps already completed translation")
        expect(CaptionEffect.Ignored, timeline.wire("D\t2\tcloud\t迟到成功", 16), "events after E ignored")
        val afterE = timeline.history.read()
        timeline.history.close()
        expect(true, timeline.history.snapshot().closed, "close flag")
        expect(true, timeline.history.snapshot().engineStopped.not(), "close resets engine flag with cleared data")
        expect("", timeline.history.snapshot().partial, "close clears partial")
        expect(null, timeline.history.snapshot().finalEntry, "close clears final")
        expect(0, timeline.history.view().entries.size, "close clears list")
        expect(CaptionEffect.Ignored, timeline.wire("F\t3\tLATE.", 17), "closed rejects F")
        timeline.wire("P\tLATE", 18)
        timeline.wire("D\t3\tcloud\tLATE", 19)
        expect("", timeline.history.snapshot().partial, "closed rejects P")
        expect(0, timeline.history.view().entries.size, "closed rejects D")
        expect(true, afterE.live.engineStopped, "E snapshot retained for in-app original")
        val reader = OverlayReader(timeline.history)
        expect(false, reader.observe(20).mainVisible, "closed reader has no overlay")
    }
    test("A1/A3 纯逻辑不访问网络、偏好或持久化（仅只读数据接口）") {
        // 结构约束：阅读状态只依赖历史快照；这里验证翻页、放大与返回不会改历史或新增段落。
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFIRST.", 1)
        timeline.wire("D\t1\tcloud\t第一句", 2)
        val before = timeline.history.read()
        val reader = OverlayReader(timeline.history)
        reader.observe(3)
        reader.tapAdvance()
        reader.swipeOlder()
        reader.setExpanded(true)
        reader.tapAdvance()
        reader.anchorAt(1)
        reader.swipeNewer()
        reader.setExpanded(false)
        reader.returnLive()
        reader.observe(4)
        expect(before.live.finalCount, timeline.history.snapshot().finalCount, "reread never appends")
        expect(before.view.version, timeline.history.view().version, "reread never mutates history")
        expect(before.view.entries.single().translation, timeline.history.view().entries.single().translation, "reread reuses cached translation")
    }
}

private fun draftStreamingTests() {
    test("T5 预译授权路由：旧云端授权不发送临时原文，关闭翻译不路由，云端预译需独立同意") {
        expect(DraftRoute.NONE, DraftRouting.route(2, false, false), "legacy cloud consent")
        expect(DraftRoute.CLOUD, DraftRouting.route(2, false, true), "separate cloud draft consent")
        expect(DraftRoute.LOCAL, DraftRouting.route(2, true, false), "local model preferred")
        expect(DraftRoute.NONE, DraftRouting.route(0, true, true), "translation off")
        expect(DraftRoute.NONE, DraftRouting.route(1, false, true), "local missing")
        check(!DraftRouting.mayTransmitDraft(DraftRoute.NONE, true, true), "none never sends")
        check(!DraftRouting.mayTransmitDraft(DraftRoute.LOCAL, true, true), "local route never cloud sends")
        check(!DraftRouting.mayTransmitDraft(DraftRoute.CLOUD, true, false), "revoked consent blocks")
        check(DraftRouting.mayTransmitDraft(DraftRoute.CLOUD, true, true), "current bound consent allows")
    }
    test("M1 临时原文首帧可译：V 原位累计更新，F 接管，D 后草稿不复活") {
        val timeline = CaptionTimeline(true)
        expect(CaptionEffect.PartialAccepted(16),
            timeline.wire("P\tu=4\tr=1\tThe central bank", 100), "tagged partial")
        val before = timeline.history.read()
        expect(0, before.view.entries.size, "draft creates no history")
        expect(0L, before.live.finalCount, "draft does not count as final")
        expect("The central bank", before.live.liveDraft?.source, "draft is bound to current original")
        val first = timeline.wire("V\t4\t1\t1\t17\t0\t16\t央行", 1450)
        expect(CaptionEffect.DraftApplied(4, 1), first, "first valid draft")
        expect("央行", timeline.history.snapshot().liveDraft?.translation, "draft translation in live snapshot")
        expect(null, timeline.history.snapshot().finalEntry, "no fake F")
        expect(before.view.version, timeline.history.view().version, "V does not change history version")
        expect(0, timeline.history.view().entries.size, "V does not enter 200-entry history")
        expect(CaptionEffect.DraftApplied(4, 2),
            timeline.wire("V\t4\t2\t1\t18\t0\t16\t央行继续", 1500), "same source, new span/request revises translation")
        expect("央行继续", timeline.history.snapshot().liveDraft?.translation, "V updates same draft cumulatively")

        val f = timeline.wire("F\t7\tu=4\tr=1\tThe central bank", 1900)
        expect(CaptionEffect.FinalAccepted(7), f, "same utterance enters history only at F")
        val owned = timeline.history.snapshot()
        expect(7L, owned.finalEntry?.seq, "final seq")
        expect(4L, owned.finalEntry?.utteranceId, "F retains utterance id")
        expect(TranslationState.TRANSLATING, owned.finalEntry?.translationState, "existing draft moved to final preview slot")
        expect(owned.liveDraft?.translation, owned.finalEntry?.translation, "same preview text, not cleared then loaded")
        expect(CaptionEffect.DraftApplied(4, 3), timeline.wire("V\t4\t3\t1\t19\t0\t16\t央行已降息", 2100), "post-F draft updates same final")
        expect("央行已降息", timeline.history.snapshot().finalEntry?.translation, "in-place amplified preview")
        expect(CaptionEffect.DoneApplied(7, "offline"), timeline.wire("D\t7\toffline\t央行已降息", 2500), "terminal D")
        expect(null, timeline.history.snapshot().liveDraft, "D ends draft")
        expect(TranslationState.COMPLETE, timeline.history.snapshot().finalEntry?.translationState, "final complete")
        expect(CaptionEffect.Ignored, timeline.wire("V\t4\t4\t1\t20\t0\t23\t迟到草稿", 2600), "late V cannot revive")
        expect(1, timeline.history.view().entries.size, "still only one formal entry")
    }
    test("M1 同段版本、UTF-8 范围与 R/D 失配均使迟到 V 失效，首时钟记录不回退") {
        val timeline = CaptionTimeline(true)
        timeline.wire("P\tu=8\tr=3\t我们继续观察 inflation！", 100)
        val sourceBytes = "我们继续观察 inflation！".toByteArray(Charsets.UTF_8).size
        expect(CaptionEffect.Ignored, timeline.wire("V\t8\t1\t2\t5\t0\t$sourceBytes\t旧版本", 200), "old revision rejected")
        expect(CaptionEffect.Ignored, timeline.wire("V\t8\t1\t3\t6\t0\t${sourceBytes + 1}\t越界", 200), "out-of-range bytes rejected")
        expect(CaptionEffect.DraftApplied(8, 1),
            timeline.wire("V\t8\t1\t3\t7\t0\t$sourceBytes\t我们继续观察通胀", 500), "valid range accepted")
        expect(CaptionEffect.Ignored, timeline.wire("V\t8\t1\t3\t7\t0\t$sourceBytes\t我们继续观察通胀", 600), "identical SSE snapshot is not repeated")
        timeline.wire("R\t9\tCHANGED", 700) // no formal entry: ignored
        timeline.wire("F\t9\tu=8\tr=3\t我们继续观察 inflation！", 700)
        expect("我们继续观察通胀", timeline.history.snapshot().finalEntry?.translation, "preview transferred")
        timeline.wire("R\t9\t我们继续观察 Inflation。", 800)
        expect(null, timeline.history.snapshot().liveDraft, "R mismatches draft and drops it")
        expect(null, timeline.history.snapshot().finalEntry?.translation, "refined source cannot borrow old translation")
        expect(CaptionEffect.Ignored, timeline.wire("V\t8\t2\t3\t9\t0\t$sourceBytes\t迟到译文", 900), "old V after R ignored")
        timeline.wire("D\t9\tcloud\t最终译文", 1000)
        timeline.wire("V\t8\t3\t3\t10\t0\t$sourceBytes\tD 后迟到", 1100)
        expect("最终译文", timeline.history.snapshot().finalEntry?.translation, "D wins")
        expect(null, timeline.history.snapshot().liveDraft, "no draft after D")
    }
    test("M1 关闭翻译不接收 V；直接 F 与停止清理草稿，无正文泄露到错误来源") {
        val off = CaptionTimeline(false)
        off.wire("P\tu=1\tr=1\tHello there", 1)
        expect(CaptionEffect.Ignored, off.wire("V\t1\t1\t1\t2\t0\t11\t你好", 2), "off rejects V")
        expect(null, off.history.snapshot().liveDraft?.translation, "no translation when off")
        val direct = CaptionTimeline(true)
        direct.wire("F\t1\tu=3\tr=1\tHello there", 1)
        val waiting = direct.history.snapshot().finalEntry
        expect(TranslationState.WAITING, waiting?.translationState, "direct F starts waiting")
        direct.wire("V\t3\t1\t1\t4\t0\t11\t你好", 2)
        expect("你好", direct.history.snapshot().finalEntry?.translation, "direct F accepts valid draft")
        direct.wire("E\tstopped", 3)
        expect(null, direct.history.snapshot().liveDraft, "E clears draft")
        expect(TranslationState.UNAVAILABLE, direct.history.view().entries.single().translationState, "pending preview becomes unavailable")
        expect(null, direct.history.snapshot().finalEntry?.translation, "unfinished draft not kept as final")
    }
    test("M1.1 首词译文先显示；识别继续追加词时保留旧前缀并原位替换整句译文") {
        val timeline = CaptionTimeline(true)
        timeline.wire("P\tu=12\tr=1\tThe", 100)
        expect(CaptionEffect.DraftApplied(12, 1),
            timeline.wire("V\t12\t1\t1\t40\t0\t3\t这", 140), "first word visible immediately")
        expect("这", timeline.history.snapshot().liveDraft?.translation, "single-word draft")
        expect(CaptionEffect.PartialAccepted(16),
            timeline.wire("P\tu=12\tr=2\tThe central bank", 200), "more words recognized")
        expect("这", timeline.history.snapshot().liveDraft?.translation,
            "growing prefix keeps previous translation while next result is pending")
        // SSE 同一请求的后续累计包也可原位覆盖，不能被当成重复请求丢弃。
        expect(CaptionEffect.Ignored,
            timeline.wire("V\t12\t1\t1\t40\t0\t3\t这", 210), "identical SSE snapshot ignored")
        expect(CaptionEffect.DraftApplied(12, 2),
            timeline.wire("V\t12\t2\t2\t41\t0\t12\t央行", 230), "new whole-prefix request replaces old word")
        expect("央行", timeline.history.snapshot().liveDraft?.translation, "sentence translation replaces, not appends")
        expect(CaptionEffect.Ignored, timeline.wire("V\t12\t1\t1\t40\t0\t3\t旧请求迟到", 240), "older request span rejected")
        expect("央行", timeline.history.snapshot().liveDraft?.translation, "stale callback cannot roll back")
    }
}

/** v1.0.1 五项修复的纯逻辑回归：纯原文、统一选择器、V/T 优先级、队列终态、跨窗。 */
private fun repairV101Tests() {
    test("V101-A 纯原文化只出原文态与单行视图，无翻译占位或借用上句译文") {
        val off = CaptionTimeline(false)
        off.wire("P\tu=1\tr=1\tHello", 1)
        off.wire("V\t1\t1\t1\t10\t0\t5\t你好", 2)
        off.wire("F\t1\tu=1\tr=1\tHello", 3)
        off.wire("T\t1\t错误译文预览", 4)
        off.wire("D\t1\tcloud\t错误完成译文", 5)
        val read = off.history.read()
        expect(false, read.live.translationEnabled, "snapshot carries actual session mode")
        expect(TranslationState.ORIGINAL_ONLY, read.live.finalEntry?.translationState, "F in original-only")
        expect(null, read.live.finalEntry?.translation, "no T/D body accepted")
        expect(null, read.live.liveDraft?.translation, "no V accepted")
        val home = CaptionDisplaySelector.home(read.live, showTranslation = true)
        expect("Hello", home.final?.original, "original shown")
        expect(null, home.final?.translation, "selector also hides translation in original-only session")
        val lines = CaptionDisplaySelector.compact(read, following = true, showLivePartial = false, showTranslation = true)
        expect(listOf("Hello"), lines.map { it.original }, "compact one textual line")
        expect(null, lines.single().translation, "no translation line content")
        expect(CaptionEffect.Ignored, off.wire("T\t1\t再迟到的预览", 6), "late T still ignored")
    }

    test("V101-B 首页实时 P 只配对同轮 V；上句单独保留；F 后先 T 不被慢 V 覆盖") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFirst.", 10)
        timeline.wire("D\t1\tcloud\t第一句最终", 20)
        timeline.wire("P\tu=10\tr=1\tThe central bank", 30)
        expect(CaptionEffect.DraftApplied(10, 1),
            timeline.wire("V\t10\t1\t1\t1\t0\t16\t央行", 40), "current P V accepted")
        val withDraft = CaptionDisplaySelector.home(timeline.history.snapshot(), showTranslation = true)
        expect("The central bank", withDraft.partial?.original, "current partial")
        expect("央行", withDraft.partial?.translation, "current P pairs only its V")
        check(withDraft.finalIsPrevious, "final entry is marked previous while P visible")
        expect("First.", withDraft.final?.original, "previous original kept separately")
        expect("第一句最终", withDraft.final?.translation, "previous translation stays under previous label")

        val noDraft = CaptionTimeline(true)
        noDraft.wire("F\t1\tFirst.", 10)
        noDraft.wire("D\t1\tcloud\t第一句最终", 20)
        noDraft.wire("P\tu=11\tr=1\tNew words", 30)
        val bare = CaptionDisplaySelector.home(noDraft.history.snapshot(), showTranslation = true)
        expect("New words", bare.partial?.original, "new P without V shows its original")
        expect(null, bare.partial?.translation, "never borrow previous D under new P")
        check(bare.finalIsPrevious, "previous label flag")

        // F 接管草稿 → 正式流 T 优先于慢/旧 V，D 再原位替换。
        val final = CaptionTimeline(true)
        final.wire("P\tu=20\tr=1\tHello world", 100)
        final.wire("V\t20\t1\t1\t1\t0\t11\t草稿旧译", 110)
        expect(CaptionEffect.FinalAccepted(3), final.wire("F\t3\tu=20\tr=1\tHello world", 120), "F takes draft")
        expect(TranslationState.TRANSLATING, final.history.snapshot().finalEntry?.translationState, "draft is preview")
        expect("草稿旧译", final.history.snapshot().finalEntry?.translation, "draft preview moved with F")
        expect(CaptionEffect.PreviewApplied(3), final.wire("T\t3\t正式流预览", 130), "T accepted")
        expect("正式流预览", final.history.snapshot().finalEntry?.translation, "T replaces V")
        expect(PreviewOrigin.FINAL, final.history.snapshot().finalEntry?.previewOrigin, "origin tracked separately")
        expect(CaptionEffect.Ignored, final.wire("V\t20\t2\t1\t2\t0\t11\t迟到草稿覆盖", 140), "V cannot overwrite T")
        expect("正式流预览", final.history.snapshot().finalEntry?.translation, "T still wins")
        val compact = CaptionDisplaySelector.compact(final.history.read(), true, false, true)
        expect("正式流预览", compact.single().translation, "compact selector uses live T projection")
        expect(false, compact.single().draft, "T is formal preview not draft V")
        expect(CaptionEffect.DoneApplied(3, "offline"), final.wire("D\t3\toffline\t最终译文", 150), "D accepted")
        expect("最终译文", final.history.snapshot().finalEntry?.translation, "D replaces T")
        expect(CaptionEffect.Ignored, final.wire("V\t20\t3\t1\t3\t0\t11\tD 后草稿", 160), "V never revives after D")
        expect(CaptionEffect.Ignored, final.wire("T\t3\tD 后迟到 T", 170), "T never overwrites D")

        // T 与现有 V 文本恰好相同时，也必须切换来源为 FINAL，否则后续慢 V 仍会错误覆盖。
        val sameText = CaptionTimeline(true)
        sameText.wire("P\tu=21\tr=1\tSame text", 1)
        sameText.wire("V\t21\t1\t1\t1\t0\t9\t同文", 2)
        sameText.wire("F\t4\tu=21\tr=1\tSame text", 3)
        expect(CaptionEffect.PreviewApplied(4), sameText.wire("T\t4\t同文", 4), "equal T still becomes formal preview")
        expect(PreviewOrigin.FINAL, sameText.history.snapshot().finalEntry?.previewOrigin, "origin switches to FINAL even equal text")
        expect(CaptionEffect.Ignored, sameText.wire("V\t21\t2\t1\t2\t0\t9\t慢 V", 5), "slow V cannot overwrite equal-text T")
        expect("同文", sameText.history.snapshot().finalEntry?.translation, "T remains")
    }

    test("V101-B 追加尾词按已覆盖 UTF-8 区间保留 V，改入已覆盖区或 R 才清空") {
        val timeline = CaptionTimeline(true)
        timeline.wire("P\tu=30\tr=1\tThe central ban", 100)
        expect(CaptionEffect.DraftApplied(30, 1),
            timeline.wire("V\t30\t1\t1\t1\t0\t12\t央行", 120), "covered prefix V")
        expect(CaptionEffect.PartialAccepted(15),
            timeline.wire("P\tu=30\tr=2\tThe central bin", 130), "uncovered tail corrected")
        expect("央行", timeline.history.snapshot().liveDraft?.translation,
            "covered [0,12) unchanged, keep V instead of waiting for a resend")
        expect(CaptionEffect.Ignored, timeline.wire("V\t30\t1\t1\t1\t0\t12\t央行", 140), "duplicate V not revived")
        expect(CaptionEffect.PartialAccepted(13),
            timeline.wire("P\tu=30\tr=3\tA central bin", 150), "cover edit")
        expect(null, timeline.history.snapshot().liveDraft?.translation, "changed covered range clears V")

        val refined = CaptionTimeline(true)
        refined.wire("F\t5\tu=50\tr=1\tHello", 1)
        refined.wire("V\t50\t1\t1\t1\t0\t5\t你好", 2)
        refined.wire("T\t5\t正式流旧预览", 3)
        expect(CaptionEffect.RefineApplied(5, true), refined.wire("R\t5\tHELLO!", 4), "R accepted")
        val afterR = refined.history.snapshot().finalEntry
        expect(null, afterR?.translation, "R clears mismatched T/V")
        expect(null, afterR?.finalPreview, "R clears stored T")
        expect(2L, afterR?.sourceRevision, "source revision incremented")
        expect(CaptionEffect.Ignored, refined.wire("V\t50\t2\t2\t2\t0\t6\t迟到草稿", 5), "old revision V rejected")
    }

    test("V101-B/D 进度保留合法 V、云端 T 回退可恢复 V，失败终态不被旧回调复活") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t4\tu=40\tr=1\tWait", 1)
        timeline.wire("V\t40\t1\t1\t1\t0\t4\t等", 2)
        val withV = timeline.history.snapshot().finalEntry
        expect("等", withV?.translation, "V stored on final entry")
        expect(PreviewOrigin.DRAFT, withV?.previewOrigin, "origin DRAFT")
        expect(CaptionEffect.StatusApplied(4, "translating"), timeline.wire("S\t4\ttranslating", 3), "progress accepted")
        expect("等", timeline.history.snapshot().finalEntry?.translation, "S progress must not clear legal V")
        timeline.wire("T\t4\t正式流预览", 4)
        expect("正式流预览", timeline.history.snapshot().finalEntry?.translation, "T wins over V")
        timeline.wire("S\t4\ttranslating", 5)
        val fallback = timeline.history.snapshot().finalEntry
        expect("等", fallback?.translation, "cloud T discarded on local switch; valid draft V remains")
        expect(PreviewOrigin.DRAFT, fallback?.previewOrigin, "fallback origin draft")
        expect(null, fallback?.finalPreview, "failed cloud T cleared")
        expect(CaptionEffect.DoneApplied(4, "fallback"), timeline.wire("D\t4\tfallback\t等到了", 6), "final D")
        expect("等到了", timeline.history.snapshot().finalEntry?.translation, "D complete")
        expect(CaptionEffect.Ignored, timeline.wire("S\t4\tunavailable", 7), "late failure after D ignored")

        val failed = CaptionTimeline(true)
        failed.wire("F\t6\tu=60\tr=1\tLong", 1)
        expect(CaptionEffect.StatusApplied(6, "queue_overflow"), failed.wire("S\t6\tqueue_overflow", 2), "explicit failure")
        val bad = failed.history.snapshot().finalEntry
        expect(TranslationState.UNAVAILABLE, bad?.translationState, "queue full marks unavailable")
        expect("queue_overflow", bad?.failureReason, "reason kept for UI")
        check(CaptionPresentation.translation(bad, true).hint?.contains("排队") == true, "hint explains queue full")
        expect(CaptionEffect.Ignored, failed.wire("D\t6\tcloud\t迟到成功", 3), "terminal failure cannot be revived by D")
        expect(CaptionEffect.Ignored, failed.wire("V\t60\t1\t1\t2\t0\t4\t迟到草稿", 4), "terminal failure rejects V")
        expect(CaptionEffect.Ignored, failed.wire("S\t6\toffline", 5), "unknown success-source code is not a status change")
        expect(CaptionEffect.Ignored, failed.wire("S\t6\tqueue_overflow", 6), "duplicate terminal does not republish")
    }

    test("V101-C 草稿取消协议与跨轮状态/视图同帧选择") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFirst.", 10)
        timeline.wire("D\t1\tcache\t第一句最终", 20)
        timeline.wire("P\tu=70\tr=1\tLive words", 30)
        timeline.wire("V\t70\t1\t1\t1\t0\t10\t直播", 40)
        val read = timeline.history.read()
        val live = CaptionDisplaySelector.compact(read, following = true, showLivePartial = true, showTranslation = true)
        expect(listOf("First.", "Live words"), live.map { it.original }, "history + current draft")
        expect("直播", live.last().translation, "current V visible in compact")
        val expired = CaptionDisplaySelector.compact(read, following = true, showLivePartial = false, showTranslation = true)
        expect(listOf("First."), expired.map { it.original }, "expired P not revived")
        val reading = CaptionDisplaySelector.compact(read, following = false, showLivePartial = false, showTranslation = true)
        expect(listOf("First.", "Live words"), reading.map { it.original }, "manual reading keeps draft tail without stealing anchor")
        expect(CaptionEffect.PartialAccepted(10), timeline.wire("P\tu=70\tr=2\tLive words", 50), "same text new rev? no change")
        // 上面同文同 rev 被忽略，改用真正新 id 验证跨轮不沿用旧 D。
        val event = CaptionProtocol.decode("X\t42\tdeadline") ?: error("X draft cancel must decode")
        expect(NativeEvent.DraftCancel(42, "deadline"), event, "draft cancel wire")
        expect(CaptionEffect.DraftCancelRequested(42, "deadline"), timeline.apply(event, 60), "cancel effect routed")
        val e = CaptionProtocol.decode("X\t0\tdeadline")
        expect(null, e, "zero request id malformed")
    }
}

private fun recordsTemp(prefix: String): File {
    val root = File(System.getProperty("subtitlelite.repo") ?: ".", "work")
    if (!root.isDirectory) root.mkdirs()
    return Files.createTempDirectory(root.toPath(), prefix).toFile()
}

private fun recordSession(key: String, original: String, translation: String, sid: Long = 5L): TranscriptSession {
    val timeline = CaptionTimeline(true)
    timeline.wire("F\t1\t$original", 10)
    timeline.wire("D\t1\tcloud\t$translation", 20)
    return TranscriptSession(
        key = key, sessionId = sid, startedAtMs = 1_000L, endedAtMs = 2_000L,
        modeLabel = "云端翻译", directionLabel = "英语 → 中文", entries = timeline.history.transcriptEntries()
    )
}

private fun recordReadBoundTests() {
    test("A3-REC-01 预览有界、UTF-8 尾部边界、异常/空/缺失记录降级且不产生坏快照") {
        val root = recordsTemp("a3rec-preview-")
        val dir = File(root, "transcripts")
        check(dir.mkdirs(), "preview fixture directory")
        val store = TranscriptStore(dir, 5) { 3_000L }
        val key = TranscriptStore.token(1_700_000_000_123L, 7L)
        val valid = File(dir, "session-$key.txt")
        val payload = "HEAD-" + "x".repeat(5_000) + "-TAIL"
        valid.writeText(payload, Charsets.UTF_8)
        val record = store.list().single { it.key == key }
        val preview = store.preview(record, maxBytes = 64)
        expect(RecordTextState.OK, preview.state, "valid prefix state")
        check(preview.truncated, "large record preview marked truncated")
        expect(64, preview.text.length, "preview bounded by requested byte count for ASCII")
        expect("HEAD-" + "x".repeat(59), preview.text, "only prefix shown")
        check(!preview.text.contains("TAIL"), "tail not loaded in bounded preview")
        expect(payload.length.toLong(), preview.totalBytes, "total byte size reported")

        val exports = File(root, "exports")
        val full = File(exports, "full.txt")
        expect(SnapshotOutcome.OK, store.snapshot(record, full), "valid large record snapshots")
        expect(payload, full.readText(Charsets.UTF_8), "export snapshot keeps the full record")
        val limited = File(exports, "limited.txt")
        expect(SnapshotOutcome.TOO_LARGE, store.snapshot(record, limited, maxBytes = 100), "snapshot limit")
        check(!limited.exists(), "oversize snapshot removed")
        val occupied = File(exports, "pre-existing.txt").apply { writeText("KEEP-EXISTING", Charsets.UTF_8) }
        expect(SnapshotOutcome.FAILED, store.snapshot(record, occupied), "existing destination refused")
        expect("KEEP-EXISTING", occupied.readText(Charsets.UTF_8), "existing destination not truncated or deleted")
        val absentSource = File(dir, "session-${TranscriptStore.token(1_700_000_000_128L, 12L)}.txt")
        expect(SnapshotOutcome.MISSING,
            RecordContent.snapshotUtf8File(absentSource, occupied, 1_024), "missing source refused")
        expect("KEEP-EXISTING", occupied.readText(Charsets.UTF_8), "missing source does not delete unrelated existing target")

        val badKey = TranscriptStore.token(1_700_000_000_124L, 8L)
        val bad = File(dir, "session-$badKey.txt")
        bad.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41))
        val badRecord = store.list().first { it.key == badKey }
        val badPreview = store.preview(badRecord)
        expect(RecordTextState.INVALID, badPreview.state, "invalid UTF-8 degrades to state")
        expect("", badPreview.text, "invalid bytes not handed to TextView")
        check(store.read(bad).contains("异常") && !store.read(bad).contains("A"), "read notice has no raw corrupt content")
        val badSnapshot = File(exports, "bad.txt")
        expect(SnapshotOutcome.INVALID, store.snapshot(badRecord, badSnapshot), "corrupt record refused by export")
        check(!badSnapshot.exists(), "invalid export leaves no staging file")

        val controlKey = TranscriptStore.token(1_700_000_000_125L, 9L)
        val control = File(dir, "session-$controlKey.txt")
        control.writeBytes("A\u0000B".toByteArray(Charsets.UTF_8))
        val controlRecord = store.list().first { it.key == controlKey }
        expect(RecordTextState.INVALID, store.preview(controlRecord).state, "NUL binary degrades")
        val controlSnapshot = File(exports, "control.txt")
        expect(SnapshotOutcome.INVALID, store.snapshot(controlRecord, controlSnapshot), "control text refused by export")
        check(!controlSnapshot.exists(), "control export leaves no snapshot")

        val emptyKey = TranscriptStore.token(1_700_000_000_126L, 10L)
        File(dir, "session-$emptyKey.txt").writeBytes(ByteArray(0))
        val emptyRecord = store.list().first { it.key == emptyKey }
        expect(RecordTextState.EMPTY, store.preview(emptyRecord).state, "empty file is explicit state")
        val emptySnapshot = File(exports, "empty.txt")
        expect(SnapshotOutcome.EMPTY, store.snapshot(emptyRecord, emptySnapshot), "empty snapshot rejected")
        check(!emptySnapshot.exists(), "empty export leaves no snapshot")

        val missingRecord = record.copy(file = File(dir, "session-${TranscriptStore.token(1_700_000_000_127L, 11L)}.txt"))
        expect(RecordTextState.MISSING, store.preview(missingRecord).state, "evicted/missing record degrades")
        val outside = File(root, "outside-session.txt").apply { writeText("OUTSIDE", Charsets.UTF_8) }
        expect(RecordTextState.MISSING, store.preview(record.copy(file = outside)).state, "outside directory refused")
        expect("", store.read(outside), "outside file not readable")
        expect(SnapshotOutcome.MISSING, store.snapshot(record.copy(file = outside), File(exports, "outside.txt")),
            "outside file never exported")

        val tail = File(root, "utf8-tail.txt")
        tail.writeText("A你好", Charsets.UTF_8)
        val cut = RecordContent.readPreview(tail, maxBytes = 4, fromEnd = true)
        expect(RecordTextState.OK, cut.state, "tail boundary skips leading continuation bytes")
        expect("好", cut.text, "complete trailing character decoded")
        check(cut.truncated, "tail excerpt marked bounded/truncated")
        expect(7L, cut.totalBytes, "UTF-8 byte length")
    }
}

private fun recordIsolationTests() {
    test("A3-REC-02 清除已保存只删完成记录，活动检查点/暂存/运行日志原样保留并可恢复") {
        val root = recordsTemp("a3rec-clear-")
        val transcriptsDir = File(root, "transcripts")
        val logsDir = File(root, "run_logs")
        val logs = RotatingLogStore(logsDir, 600, 5) { 1_700_000_000_000L }
        check(logs.append("INFO", "run.only", "entries=2"), "log metadata exists")
        val secret = "CONFIDENTIAL-CAPTION-ONE"
        check(logs.append("INFO", "transcript.saved",
            "entries=1 text=$secret translation=SECRET-TRANSLATION token=abc"), "hostile detail accepted only as sanitized metadata")
        val logged = logs.files().joinToString("\n") { logs.read(it) }
        check(logged.contains("transcript.saved") && logged.contains("entries=1"), "safe count metadata retained")
        check(!logged.contains(secret) && !logged.contains("SECRET-TRANSLATION") && !logged.contains("token=abc"),
            "transcript text/translation/credential never reach run logs")

        val store = TranscriptStore(transcriptsDir, 5) { 3_000L }
        val key = TranscriptStore.token(1_700_000_000_000L, 7L)
        val saved = store.complete(recordSession(key, secret, "SECRET-TRANSLATION-ONE", 7L))!!
        val activeKey = TranscriptStore.token(1_700_000_000_500L, 99L)
        val active = store.checkpoint(recordSession(activeKey, "Active-only-caption", "ACTIVE-ONLY-TRANSLATION", 99L))!!
        val activeBefore = active.readBytes()
        val stagedKey = TranscriptStore.token(1_700_000_000_600L, 100L)
        val staged = File(transcriptsDir, "active-$stagedKey.txt.tmp")
        staged.writeText("ACTIVE-STAGING-SENTINEL", Charsets.UTF_8)
        val unrelated = File(transcriptsDir, "notes.txt").apply { writeText("KEEP-ME", Charsets.UTF_8) }

        // 另一个 store 实例（模拟记录页）只清完成文件；不得删除活动检查点及其正在写的暂存。
        val pageStore = TranscriptStore(transcriptsDir, 5) { 4_000L }
        expect(1, pageStore.deleteAll(), "only the one saved record counted")
        check(!saved.exists(), "saved record deleted")
        check(active.isFile && activeBefore.contentEquals(active.readBytes()), "active checkpoint byte-identical after clear")
        check(staged.isFile && staged.readText() == "ACTIVE-STAGING-SENTINEL", "active staging untouched by clear")
        check(unrelated.isFile && unrelated.readText() == "KEEP-ME", "unrelated file untouched")
        check(logs.files().isNotEmpty() && logs.read(logs.files().first()).contains("run.only"), "run logs untouched by transcript clear")

        expect(1, logs.clear(), "run logs independently cleared")
        check(active.isFile && beforeContentEquals(activeBefore, active), "clearing logs does not touch transcript checkpoint")
        expect(SnapshotOutcome.OK, logs.snapshotAllForExport(File(root, "export-run.txt")), "run export still available after clear")
        val exportedRun = File(root, "export-run.txt").readText()
        check(exportedRun.contains("SubtitleLite 运行日志导出") && !exportedRun.contains(activeKey) &&
            !exportedRun.contains("ACTIVE-ONLY"), "run export never contains transcript identifiers/content")

        expect(1, store.recover(), "active checkpoint recovers after saved clear")
        check(!active.exists() && !staged.exists(), "recover consumes active and its own stale tmp")
        check(unrelated.isFile, "recover leaves unrelated files")
        val recovered = File(transcriptsDir, "session-$activeKey.txt")
        val recoveredText = store.read(recovered)
        check(recovered.isFile && recoveredText.contains("异常结束") && recoveredText.contains("Active-only-caption") &&
            recoveredText.contains("ACTIVE-ONLY-TRANSLATION"), "active content survives and is marked abnormal")
        check(!recoveredText.contains(secret), "cleared saved record does not leak into recovered active")

        val sessionExport = File(root, "export-session.txt")
        expect(SnapshotOutcome.OK, store.snapshot(store.list().single(), sessionExport), "recovered session snapshots")
        val exportedSession = sessionExport.readText()
        check(exportedSession.contains("Active-only-caption") && !exportedSession.contains("run.only") &&
            !exportedSession.contains("SubtitleLite 运行日志导出"), "session export contains only its own transcript")
    }
}

private fun beforeContentEquals(expected: ByteArray, file: File): Boolean =
    expected.contentEquals(file.readBytes())

private fun recordExportAndLimitTests() {
    test("A3-REC-03 导出令牌/快照独立且可清理；日志汇总与单文件导出有界") {
        val root = recordsTemp("a3rec-export-")
        val pending = PendingExport.create("report.txt")
        check(pending != null, "pending export created")
        expect(pending, PendingExport.restore(pending!!.token, pending.suggestedName), "state round-trip")
        check(PendingExport.create("report.txt")!!.token != pending.token, "every export gets a unique token")
        for ((token, name) in listOf(
            "../escape" to "ok.txt", pending.token to "../escape.txt", pending.token to "a\\b.txt",
            pending.token to "a:b.txt", pending.token to "a\nb.txt", pending.token to "", pending.token to ".."
        )) check(PendingExport.restore(token, name) == null, "unsafe pending export rejected: $token / $name")
        check(RecordExportFiles.path(File(root, "exports"), "../escape") == null, "traversal token has no path")

        val now = 1_700_000_000_000L
        val snapshots = RecordExportFiles.directory(root)
        check(snapshots.mkdirs(), "snapshot directory created")
        val old = RecordExportFiles.path(snapshots, pending.token)!!
        old.writeText("old", Charsets.UTF_8)
        old.setLastModified(now - 2L * 24L * 60L * 60L * 1000L)
        val recent = PendingExport.create("recent.txt")!!
        val recentFile = RecordExportFiles.path(snapshots, recent.token)!!
        recentFile.writeText("recent", Charsets.UTF_8)
        recentFile.setLastModified(now - 1_000L)
        val unrelated = File(snapshots, "notes.txt").apply { writeText("keep", Charsets.UTF_8) }
        unrelated.setLastModified(now - 3L * 24L * 60L * 60L * 1000L)
        expect(1, RecordExportFiles.cleanupStale(snapshots, now), "only stale UUID snapshots cleaned")
        check(!old.exists() && recentFile.isFile && unrelated.isFile, "live and unrelated files preserved")
        check(RecordExportFiles.delete(snapshots, recent.token) && !recentFile.exists(), "own snapshot deleted after result")
        check(!RecordExportFiles.delete(snapshots, "../escape"), "invalid token never deletes")

        var tick = now
        val logs = RotatingLogStore(File(root, "run_logs"), 600, 5) { tick += 1000L; tick }
        for (i in 0..99) check(logs.append("INFO", "tick", "i=$i"), "tick $i")
        val combined = File(root, "run-combined.txt")
        expect(SnapshotOutcome.OK, logs.snapshotAllForExport(combined, maxChars = 180), "aggregate log snapshot")
        val combinedText = combined.readText(Charsets.UTF_8)
        check(combinedText.contains("SubtitleLite 运行日志导出") && combinedText.contains("===== run.log"), "aggregate header/current present")
        check(combinedText.length < 1_000, "aggregate snapshot text bounded by requested body limit: ${combinedText.length}")
        check(combinedText.contains("i=99") && !combinedText.contains("i=0\n"), "newest metadata retained, oldest truncated")
        val occupiedAggregate = File(root, "existing-aggregate.txt").apply { writeText("KEEP-AGGREGATE", Charsets.UTF_8) }
        expect(SnapshotOutcome.FAILED, logs.snapshotAllForExport(occupiedAggregate), "existing aggregate destination refused")
        expect("KEEP-AGGREGATE", occupiedAggregate.readText(Charsets.UTF_8), "existing aggregate destination preserved")
        expect(SnapshotOutcome.FAILED, logs.snapshot(logs.files().first(), occupiedAggregate), "existing single-log destination refused")
        expect("KEEP-AGGREGATE", occupiedAggregate.readText(Charsets.UTF_8), "existing single-log destination preserved")
        val singleTooLarge = File(root, "single-too-large.txt")
        expect(SnapshotOutcome.TOO_LARGE, logs.snapshot(logs.files().first(), singleTooLarge, maxBytes = 64), "single-log limit")
        check(!singleTooLarge.exists(), "oversize single-log snapshot removed")
        val single = File(root, "single-log.txt")
        expect(SnapshotOutcome.OK, logs.snapshot(logs.files().first(), single, maxBytes = 1_048_576), "single log snapshot")
        expect(logs.read(logs.files().first()), single.readText(Charsets.UTF_8), "single-log export matches only that file")
        expect(SnapshotOutcome.FAILED, logs.snapshotAllForExport(File(root, "bad-limit.txt"), maxChars = 0), "zero export limit refused")

        val badDir = File(root, "bad_run_logs")
        check(badDir.mkdirs(), "bad log dir")
        File(badDir, "run.log").writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41))
        val badLogs = RotatingLogStore(badDir, 600, 5) { now }
        val corruptPreview = badLogs.read(File(badDir, "run.log"))
        check(corruptPreview.contains("异常") && !corruptPreview.contains("A"), "corrupt log degrades without dumping bytes")
        val corruptSnapshot = File(root, "corrupt-log.txt")
        expect(SnapshotOutcome.INVALID, badLogs.snapshot(File(badDir, "run.log"), corruptSnapshot), "corrupt log export refused")
        check(!corruptSnapshot.exists(), "corrupt log leaves no snapshot")
    }
}

private fun recordRecoveryAndLockTests() {
    test("A3-REC-04 恢复保持超大/非法检查点原位，记录页与采集实例按目录共享锁") {
        val root = recordsTemp("a3rec-recover-")
        val dir = File(root, "transcripts")
        check(dir.mkdirs(), "recovery fixture directory")
        val store = TranscriptStore(dir, 5)
        check(TranscriptStore.lockFor(dir) === TranscriptStore.lockFor(File(dir.absolutePath)), "same directory shares one lock")
        check(TranscriptStore.lockFor(dir) !== TranscriptStore.lockFor(File(root, "other-transcripts")), "different directories use different locks")

        val bigKey = TranscriptStore.token(1_700_000_000_000L, 11L)
        val big = File(dir, "active-$bigKey.txt")
        val header = "SubtitleLite 字幕会话记录（UTF-8）\n记录状态: 进行中\n----\n"
        big.writeBytes((header + "x".repeat(RecordContent.MAX_RECOVERY_BYTES + 32)).toByteArray(Charsets.UTF_8))
        val bigSize = big.length()
        val invalidKey = TranscriptStore.token(1_700_000_000_001L, 12L)
        val invalid = File(dir, "active-$invalidKey.txt")
        invalid.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))
        val invalidBytes = invalid.readBytes()
        val malformedKey = TranscriptStore.token(1_700_000_000_002L, 13L)
        val malformed = File(dir, "active-$malformedKey.txt")
        malformed.writeText("NOT-A-GENERATED-RECORD", Charsets.UTF_8)

        expect(0, store.recover(), "no corrupt/oversized checkpoint promoted")
        check(big.isFile && big.length() == bigSize, "oversized active kept byte length")
        check(invalid.isFile && invalidBytes.contentEquals(invalid.readBytes()), "invalid UTF-8 active kept untouched")
        check(malformed.isFile && malformed.readText() == "NOT-A-GENERATED-RECORD", "unknown nonblank active kept for manual recovery")
        check(store.list().isEmpty(), "no completed junk records exposed")
        for (key in listOf(bigKey, invalidKey, malformedKey)) {
            check(!File(dir, "session-$key.txt").exists(), "no promoted target for $key")
        }
    }
}

private fun recordLogFailureTests() {
    test("A3-REC-05 日志轮转受阻或单条记录过大时拒绝追加，单文件上限不越界") {
        val root = recordsTemp("a3rec-loglimit-")
        val dir = File(root, "run_logs")
        check(dir.mkdirs(), "log fixture directory")
        val blocker = File(dir, "run.log.1").apply {
            mkdirs()
            File(this, "keep").writeText("occupied", Charsets.UTF_8)
        }
        var tick = 1_700_000_000_000L
        val logs = RotatingLogStore(dir, maxBytes = 600, maxFiles = 5) { tick += 1000L; tick }
        var refused = false
        for (i in 0..100) {
            if (!logs.append("INFO", "tick", "i=$i")) {
                refused = true
                break
            }
        }
        check(refused, "blocked rotation eventually refuses append instead of exceeding maxBytes")
        val current = File(dir, "run.log")
        check(current.isFile && current.length() in 1L..600L, "current file stays within limit: ${current.length()}")
        val before = current.readBytes()
        check(!logs.append("INFO", "tick", "i=after-denied"), "further append still refused while rotation is blocked")
        check(before.contentEquals(current.readBytes()), "refused append leaves the file byte-identical")
        check(blocker.isDirectory, "rotation blocker directory untouched")
        check(File(blocker, "keep").readText() == "occupied", "blocker contents untouched")
        expect(listOf("run.log"), logs.files().map { it.name }, "only real current log file is listed")

        val smallDir = File(root, "small_logs")
        check(smallDir.mkdirs(), "small log fixture directory")
        val small = RotatingLogStore(smallDir, maxBytes = 256, maxFiles = 3) { tick += 1000L; tick }
        val detail = (1..12).joinToString(" ") { "a$it=" + "x".repeat(20) }
        check(!small.append("INFO", "long.event", detail), "one record larger than maxBytes is refused")
        check(!File(smallDir, "run.log").exists() && small.files().isEmpty(), "oversize record creates no log file")
    }
}

private fun recordRecoveryLimitTests() {
    test("A3-REC-06 4 MiB 恢复上限覆盖合法 200 段原文/译文上限量级") {
        expect(4 * 1024 * 1024, RecordContent.MAX_RECOVERY_BYTES, "recovery limit raised to 4 MiB")
        val dir = File(recordsTemp("a3rec-recover-limit-"), "transcripts")
        check(dir.mkdirs(), "legal-limit fixture directory")
        val key = TranscriptStore.token(1_700_000_000_100L, 21L)
        val active = File(dir, "active-$key.txt")
        // 200 段 × 原文/译文 × 2000 UTF-16 单元 = 800,000 个 BMP 中文字符；UTF-8 为 2,400,000 字节。
        val header = "SubtitleLite 字幕会话记录（UTF-8）\n" +
            "记录状态: 进行中（尚未正常关闭；异常退出后可由本机恢复）\n会话编号: $key\n----\n"
        active.writeText(header + "汉".repeat(800_000), Charsets.UTF_8)
        val checkpointBytes = active.length()
        check(checkpointBytes > 2L * 1024 * 1024 && checkpointBytes <= RecordContent.MAX_RECOVERY_BYTES.toLong(),
            "legal maximum exceeds old 2 MiB but fits 4 MiB: $checkpointBytes bytes")
        val store = TranscriptStore(dir, 5) { 3_000L }
        expect(1, store.recover(), "legal maximum checkpoint recovered")
        check(!active.exists(), "recovered active consumed")
        val saved = File(dir, "session-$key.txt")
        check(saved.isFile, "recovered completed record exists")
        val preview = store.read(saved)
        check(preview.contains("异常结束") && preview.startsWith("SubtitleLite 字幕会话记录（UTF-8）"),
            "recovered record marked abnormal with valid header")
    }
}

fun main() {
    formattingTests()
    historyCoreTests()
    capacityAndLifecycleTests()
    draftStreamingTests()
    repairV101Tests()
    recordReadBoundTests()
    recordIsolationTests()
    recordExportAndLimitTests()
    recordRecoveryAndLockTests()
    recordLogFailureTests()
    recordRecoveryLimitTests()
    finishTests("caption-logic")
}
