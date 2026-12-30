package com.harness.subtitlelite

import java.io.File
import java.nio.file.Files

/** Alpha2 新增纯逻辑的离线测试；由 Test-Offline.ps1 单独运行并写入 evidence。 */
private fun dir(source: LanguageCode, target: LanguageCode) = TranslationDirection(source, target)

private fun languageTests() {
    test("A2-LANG-01 能力表：本地仅中英互译，云端含 RU/DE/JA 与中英的双向配对") {
        val codes = LanguageCode.entries
        expect(5, codes.size, "five explicit languages")
        expect(listOf("zh", "en", "ru", "de", "ja"), codes.map { it.wire }, "wire codes")
        var localCount = 0
        var cloudCount = 0
        for (source in codes) for (target in codes) {
            val d = dir(source, target)
            val local = (source == LanguageCode.ZH && target == LanguageCode.EN) ||
                (source == LanguageCode.EN && target == LanguageCode.ZH)
            val newLang = source in TranslationCapabilities.newCloudLanguages || target in TranslationCapabilities.newCloudLanguages
            val cloud = local || (newLang && (source in TranslationCapabilities.localLanguages || target in TranslationCapabilities.localLanguages) &&
                source != target)
            expect(local, TranslationCapabilities.localSupports(d), "local $d")
            expect(cloud, TranslationCapabilities.cloudSupports(d), "cloud $d")
            if (local) localCount++
            if (cloud) cloudCount++
        }
        expect(2, localCount, "local ordered directions")
        expect(14, cloudCount, "cloud ordered directions (2 + 12)")
        // 三语彼此互译没有进入能力表。
        val newPairs = TranslationCapabilities.newCloudLanguages.toList()
        for (a in newPairs) for (b in newPairs) {
            check(!TranslationCapabilities.cloudSupports(dir(a, b)), "new-language pair must stay unsupported: $a -> $b")
        }
        expect(setOf(LanguageCode.ZH, LanguageCode.EN), TranslationCapabilities.localLanguages, "local language set")
        expect(null, LanguageCode.fromWire("jp"), "JP is not the approved wire code")
        expect(null, LanguageCode.fromWire(""), "empty code rejected")
        expect(null, LanguageCode.fromSetting(0), "auto is not a translation language")
        expect(null, LanguageCode.fromSetting(6), "unknown int rejected")
        expect("ja", LanguageCode.fromSetting(5)?.wire, "int 5 is JA")
    }

    test("A2-LANG-02 方向解析：自动源只分中英文字符，外语源须显式，本地/云端分别校验") {
        expect(dir(LanguageCode.EN, LanguageCode.ZH), LanguageSettings.resolve(0, 0, "Hello world", true), "auto en→zh")
        expect(dir(LanguageCode.ZH, LanguageCode.EN), LanguageSettings.resolve(0, 0, "今天星期一", false), "auto zh→en")
        expect(dir(LanguageCode.RU, LanguageCode.EN), LanguageSettings.resolve(3, 2, "Привет мир", true), "ru→en explicit")
        expect(dir(LanguageCode.DE, LanguageCode.ZH), LanguageSettings.resolve(4, 1, "Guten Morgen", true), "de→zh explicit")
        expect(dir(LanguageCode.JA, LanguageCode.ZH), LanguageSettings.resolve(5, 0, "こんにちは", true), "ja auto target → zh")
        expect(dir(LanguageCode.ZH, LanguageCode.RU), LanguageSettings.resolve(0, 3, "你好世界", true), "auto zh→ru")
        expect(dir(LanguageCode.EN, LanguageCode.RU), LanguageSettings.resolve(0, 3, "Hello", true), "auto en→ru")
        expect(dir(LanguageCode.ZH, LanguageCode.JA), LanguageSettings.resolve(1, 5, "你好", true), "zh→ja")
        expect(dir(LanguageCode.EN, LanguageCode.DE), LanguageSettings.resolve(2, 4, "Hello", true), "en→de")
        // 自动源不会把俄文/德文/日文猜成对应源语言；只按中/英文字符类别判定。
        expect(dir(LanguageCode.ZH, LanguageCode.EN), LanguageSettings.resolve(0, 2, "Привет мир", true),
            "explicit target EN keeps Alpha1 fixed-target semantics for Cyrillic text")
        // 自动源根本不认识西里尔/假名：纯假名既无汉字也无拉丁字母，按规则落到 EN；
        // 含汉字日文会被当作中文源。因此日/俄/德作源语言必须显式选择，而不是依赖自动。
        expect(dir(LanguageCode.EN, LanguageCode.DE), LanguageSettings.resolve(0, 4, "こんにちは", true),
            "kana-only text is not guessed as Japanese")
        expect(dir(LanguageCode.EN, LanguageCode.DE), LanguageSettings.resolve(0, 4, "Привет мир", true),
            "Cyrillic text is not guessed as Russian")
        expect(dir(LanguageCode.ZH, LanguageCode.DE), LanguageSettings.resolve(0, 4, "日本語のニュース", true),
            "Han characters in Japanese are classified by the zh/en rule, not as Japanese")
        // 本地模式只放行中英互译；RU/DE/JA 任何一端都被拒绝。
        expect(null, LanguageSettings.resolve(3, 1, "Привет", false), "local ru→zh rejected")
        expect(null, LanguageSettings.resolve(2, 3, "Hello", false), "local en→ru rejected")
        expect(null, LanguageSettings.resolve(5, 0, "こんにちは", false), "local ja rejected")
        // 未登记的语向与未知设置值。
        expect(null, LanguageSettings.resolve(3, 4, "Привет", true), "ru→de unsupported")
        expect(null, LanguageSettings.resolve(4, 5, "Hallo", true), "de→ja unsupported")
        expect(null, LanguageSettings.resolve(1, 1, "你好", true), "same language unsupported")
        expect(null, LanguageSettings.resolve(2, 2, "Hello", false), "same language unsupported local")
        expect(null, LanguageSettings.resolve(6, 0, "Hello", true), "unknown source setting rejected")
        expect(null, LanguageSettings.resolve(0, -1, "Hello", true), "negative target setting rejected")
        // 显式中/英目标沿用 Alpha1“目标固定”语义，不产生同语言模型方向。
        expect(dir(LanguageCode.ZH, LanguageCode.EN), LanguageSettings.resolve(0, 2, "Hello", true), "auto source with target en")
        expect(dir(LanguageCode.EN, LanguageCode.ZH), LanguageSettings.resolve(0, 1, "你好", true), "auto source with target zh")
    }

    test("A2-LANG-03 设置校验：未知码、同语言、本地越界、三语互译与同码均拒绝") {
        expect(null, LanguageSettings.validateSettings(0, 0, 0), "off mode accepts any valid code")
        expect(null, LanguageSettings.validateSettings(1, 0, 0), "local auto pair")
        expect(null, LanguageSettings.validateSettings(1, 1, 2), "local zh→en")
        expect(null, LanguageSettings.validateSettings(1, 2, 0), "local en→auto")
        check(LanguageSettings.validateSettings(1, 0, 3) != null, "local target RU rejected")
        check(LanguageSettings.validateSettings(1, 3, 0) != null, "local source RU rejected")
        check(LanguageSettings.validateSettings(1, 0, 4) != null, "local target DE rejected")
        check(LanguageSettings.validateSettings(1, 5, 2) != null, "local source JA rejected")
        check(LanguageSettings.validateSettings(1, 1, 1) != null, "same language rejected")
        check(LanguageSettings.validateSettings(2, 1, 1) != null, "same language cloud rejected")
        check(LanguageSettings.validateSettings(2, 3, 1) == null, "cloud ru→zh allowed")
        check(LanguageSettings.validateSettings(2, 1, 3) == null, "cloud zh→ru allowed")
        check(LanguageSettings.validateSettings(2, 5, 2) == null, "cloud ja→en allowed")
        check(LanguageSettings.validateSettings(2, 0, 5) == null, "cloud auto source → ja")
        check(LanguageSettings.validateSettings(2, 3, 4) != null, "cloud ru→de rejected")
        check(LanguageSettings.validateSettings(2, 5, 3) != null, "cloud ja→ru rejected")
        check(LanguageSettings.validateSettings(2, 6, 1) != null, "unknown source rejected")
        check(LanguageSettings.validateSettings(2, 1, -1) != null, "negative target rejected")
        check(LanguageSettings.validateSettings(2, 1, 99) != null, "unknown target rejected")
        check(LanguageSettings.validateSettings(0, 6, 1) != null, "unknown code rejected even when off")
        check(LanguageSettings.validateSettings(3, 0, 0) != null, "unknown mode rejected")
        // 旧 Alpha1 的 0/1/2 目标值仍表示自动/中文/英语。
        expect("自动（中英互译）", LanguageSettings.targetLabel(0), "legacy target 0")
        expect("简体中文", LanguageSettings.targetLabel(1), "legacy target 1")
        expect("英语", LanguageSettings.targetLabel(2), "legacy target 2")
        expect("俄语", LanguageSettings.targetLabel(3), "new target 3")
        expect("德语", LanguageSettings.targetLabel(4), "new target 4")
        expect("日语", LanguageSettings.targetLabel(5), "new target 5")
        expect("未知语言(9)", LanguageSettings.targetLabel(9), "unknown label does not masquerade")
    }

    test("A2-LANG-04 C/Q 线协议携带 source+target，未知码/未登记方向/字段缺失均拒绝") {
        val c = CaptionProtocol.decode("C\t7\tru\ten\tПривет мир")
        expect(NativeEvent.CloudRequest(7, dir(LanguageCode.RU, LanguageCode.EN), "Привет мир"), c, "C ru→en")
        expect(
            NativeEvent.CloudRequest(8, dir(LanguageCode.JA, LanguageCode.ZH), "こんにちは\t世界"),
            CaptionProtocol.decode("C\t8\tja\tzh\tこんにちは\t世界"),
            "C keeps tabs in body"
        )
        expect(NativeEvent.CloudRequest(9, dir(LanguageCode.EN, LanguageCode.ZH), "Hello"), CaptionProtocol.decode("C\t9\ten\tzh\tHello"), "C en→zh")
        expect(null, CaptionProtocol.decode("C\t10\txx\ten\tHello"), "unknown source code rejected")
        expect(null, CaptionProtocol.decode("C\t11\ten\tjp\tHello"), "unknown target code rejected")
        expect(null, CaptionProtocol.decode("C\t12\tru\tde\tПривет"), "unsupported direction rejected")
        expect(null, CaptionProtocol.decode("C\t13\tzh\tzh\t你好"), "same direction rejected")
        expect(null, CaptionProtocol.decode("C\t14\tzh\ten"), "text missing rejected")
        expect(null, CaptionProtocol.decode("C\t0\tzh\ten\tHello"), "non-positive seq rejected")
        expect(null, CaptionProtocol.decode("C\t15\tzh\ten\t"), "empty text rejected")

        val q = CaptionProtocol.decode("Q\t17\t4\t2\tzh\ten\t0\t15\tThe central bank")
        expect(NativeEvent.DraftCloudRequest(17, 4, 2, dir(LanguageCode.ZH, LanguageCode.EN), 0, 15, "The central bank"), q, "Q explicit direction")
        val qJa = CaptionProtocol.decode("Q\t18\t5\t1\tzh\tja\t2\t9\t你好世界")
        expect(NativeEvent.DraftCloudRequest(18, 5, 1, dir(LanguageCode.ZH, LanguageCode.JA), 2, 9, "你好世界"), qJa, "Q zh→ja")
        expect(null, CaptionProtocol.decode("Q\t19\t4\t2\tzz\ten\t0\t5\tHello"), "Q unknown source rejected")
        expect(null, CaptionProtocol.decode("Q\t20\t4\t2\tru\tde\t0\t5\tHallo"), "Q unsupported direction rejected")
        expect(null, CaptionProtocol.decode("Q\t21\t4\t2\tzh\ten\t0\t5"), "Q old format without text rejected")

        val timeline = CaptionTimeline(true)
        val effect = timeline.wire("C\t5\tru\ten\tПривет", 100)
        expect(CaptionEffect.CloudRequested(5, dir(LanguageCode.RU, LanguageCode.EN), "Привет"), effect, "effect carries direction")
        val draftEffect = timeline.wire("Q\t22\t6\t2\tde\tzh\t0\t5\tHallo", 101)
        expect(
            CaptionEffect.DraftCloudRequested(22, 6, dir(LanguageCode.DE, LanguageCode.ZH), "Hallo"),
            draftEffect, "draft effect carries direction"
        )
    }

    test("A2-LANG-05 云端系统提示显式写入源语言与目标语言，全部登记方向均含防注入约束") {
        val approved = mutableListOf<TranslationDirection>()
        for (source in LanguageCode.entries) for (target in LanguageCode.entries) {
            val d = dir(source, target)
            if (TranslationCapabilities.cloudSupports(d)) approved += d
            val prompt = CloudPrompt.system(d)
            check(prompt.contains(source.label), "source label missing for $d: $prompt")
            check(prompt.contains(target.label), "target label missing for $d: $prompt")
            check(prompt.contains(CloudPrompt.GUARD), "guard missing for $d")
        }
        expect(14, approved.size, "cloud direction count")
        expect(TranslationCapabilities.cloudSupports(dir(LanguageCode.RU, LanguageCode.DE)), false, "ru→de not approved")
        check(CloudPrompt.system(dir(LanguageCode.RU, LanguageCode.EN)) != CloudPrompt.system(dir(LanguageCode.EN, LanguageCode.RU)),
            "reverse direction must not share the same system prompt")
    }
}

private fun hotSwitchTests() {
    test("A2-HOT-01 隐藏译文只影响展示：T/D 仍进入历史，切回即显示最新终译") {
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tFirst sentence.", 10)
        timeline.wire("D\t1\tcloud\t第一句译文", 20)
        val beforeVersion = timeline.history.view().version
        val beforeEntries = timeline.history.view().entries
        check(timeline.history.setShowTranslation(false), "first hide changes snapshot")
        check(!timeline.history.setShowTranslation(false), "repeat hide is a no-op")
        val hidden = timeline.history.read()
        expect(false, hidden.live.showTranslation, "session display flag")
        expect(beforeVersion, hidden.view.version, "display toggle must not bump history version")
        expect(beforeEntries, hidden.view.entries, "entries are untouched by display toggle")
        val hiddenHome = CaptionDisplaySelector.home(hidden.live, true)
        expect(null, hiddenHome.final?.translation, "hidden translation not selected")
        expect("First sentence.", hiddenHome.final?.original, "source still displayed")
        check(CaptionDisplaySelector.compact(hidden, true, true, true).all { it.translation == null },
            "compact selector also hides translations")
        // 隐藏期间继续产生下一段及其合法预译/终译；翻译路由不因 display toggle 停止。
        timeline.wire("F\t2\tSecond sentence.", 30)
        expect(TranslationState.WAITING, timeline.history.view().entries[1].translationState, "new final still waits for translation while hidden")
        timeline.wire("T\t2\tZweiter", 40)
        expect("Zweiter", timeline.history.snapshot().finalEntry?.translation, "formal preview accepted while hidden")
        timeline.wire("D\t2\tcloud\t第二句译文", 50)
        val completed = timeline.history.view().entries[1]
        expect(TranslationState.COMPLETE, completed.translationState, "translation completes while hidden")
        expect("第二句译文", completed.translation, "completed translation retained while hidden")
        expect(null, CaptionDisplaySelector.home(timeline.history.snapshot(), true).final?.translation,
            "still hidden before toggling back")
        val versionAfterEvents = timeline.history.view().version
        check(timeline.history.setShowTranslation(true), "show again changes snapshot")
        val shown = CaptionDisplaySelector.home(timeline.history.snapshot(), true)
        expect("第二句译文", shown.final?.translation, "latest completed translation appears after show")
        expect(versionAfterEvents, timeline.history.view().version, "toggle never changes history version even with new entries")
        expect(2, timeline.history.transcriptEntries().size, "no duplicate history created")
        timeline.history.close()
        check(!timeline.history.setShowTranslation(false), "closed history rejects display toggle")
    }

    test("A2-HOT-02 显隐往返 20 次不取消草稿/翻译、不重复事件，关闭后的状态保持稳定") {
        val timeline = CaptionTimeline(true, showTranslation = true)
        timeline.wire("P\tu=7\tr=1\tGood morning everyone", 10)
        timeline.wire("V\t7\t1\t1\t1\t0\t20\t早上好，各位", 20)
        timeline.wire("F\t1\tu=7\tr=1\tGood morning everyone.", 30)
        timeline.wire("T\t1\t早上好", 40)
        // 先归一化一次列表投影：T 只更新实时快照、不换列表版本（Alpha1 既有设计）。
        timeline.history.setShowTranslation(false)
        timeline.history.setShowTranslation(true)
        val snapshotBefore = timeline.history.read()
        val draftBefore = snapshotBefore.live.liveDraft
        for (round in 1..20) {
            expect(true, timeline.history.setShowTranslation(false), "hide round $round")
            expect(false, timeline.history.read().live.showTranslation, "hidden round $round")
            expect(true, timeline.history.setShowTranslation(true), "show round $round")
            expect(true, timeline.history.read().live.showTranslation, "shown round $round")
        }
        val after = timeline.history.read()
        expect(snapshotBefore.view.version, after.view.version, "20 round trips leave version unchanged")
        expect(snapshotBefore.view.entries, after.view.entries, "entries unchanged by toggles")
        expect(draftBefore, after.live.liveDraft, "draft V preserved across toggles")
        expect("早上好", after.live.finalEntry?.translation, "formal preview stays available")
        expect(1, after.view.entries.size, "no duplicate entries")
        timeline.wire("D\t1\tcloud\t早上好，各位。", 50)
        expect("早上好，各位。", timeline.history.view().entries[0].translation, "final translation still completes")
        timeline.history.close()
        val closed = timeline.history.read()
        expect(true, closed.live.showTranslation, "close preserves last display flag")
        expect(0, closed.view.entries.size, "close still clears Alpha1 in-memory history")
    }

    test("A2-HOT-03 会话级初始 showTranslation 可只隐藏不删译文；显隐不改变 translationEnabled") {
        val timeline = CaptionTimeline(true, showTranslation = false)
        timeline.wire("F\t1\tOnly original visible.", 10)
        timeline.wire("D\t1\tcloud\t只有原文可见。", 20)
        val read = timeline.history.read()
        expect(false, read.live.showTranslation, "initial hidden")
        expect(true, read.live.translationEnabled, "translation remains enabled in background")
        expect("只有原文可见。", read.view.entries[0].translation, "translation stored despite hidden")
        expect(null, CaptionDisplaySelector.home(read.live, true).final?.translation, "hidden even when caller asks to show")
        expect(null, CaptionDisplaySelector.compact(read, true, true, true)[0].translation, "compact hidden")
        check(CaptionDisplaySelector.home(read.live, true).final?.original == "Only original visible.", "source still visible")
        timeline.history.setShowTranslation(true)
        expect("只有原文可见。", CaptionDisplaySelector.home(timeline.history.snapshot(), true).final?.translation,
            "stored translation revealed without retranslation")
    }
}

private fun styleTests() {
    test("A2-STYLE-01 默认视觉设置兼容 Alpha1，越界/恶意字体键/透明色归一化") {
        val d = OverlayVisualStyle.defaults
        expect(100, d.widthPercent, "default width percent")
        expect(100, d.heightPercent, "default height percent")
        expect(19, d.source.fontSp, "default source size")
        expect(19, d.translation.fontSp, "default translation size")
        expect(0, d.source.fontKey.length, "default source system font")
        expect(0, d.translation.fontKey.length, "default translation system font")
        expect(0xFFFFFFFF.toInt(), d.source.colorArgb, "default source white")
        expect(0xFFAAFFE3.toInt(), d.translation.colorArgb, "default translation mint")
        expect(0, d.themeMode, "default dynamic/fallback theme")
        expect(false, d.glass, "glass off by default")
        expect(0, d.boundaryProfile, "conservative boundary default")
        val raw = OverlayVisualStyle(
            widthPercent = 1, heightPercent = 999,
            source = CaptionTextStyle("../evil.ttf", 1, 0x00112233),
            translation = CaptionTextStyle("translation.otf", 100, 0x80ABCDEF.toInt()),
            themeMode = 99, glass = true, boundaryProfile = -3
        )
        val n = OverlayStyleRules.normalize(raw)
        expect(50, n.widthPercent, "width clamped low")
        expect(100, n.heightPercent, "height clamped high")
        expect("", n.source.fontKey, "path traversal font key rejected")
        expect(14, n.source.fontSp, "font low clamp")
        expect(0xFFFFFFFF.toInt(), n.source.colorArgb, "transparent color falls back to slot default")
        expect("translation.otf", n.translation.fontKey, "safe private font key accepted")
        expect(28, n.translation.fontSp, "font high clamp")
        expect(0xFFABCDEF.toInt(), n.translation.colorArgb, "alpha forced opaque, rgb retained")
        expect(2, n.themeMode, "theme clamp")
        expect(0, n.boundaryProfile, "boundary low clamp")
        expect("", OverlayStyleRules.sanitizeFontKey("sub/source.ttf"), "slash rejected")
        expect("source.ttf", OverlayStyleRules.sanitizeFontKey(" source.ttf "), "trimmed safe key")
        expect("", OverlayStyleRules.sanitizeFontKey("source.svg"), "non-font extension rejected")
        expect(51, OverlayStyleRules.clampPercent(51), "in-range percent")
    }

    test("A2-STYLE-02 浮窗宽/高百分比缩放、自适应阈值与安全区夹取") {
        val portrait = ScreenRect(0, 0, 1264, 2780)
        val landscape = ScreenRect(0, 0, 2780, 1264)
        expect(1043, AdaptiveOverlaySizing.widthLimit(3000, 50), "50% of 2085 rounded")
        expect(1564, AdaptiveOverlaySizing.widthLimit(3000, 75), "75% of 2085 rounded")
        expect(1043, AdaptiveOverlaySizing.widthLimit(1264, 50), "scaled width clamped to safe width")
        expect(1264, AdaptiveOverlaySizing.widthLimit(1264, 100), "100% legacy width")
        expect(2085, AdaptiveOverlaySizing.widthLimit(3000), "default overload unchanged")
        expect(695, AdaptiveOverlaySizing.heightLimit(portrait), "legacy portrait cap")
        expect(417, AdaptiveOverlaySizing.heightLimit(portrait, 60), "portrait height scaled")
        expect(190, AdaptiveOverlaySizing.heightLimit(landscape, 60), "landscape height scaled")
        expect(316, AdaptiveOverlaySizing.heightLimit(landscape), "default landscape unchanged")
        expect(100, AdaptiveOverlaySizing.scaledIdleHeight(100), "legacy idle height")
        expect(64, AdaptiveOverlaySizing.scaledIdleHeight(50), "scaled idle height has 64px floor")
        val idleHalf = AdaptiveOverlaySizing.idle(portrait, portrait, 50, 50)
        expect(1043, idleHalf.width, "idle width scales")
        expect(64, idleHalf.height, "idle height floor")
        expect(0.10f, idleHalf.alpha, "idle alpha unchanged")
        expect(1564, AdaptiveOverlaySizing.activeWidth(3000, 5000f, 98, 560, 75), "active width uses scaled limit")
        expect(560, AdaptiveOverlaySizing.activeWidth(3000, 100f, 98, 560, 50), "short text keeps min floor under scaled limit")
        expect(417, AdaptiveOverlaySizing.activeHeight(portrait, portrait, 2000, 22, 64, 60), "scaled active height cap")
        expect(162, AdaptiveOverlaySizing.activeHeight(portrait, portrait, 140, 22, 64, 50), "content+padding inside scaled cap")
        val small = ScreenRect(0, 0, 500, 300)
        expect(100, AdaptiveOverlaySizing.idle(small, portrait, 100, 100).height, "idle height remains the 100px target when safe area is taller")
        expect(500, AdaptiveOverlaySizing.widthLimit(500, 100), "width clamped by narrow safe width")
        // 默认参数/旧重载必须与 Alpha1 原有断言完全一致。
        expect(695, AdaptiveOverlaySizing.activeHeight(portrait, portrait, 2000, 22), "legacy active height overload")
    }

    test("A2-STYLE-03 颜色格式解析、对比度校正保色相且强制不透明") {
        expect(0xFFFFFFFF.toInt(), OverlayStyleRules.parseHexColor("#FFFFFF"), "parse white")
        expect(0xFFAAFFE3.toInt(), OverlayStyleRules.parseHexColor("aaffe3"), "parse without hash")
        expect(null, OverlayStyleRules.parseHexColor("#abc"), "short hex rejected")
        expect(null, OverlayStyleRules.parseHexColor("#GGGGGG"), "non hex rejected")
        expect(null, OverlayStyleRules.parseHexColor("FFFFFF00"), "8-digit unsupported rejected")
        expect("#AAFFE3", OverlayStyleRules.formatHexColor(0xFFAAFFE3.toInt()), "format rgb")
        near(21.0, OverlayStyleRules.contrastRatio(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), 0.1, "black/white max contrast")
        val panel = 0xFF081013.toInt()
        val low = 0xFF111111.toInt()
        val fixed = OverlayStyleRules.readable(low, panel, 3.0)
        check(fixed != low, "low contrast color must be corrected")
        check(OverlayStyleRules.contrastRatio(fixed, panel) >= 3.0, "corrected contrast reaches 3:1")
        expect(0xFF, (fixed ushr 24) and 0xFF, "corrected color remains opaque")
        expect(0xFFFFFFFF.toInt(), OverlayStyleRules.readable(0xFFFFFFFF.toInt(), panel, 3.0), "already readable color unchanged")
        val lightPanel = 0xFFF3F7F6.toInt()
        val ink = 0xFF152E30.toInt()
        expect(ink, OverlayStyleRules.readable(ink, lightPanel, 3.0), "dark ink already readable on light panel")
        check(OverlayStyleRules.contrastRatio(0xFFAAFFE3.toInt(), panel) >= 3.0, "default translation mint readable")
        expect(0xFFAAFFE3.toInt(), OverlayStyleRules.displayColor(0xFFAAFFE3.toInt(), panel), "default display color unchanged")
    }

    test("A2-STYLE-04 Material You 角色与 Liquid Glass 预设：对比达标、默认关闭、玻璃仅改外观") {
        val flat = ThemeRules.overlayColors(ThemeRules.brandLight, glass = false)
        expect(flat.panelTop, flat.panelBottom, "flat panel has one color")
        expect(flat.panelBottom, flat.stroke, "flat panel has no visible glass stroke")
        val glass = ThemeRules.overlayColors(ThemeRules.brandLight, glass = true)
        check(glass.panelTop != glass.panelBottom, "glass uses top/bottom gradient")
        check(glass.stroke != glass.panelBottom, "glass uses light stroke")
        for (c in listOf(flat, glass, ThemeRules.overlayColors(ThemeRules.brandDark, true))) {
            check(OverlayStyleRules.contrastRatio(c.hint, c.contrastBase) >= 4.49, "hint contrast")
            check(OverlayStyleRules.contrastRatio(c.accent, c.contrastBase) >= 4.49, "accent contrast")
            check(OverlayStyleRules.contrastRatio(c.controlText, c.controlBg) >= 4.49, "control text contrast")
            check(OverlayStyleRules.contrastRatio(c.controlTextMuted, c.controlBg) >= 4.49, "muted control text contrast")
            check(OverlayStyleRules.contrastRatio(
                OverlayStyleRules.displayColor(CaptionTextStyle.SOURCE_DEFAULT, c.contrastBase), c.contrastBase
            ) >= 2.99, "default source readable on overlay panel")
            check(OverlayStyleRules.contrastRatio(
                OverlayStyleRules.displayColor(CaptionTextStyle.TRANSLATION_DEFAULT, c.contrastBase), c.contrastBase
            ) >= 2.99, "default translation readable on overlay panel")
        }
        expect(false, OverlayVisualStyle.defaults.glass, "glass is opt-in")
        val dynamic = ThemeRules.brandLight.copy(isDark = false, dynamic = true, primary = 0xFF7C4DFF.toInt())
        check(dynamic.dynamic, "dynamic role flag retained")
        check(ThemeRules.overlayColors(dynamic, false).panelBottom != flat.panelBottom,
            "dynamic primary tints overlay panel")
        // 品牌浅色/深色的基础 Material 角色仍保证正文与主按钮文字对比。
        for (roles in listOf(ThemeRules.brandLight, ThemeRules.brandDark)) {
            check(OverlayStyleRules.contrastRatio(roles.onSurface, roles.surface) >= 4.5, "onSurface contrast")
            check(OverlayStyleRules.contrastRatio(roles.onPrimary, roles.primary) >= 4.5, "onPrimary contrast")
            check(OverlayStyleRules.contrastRatio(roles.onSecondaryContainer, roles.secondaryContainer) >= 4.5, "onSecondaryContainer contrast")
            check(OverlayStyleRules.contrastRatio(roles.onError, roles.error) >= 4.5, "onError contrast")
        }
    }
}

private fun tempDirectory(prefix: String): File {
    val root = File(System.getProperty("subtitlelite.repo") ?: ".", "work")
    if (!root.isDirectory) root.mkdirs()
    return Files.createTempDirectory(root.toPath(), prefix).toFile()
}

private fun logTests() {
    test("A2-LOG-01 脱敏：拒绝字幕正文/凭据/URL/异常消息形状，只留白名单 key=value 元数据") {
        val line = LogSanitizer.line("INFO", "mt.state", "id=3 code=cloud lang=ru", 1_700_000_000_000)
        check(line != null && line.contains(" mt.state id=3 code=cloud lang=ru"), "allowed metadata kept: $line")
        check(line!!.startsWith("2023-11-14T22:13:20Z INFO "), "UTC timestamp prefix")
        val hostile = LogSanitizer.line("INFO", "mt.state",
            "text=秘密原文 translation=秘密译文 api_key=sk-abc123 token=abc url=https://evil.example/x " +
                "Authorization=Bearer abc secret=xyz endpoint=api.example.com key=value content=hello 你好世界",
            1_700_000_000_000)
        expect("2023-11-14T22:13:20Z INFO mt.state", hostile, "all sensitive/raw tokens dropped")
        check(!hostile!!.contains("秘密") && !hostile.contains("sk-abc") && !hostile.contains("http") &&
            !hostile.contains("Bearer") && !hostile.contains("你好"), "no private content in output")
        expect("model=deepseek-v4-flash pid=42 ok=true", LogSanitizer.detail(
            "model=deepseek-v4-flash base=https://api.example.com/v1 pid=42 ok=true user=a@b.com path=a/b"
        ), "model/enum/number kept; URL/user/path values dropped")
        expect("", LogSanitizer.detail("Hello world 这是一整句字幕 没有任何键"), "free text with spaces dropped")
        expect(null, LogSanitizer.line("INFO", "Caption text", "x=1", 1), "invalid event name rejected")
        expect(null, LogSanitizer.line("INFO", "UPPER", "", 1), "uppercase event rejected")
        expect(null, LogSanitizer.line("INFO", "", "", 1), "empty event rejected")
        expect(null, LogSanitizer.line("INFO", "bad:name", "", 1), "colon event rejected")
        expect("2023-11-14T22:13:20Z INFO a.b_c-1 id=1", LogSanitizer.line("WARN", "a.b_c-1", "id=1", 1_700_000_000_000)
            ?.replace(" WARN ", " INFO "), "dotted/underscore event names allowed")
        expect("2023-11-14T22:13:20Z INFO tick id=1", LogSanitizer.line("verbose", "tick", "id=1", 1_700_000_000_000),
            "unknown level normalized to INFO")
        check(LogSanitizer.line("INFO", "overlong", "id=" + "9".repeat(100), 1) == null ||
            LogSanitizer.line("INFO", "overlong", "id=" + "9".repeat(100), 1)!!.length < 300, "line length bounded")
    }

    test("A2-LOG-02 轮转：单文件≤上限、最多5个文件、保留最新，清除独立") {
        val dir = File(tempDirectory("a2log-"), "run_logs")
        var now = 1_700_000_000_000
        val store = RotatingLogStore(dir, maxBytes = 600, maxFiles = 5) { now += 1000; now }
        check(!store.append("INFO", "Bad Event", "id=1"), "invalid event not persisted")
        expect(0, store.files().size, "no file created by rejected event")
        for (i in 0..199) check(store.append("INFO", "tick", "i=$i"), "append $i")
        val files = store.files()
        expect(5, files.size, "at most five files after heavy rotation")
        expect("run.log", files.first().name, "current file first")
        expect(listOf("run.log", "run.log.1", "run.log.2", "run.log.3", "run.log.4"), files.map { it.name }, "fixed archive names")
        for (f in files) check(f.length() in 1..600, "file ${f.name} bounded: ${f.length()}")
        val newest = store.read(files[0])
        check(newest.contains("i=199"), "newest record in current file")
        check(newest.contains("i=19") || newest.contains("i=1"), "recent window retained")
        check(files.all { f -> !store.read(f).lines().any { it.endsWith(" i=0") } }, "oldest records rotated out")
        val totalNumbers = files.joinToString("\n") { store.read(it) }.lines().filter { it.contains(" tick ") }
            .mapNotNull { Regex(" i=(\\d+)$").find(it)?.groupValues?.get(1)?.toInt() }.toSet()
        check(totalNumbers.maxOrNull() == 199, "last record retained")
        check(totalNumbers.size <= 5 * 16, "bounded number of retained records")
        expect(5, store.clear(), "clear removes all rotated files")
        expect(0, store.files().size, "all log files gone")
        check(store.read(File(dir, "../other.log")) == "", "read outside log dir refused")
    }
}

private fun transcriptTests() {
    val keyA = TranscriptStore.token(1_000_000_000L, 5L)

    fun richTimeline() = CaptionTimeline(true).apply {
        wire("F\t1\tHello world.", 10)
        wire("T\t1\tHallo", 20)
        wire("F\t2\t你好", 30)
        wire("S\t2\tmissing", 40)
        wire("F\t3\tSecond.", 50)
        wire("D\t3\tcloud\tZweite.", 60)
        wire("F\t4\tПривет", 70)
        wire("D\t4\tcloud\tПривет, мир", 80)
        wire("F\t5\tこんにちは", 90)
        wire("D\t5\tcloud\tこんにちは世界", 100)
    }

    fun session(timeline: CaptionTimeline, key: String, sid: Long = 5L) = TranscriptSession(
        key = key, sessionId = sid, startedAtMs = 1_000L, endedAtMs = 2_000L,
        modeLabel = "云端翻译", directionLabel = "英语 → 德语", entries = timeline.history.transcriptEntries()
    )

    test("A2-TXT-01 空会话不保存；有字幕会话原子写 UTF-8 TXT，含方向/原文/译文/预览/缺译/多语种") {
        val dir = File(tempDirectory("a2txt-"), "transcripts")
        val store = TranscriptStore(dir, 5) { 3_000L }
        val empty = TranscriptSession(TranscriptStore.token(2_000_000_000L, 6L), 6L, 10L, 20L, "仅原文", "不翻译（仅原文）", emptyList())
        expect(null, store.checkpoint(empty), "empty session has no active file")
        expect(null, store.complete(empty), "empty session not saved")
        expect(0, store.list().size, "no completed record for empty session")
        expect(0, dir.listFiles().orEmpty().size, "empty session leaves no files")

        val timeline = richTimeline()
        val s = session(timeline, keyA)
        val active = store.checkpoint(s)
        check(active != null && active.isFile && active.name == "active-$keyA.txt", "active checkpoint written")
        val activeText = String(active!!.readBytes(), Charsets.UTF_8)
        check(activeText.contains("进行中") && activeText.contains("Hello world."), "checkpoint is recoverable")
        expect(0, store.list().size, "active session is independent of completed five")

        val saved = store.complete(s)
        expect(File(dir, "session-$keyA.txt"), saved, "completed file path")
        check(!active.exists(), "active checkpoint removed after completion")
        val text = store.read(saved!!)
        for (expected in listOf("SubtitleLite 字幕会话记录（UTF-8）", "记录状态: 正常关闭", "会话编号: $keyA",
            "开始时间(UTC): 1970-01-01T00:00:01Z", "结束时间(UTC): 1970-01-01T00:00:02Z",
            "翻译方式: 云端翻译", "语言方向: 英语 → 德语", "[1] 原文", "Hello world.", "Hallo",
            "译文（预览，未完成）", "[2] 原文", "你好", "译文: 缺译（未安装翻译模型）", "Zweite.",
            "Привет, мир", "こんにちは世界")) {
            check(text.contains(expected), "TXT missing <$expected>")
        }
        check(!text.contains(".tmp"), "no staging content")
        check(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }, "no staging file remains")
        expect(1, store.list().size, "one completed session")
        expect("正常关闭", text.lines().first { it.startsWith("记录状态:") }.substringAfter("记录状态: "), "status header")

        // 完成后的同 key 再调用不改写已有文件（不可变完成记录）。
        val originalBytes = saved.readBytes()
        val again = store.complete(s.copy(entries = s.entries.take(1), endedAtMs = 9_999))
        expect(saved, again, "same file returned")
        check(originalBytes.contentEquals(saved.readBytes()), "completed file is immutable on repeated close")
    }

    test("A2-TXT-02 最多保留最近5份：第6次淘汰最旧；活动会话不占名额；完成后仍只5份") {
        val dir = File(tempDirectory("a2txt-"), "transcripts")
        val store = TranscriptStore(dir, 5) { 9_000L }
        val keys = mutableListOf<String>()
        for (i in 0..5) {
            val key = TranscriptStore.token(1_000_000_000L + i * 1000L, 10L + i)
            keys += key
            val timeline = CaptionTimeline(true)
            timeline.wire("F\t1\tSession sentence $i.", 10)
            timeline.wire("D\t1\tcloud\t会话 $i 的译文 $i。", 20)
            check(store.complete(session(timeline, key, 10L + i)) != null, "complete session $i")
        }
        val records = store.list()
        expect(5, records.size, "never more than five completed files")
        expect(keys.drop(1).reversed(), records.map { it.key }, "newest five by timestamp, oldest evicted")
        check(dir.listFiles().orEmpty().none { it.name.contains(keys.first()) }, "oldest physical file deleted")
        check(dir.listFiles().orEmpty().all { it.name.startsWith("session-") && it.name.endsWith(".txt") }, "only completed txt files")
        // 活动会话不占五份名额；它完成后才进入完成集合并淘汰最旧完成文件。
        val activeKey = TranscriptStore.token(1_000_000_000L + 50_000L, 99L)
        val activeTimeline = CaptionTimeline(true)
        activeTimeline.wire("F\t1\tActive session.", 10)
        val active = session(activeTimeline, activeKey, 99)
        store.checkpoint(active)
        expect(5, store.list().size, "active does not consume completed slot")
        check(File(dir, "active-$activeKey.txt").isFile, "active exists alongside five completed")
        check(dir.listFiles().orEmpty().count { it.name.startsWith("session-") } == 5, "still exactly five completed")
        store.complete(active)
        val after = store.list()
        expect(5, after.size, "sixth completed still five")
        expect(activeKey, after.first().key, "newest first")
        check(after.none { it.key == keys[1] }, "second oldest now evicted")
        check(!File(dir, "active-$activeKey.txt").exists(), "active cleaned")
        expect(5, dir.listFiles().orEmpty().count { it.isFile && it.name.endsWith(".txt") }, "directory exactly five files")
        // 写入顺序与时间戳严格有序：key 前缀就是排序依据。
        check(after.map { it.key }.zipWithNext().all { (a, b) -> a > b }, "records sorted by timestamp key")
    }

    test("A2-TXT-03 并发/重复关闭幂等：同 key 只一个文件不重复淘汰；写入失败不毁既有记录") {
        val dir = File(tempDirectory("a2txt-"), "transcripts")
        val store = TranscriptStore(dir, 5) { 9_000L }
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tConcurrent close.", 10)
        timeline.wire("D\t1\tcloud\t并发关闭。", 20)
        val s = session(timeline, keyA)
        val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val returned = java.util.Collections.synchronizedList(mutableListOf<File?>())
        val threads = (1..4).map {
            Thread {
                try { returned += store.complete(s) } catch (t: Throwable) { failures += t }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        check(failures.isEmpty(), "concurrent complete threw: $failures")
        expect(1, returned.filterNotNull().distinct().size, "all completers observe the same one file")
        expect(1, store.list().size, "exactly one completed record")
        check(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }, "no tmp after concurrent complete")
        val body = store.read(returned.filterNotNull().first())
        check(body.contains("Concurrent close.") && body.contains("并发关闭。"), "complete content")

        // 失败路径：让下一个目标路径被目录占用，move 无法原子覆盖 → 不应删除既有 A 记录或遗留 tmp。
        val keyB = TranscriptStore.token(1_000_000_000L + 5000L, 8L)
        val blocking = File(dir, "session-$keyB.txt").apply { mkdirs() }
        val timelineB = CaptionTimeline(true)
        timelineB.wire("F\t1\tBlocked save.", 10)
        var failed = false
        try { store.complete(session(timelineB, keyB, 8)) } catch (_: java.io.IOException) { failed = true }
        check(failed, "blocked target reports IOException")
        check(store.list().any { it.key == keyA }, "existing record A survives failed save")
        check(blocking.isDirectory, "conflicting directory untouched")
        check(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }, "failed save cleaned its temp file")
        check(store.read(File(dir, "session-$keyA.txt")).contains("Concurrent close."), "existing content unchanged after failure")
    }

    test("A2-TXT-04 活动检查点异常恢复：标异常结束、幂等、同key已完成不被覆盖、空白活动不生成记录") {
        val dir = File(tempDirectory("a2txt-"), "transcripts")
        val store = TranscriptStore(dir, 5) { 3_000L }
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\tRecover me.", 10)
        timeline.wire("D\t1\tcloud\t恢复我。", 20)
        val s = session(timeline, keyA, 7L)
        val active = store.checkpoint(s)
        check(active!!.isFile, "active before crash")
        expect(1, store.recover(), "recover one active checkpoint")
        val recoveredFile = File(dir, "session-$keyA.txt")
        check(recoveredFile.isFile && !active.exists(), "active renamed/promoted")
        val text = store.read(recoveredFile)
        check(text.contains("异常结束") && text.contains("Recover me.") && text.contains("恢复我。"), "recovered content marked abnormal")
        expect(0, store.recover(), "second recover is idempotent")
        expect(1, store.list().size, "no duplicate record after second recover")
        // 同 key 已有完成文件时，新残留 active 不得覆盖正常完成记录。
        store.checkpoint(s)
        check(active.isFile, "stale active recreated for test")
        val normalSnapshot = recoveredFile.readBytes()
        expect(0, store.recover(), "stale active with completed sibling is not recovered again")
        check(!active.exists(), "stale active discarded")
        check(normalSnapshot.contentEquals(recoveredFile.readBytes()), "completed content not overwritten by stale active")
        // 空白遗留活动文件不产生空记录。
        val blankKey = TranscriptStore.token(1_000_000_999L, 1L)
        File(dir, "active-$blankKey.txt").writeText("   \n", Charsets.UTF_8)
        File(dir, "session-cleanup.txt.tmp").writeText("tmp", Charsets.UTF_8)
        expect(0, store.recover(), "blank active ignored")
        check(!File(dir, "active-$blankKey.txt").exists(), "blank active removed")
        check(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }, "stale tmp cleaned on recover")
        expect(1, store.list().size, "still one valid record")
    }

    test("A2-TXT-05 会话目录清空不影响运行日志；UTF-8 字节完整；活动无字幕不建检查点") {
        val root = tempDirectory("a2txt-")
        val logsDir = File(root, "run_logs")
        val transcriptsDir = File(root, "transcripts")
        val logs = RotatingLogStore(logsDir, 600, 5) { 1_700_000_000_000 }
        check(logs.append("INFO", "transcript.saved", "entries=1"), "log record")
        val store = TranscriptStore(transcriptsDir, 5) { 3_000L }
        val timeline = CaptionTimeline(true)
        timeline.wire("F\t1\t中文 / Русский / 日本語 / emoji 🙂", 10)
        timeline.wire("D\t1\tcloud\t中文译文 / Русский перевод / 日本語訳 / 🙂", 20)
        val s = session(timeline, keyA, 5L)
        expect(null, store.checkpoint(s.copy(entries = emptyList())), "no active file for empty entries")
        check(!File(transcriptsDir, "active-$keyA.txt").exists(), "checkpoint not created for empty")
        val saved = store.complete(s)!!
        val text = String(saved.readBytes(), Charsets.UTF_8)
        for (piece in listOf("中文 / Русский / 日本語 / emoji 🙂", "中文译文 / Русский перевод / 日本語訳 / 🙂")) {
            check(text.contains(piece), "UTF-8 content round-trip lost <$piece>")
        }
        check(saved.readBytes().size > text.length, "multi-byte UTF-8 bytes written")
        val deleted = store.deleteAll()
        expect(1, deleted, "one transcript deleted")
        expect(0, store.list().size, "transcript list empty")
        check(logs.files().isNotEmpty(), "clearing transcripts keeps run logs")
        check(logs.read(logs.files().first()).contains("transcript.saved"), "run log content preserved")
        check(store.read(File(root, "run_logs/run.log")) == "", "transcript read refuses files outside directory")
    }
}

private fun alpha3SizeTests() {
    test("A3-SIZE-01 默认与旧偏好兼容：heightProgress 缺省为 null、存在才夹取，宽度/旧高度上限/静默不变") {
        val defaults = OverlayVisualStyle.defaults
        expect(null, defaults.heightProgress, "new height progress unset by default")
        expect(100, defaults.widthPercent, "width default unchanged")
        expect(100, defaults.heightPercent, "legacy height percent default unchanged")
        expect(null, OverlayStyleRules.decodeHeightProgress(false, 9999), "absent preference keeps legacy adaptive")
        expect(0, OverlayStyleRules.decodeHeightProgress(true, -50), "present preference clamps low")
        expect(1000, OverlayStyleRules.decodeHeightProgress(true, 9999), "present preference clamps high")
        expect(0, OverlayStyleRules.decodeHeightProgress(true, 0), "zero is explicit minimum, not unset")
        expect(500, OverlayStyleRules.decodeHeightProgress(true, 500), "in-range preference kept")
        val both = OverlayStyleRules.normalize(
            OverlayVisualStyle(heightPercent = 60, widthPercent = 75, heightProgress = 2222)
        )
        expect(60, both.heightPercent, "legacy percent preserved alongside new progress")
        expect(75, both.widthPercent, "width unchanged alongside new progress")
        expect(1000, both.heightProgress, "normalized progress clamped high")
        expect(null, OverlayStyleRules.normalize(OverlayVisualStyle()).heightProgress, "normalize keeps unset null")
        val portrait = ScreenRect(0, 0, 1264, 2780)
        val landscape = ScreenRect(0, 0, 2780, 1264)
        expect(695, AdaptiveOverlaySizing.heightLimit(portrait, 100), "legacy portrait cap unchanged")
        expect(190, AdaptiveOverlaySizing.heightLimit(landscape, 60), "legacy landscape scaled cap unchanged")
        expect(417, AdaptiveOverlaySizing.activeHeight(portrait, portrait, 2000, 22, 64, 60),
            "legacy adaptive height cap unchanged without progress")
        expect(1564, AdaptiveOverlaySizing.widthLimit(3000, 75), "width limit unchanged")
        expect(100, AdaptiveOverlaySizing.idle(portrait, portrait, 100, 100).height, "idle small panel unchanged")
        expect(64, AdaptiveOverlaySizing.idle(portrait, portrait, 50, 50).height, "legacy scaled idle floor unchanged")
    }

    test("A3-SIZE-02 高度范围与连续插值：横竖屏从当前字体所需高度到 min(安全区, 屏高/2)，端点/中点/回映射") {
        val portraitBounds = ScreenRect(0, 0, 1264, 2780)
        val portraitSafe = ScreenRect(0, 80, 1264, 2680)
        val requiredViewport = AdaptiveOverlaySizing.requiredViewportHeight(50f, 46f, true, 7f, 12f)
        expect(115, requiredViewport, "measured two-line viewport requirement")
        val portraitRange = AdaptiveOverlaySizing.heightRange(portraitBounds, portraitSafe, requiredViewport, 24)
        expect(139, portraitRange.minimum, "minimum = two-line requirement + window vertical padding")
        expect(1390, portraitRange.maximum, "maximum = min(safe height 2600, half of 2780)")
        expect(139, AdaptiveOverlaySizing.resolveHeight(0, portraitRange), "progress 0 = content-required height")
        expect(1390, AdaptiveOverlaySizing.resolveHeight(1000, portraitRange), "progress 1000 = half-screen limit")
        expect(139, AdaptiveOverlaySizing.resolveHeight(-50, portraitRange), "progress below range clamps to minimum")
        expect(1390, AdaptiveOverlaySizing.resolveHeight(9999, portraitRange), "progress above range clamps to maximum")
        expect(765, AdaptiveOverlaySizing.resolveHeight(500, portraitRange), "progress 500 = midpoint rounded")
        val span = portraitRange.span
        var previous = -1
        for (p in 0..AdaptiveOverlaySizing.HEIGHT_PROGRESS_MAX) {
            val expected = portraitRange.minimum + ((span.toLong() * p + 500L) / 1000L).toInt()
            val actual = AdaptiveOverlaySizing.resolveHeight(p, portraitRange)
            expect(expected, actual, "linear interpolation at $p")
            check(actual >= previous, "progress must be monotonic at $p")
            if (previous >= 0) check(actual - previous <= 2, "no coarse jump between adjacent progress values at $p")
            previous = actual
        }
        expect(0, AdaptiveOverlaySizing.progressForHeight(portraitRange.minimum - 100, portraitRange),
            "height below range maps to 0")
        expect(1000, AdaptiveOverlaySizing.progressForHeight(portraitRange.maximum + 100, portraitRange),
            "height above range maps to 1000")
        for (p in listOf(0, 1, 250, 333, 500, 750, 999, 1000)) {
            val roundTrip = AdaptiveOverlaySizing.progressForHeight(
                AdaptiveOverlaySizing.resolveHeight(p, portraitRange), portraitRange
            )
            check(kotlin.math.abs(roundTrip - p) <= 1, "progress round-trip at $p: $roundTrip")
        }
        val landscapeBounds = ScreenRect(0, 0, 2780, 1264)
        val landscapeSafe = ScreenRect(0, 60, 2780, 1184)
        val landscapeRange = AdaptiveOverlaySizing.heightRange(landscapeBounds, landscapeSafe, requiredViewport, 24)
        expect(139, landscapeRange.minimum, "landscape minimum uses the same measured requirement")
        expect(632, landscapeRange.maximum, "landscape half = 632")
        expect(316, AdaptiveOverlaySizing.heightLimit(landscapeBounds, 100), "legacy landscape cap remains 316")
        check(landscapeRange.maximum > AdaptiveOverlaySizing.heightLimit(landscapeBounds, 100),
            "new landscape range exceeds the old fixed cap")
        expect(632, AdaptiveOverlaySizing.resolveHeight(1000, landscapeRange), "landscape endpoint reaches half height")
        expect(386, AdaptiveOverlaySizing.resolveHeight(500, landscapeRange), "landscape midpoint rounded")
    }

    test("A3-SIZE-03 字体实测行高、行距和内边距：双语为两行，仅原文减一行且不留空行") {
        val both = AdaptiveOverlaySizing.requiredViewportHeight(50f, 46f, true, 7f, 12f)
        val sourceOnly = AdaptiveOverlaySizing.requiredViewportHeight(50f, 46f, false, 7f, 12f)
        expect(115, both, "source 50 + translation 46 + gap 7 + inset 12")
        expect(62, sourceOnly, "source 50 + inset 12; hidden translation adds nothing")
        expect(53, both - sourceOnly, "bilingual adds translation line plus line gap")
        val largerSource = AdaptiveOverlaySizing.requiredViewportHeight(64f, 46f, true, 7f, 12f)
        val largerTranslation = AdaptiveOverlaySizing.requiredViewportHeight(50f, 60f, true, 7f, 12f)
        check(largerSource > both && largerTranslation > both, "either font size changes measured requirement")
        val bounds = ScreenRect(0, 0, 1264, 2780)
        val safe = ScreenRect(0, 80, 1264, 2680)
        val bilingualRange = AdaptiveOverlaySizing.heightRange(bounds, safe, both, 24)
        val sourceOnlyRange = AdaptiveOverlaySizing.heightRange(bounds, safe, sourceOnly, 24)
        val largerRange = AdaptiveOverlaySizing.heightRange(bounds, safe, largerSource, 24)
        expect(139, bilingualRange.minimum, "two lines + window vertical padding")
        expect(86, sourceOnlyRange.minimum, "source-only minimum drops one line")
        expect(153, largerRange.minimum, "larger source font raises minimum")
        check(sourceOnlyRange.minimum < bilingualRange.minimum && bilingualRange.minimum < largerRange.minimum,
            "minimum follows measured font size and translation visibility")
        expect(1390, sourceOnlyRange.maximum, "hiding translation does not change maximum")
        check(largerRange.minimum >= largerSource + 24, "font growth raises lower bound")
        val tight = AdaptiveOverlaySizing.heightRange(bounds, safe, both, 0)
        expect(115, tight.minimum, "without window padding the measured viewport is the minimum")
        expect(1390, tight.maximum, "padding never changes the upper bound")
    }

    test("A3-SIZE-04 极小屏与安全区：下限不得超过上限，先取安全区/半屏极限，进度不再撑破屏幕") {
        val bounds = ScreenRect(0, 0, 1264, 2780)
        val tinySafe = ScreenRect(0, 0, 1264, 80)
        val tiny = AdaptiveOverlaySizing.heightRange(bounds, tinySafe, 115, 24)
        expect(80, tiny.minimum, "tiny safe height clamps required height down")
        expect(80, tiny.maximum, "tiny safe height is the upper bound")
        expect(0, tiny.span, "no room for a range in an extreme window")
        for (p in listOf(0, 1, 500, 999, 1000)) {
            expect(80, AdaptiveOverlaySizing.resolveHeight(p, tiny), "tiny window stays at safe limit for $p")
        }
        expect(0, AdaptiveOverlaySizing.progressForHeight(80, tiny), "zero span maps to 0")
        val shortHalf = AdaptiveOverlaySizing.heightRange(
            ScreenRect(0, 0, 1264, 400), ScreenRect(0, 0, 1264, 300), 115, 24
        )
        expect(200, shortHalf.maximum, "half of window height 400 wins over larger safe 300")
        expect(139, shortHalf.minimum, "required height fits below half window")
        val halfTight = AdaptiveOverlaySizing.heightRange(
            ScreenRect(0, 0, 1264, 200), ScreenRect(0, 0, 1264, 200), 115, 24
        )
        expect(100, halfTight.minimum, "required height clamps to half window")
        expect(100, halfTight.maximum, "half window is also the upper bound")
        val onePixel = AdaptiveOverlaySizing.heightRange(
            ScreenRect(0, 0, 100, 1), ScreenRect(0, 0, 100, 1), 50, 0
        )
        expect(1, onePixel.maximum, "half of one pixel still keeps at least one pixel")
        expect(1, onePixel.minimum, "tiny bounds clamp minimum to one")
        val landscapeBounds = ScreenRect(0, 0, 2780, 1264)
        val landscapeSafe = ScreenRect(0, 60, 2780, 360)
        val landscapeRange = AdaptiveOverlaySizing.heightRange(landscapeBounds, landscapeSafe, 115, 24)
        expect(139, landscapeRange.minimum, "required height still fits in 300px safe area")
        expect(300, landscapeRange.maximum, "safe height 300 is below half 632")
        val hugePadding = AdaptiveOverlaySizing.heightRange(bounds, ScreenRect(0, 0, 1264, 600), 115, 2000)
        expect(600, hugePadding.minimum, "huge padding clamps lower bound to available limit")
        expect(600, hugePadding.maximum, "huge padding cannot exceed available limit")
        for (safeHeight in listOf(1, 64, 80, 139, 500, 2600)) {
            val range = AdaptiveOverlaySizing.heightRange(bounds, ScreenRect(0, 0, 1264, safeHeight), 115, 24)
            check(range.maximum <= minOf(safeHeight, 1390), "maximum exceeds safe/half at $safeHeight")
            check(range.minimum in 1..range.maximum, "invalid range at $safeHeight")
        }
    }

    test("A3-SIZE-05 自选高度仅为上限，超长句完整文本仍能横向回看") {
        val bounds = ScreenRect(0, 0, 1264, 2780)
        val safe = ScreenRect(0, 80, 1264, 2680)
        val range = AdaptiveOverlaySizing.heightRange(bounds, safe, 115, 24)
        val chosenWindow = AdaptiveOverlaySizing.resolveHeight(300, range)
        expect(514, chosenWindow, "chosen explicit window height")
        val viewport = chosenWindow - 24
        val spacing = StripSpacing(3, 10, 22)
        expect(56, spacing.fit(listOf(50), emptyList(), chosenWindow).height, "short line is not stretched")
        val tooLong = spacing.fit(List(24) { 50 }, List(12) { 50 }, chosenWindow)
        expect(StripRows(4, 3, 464), tooLong, "whole rows at the tail, both languages remain readable")
        val state = CompactViewportState(viewport.toFloat(), 12f)
        state.update(listOf(CompactBlock("long", 3200f, 2800f), CompactBlock("next", 600f, 500f)))
        val maximumBefore = state.maximum
        check(maximumBefore > 0f, "long sentence needs horizontal travel")
        check(state.following, "starts following")
        state.beginUserScroll()
        state.scrollBy(240f)
        check(!state.following, "manual review stops following")
        check(state.offset < maximumBefore, "scroll returns to earlier text")
        check(state.placements().isNotEmpty(), "earlier text is placed for review")
        state.update(listOf(
            CompactBlock("long", 3200f, 2800f),
            CompactBlock("next", 600f, 500f),
            CompactBlock("new", 400f, 300f)
        ))
        check(!state.following, "new final does not steal manual review")
        check(state.offset >= 0f && state.offset <= state.maximum, "anchor stays in range")
        check(state.maximum >= maximumBefore, "long sentence remains scrollable after update")
        state.returnLive()
        check(state.following, "return live restores following")
        near(state.maximum, state.offset, 0.001f, "return live at tail")
    }

    test("A3-SIZE-06 显式进度与旧偏好共存：新范围优先于旧高度上限，0 是合法最小值，静默和宽度独立") {
        val bounds = ScreenRect(0, 0, 1264, 2780)
        val safe = ScreenRect(0, 80, 1264, 2680)
        val legacyPercent = 50
        val legacyCap = AdaptiveOverlaySizing.heightLimit(bounds, legacyPercent)
        expect(348, legacyCap, "old 50% portrait cap unchanged")
        val range = AdaptiveOverlaySizing.heightRange(bounds, safe, 115, 24)
        val style = OverlayStyleRules.normalize(
            OverlayVisualStyle(widthPercent = 75, heightPercent = legacyPercent, heightProgress = 900)
        )
        expect(legacyPercent, style.heightPercent, "legacy percent kept for idle/backward compatibility")
        expect(900, style.heightProgress, "explicit progress kept")
        val explicitHeight = AdaptiveOverlaySizing.resolveHeight(style.heightProgress!!, range)
        expect(1265, explicitHeight, "explicit 900 progress resolves from the new range")
        check(explicitHeight > legacyCap, "explicit progress ignores old 50% height cap")
        check(explicitHeight <= range.maximum, "explicit height within half-screen/safe")
        val zero = AdaptiveOverlaySizing.resolveHeight(0, range)
        expect(range.minimum, zero, "explicit zero resolves to current content minimum")
        check(zero < legacyCap, "explicit zero is distinct from legacy 50% cap")
        expect(null, OverlayStyleRules.normalize(OverlayVisualStyle(heightPercent = 50)).heightProgress,
            "absent progress keeps adaptive behavior")
        val idle = AdaptiveOverlaySizing.idle(safe, bounds, style.widthPercent, style.heightPercent)
        expect(64, idle.height, "idle plate stays small 64px even with explicit tall main height")
        expect(0.10f, idle.alpha, "idle alpha unchanged")
        check(explicitHeight > idle.height, "main explicit height does not change idle small plate")
        expect(1564, AdaptiveOverlaySizing.widthLimit(3000, style.widthPercent), "width preference independent of heightProgress")
    }
}

fun main() {
    languageTests()
    hotSwitchTests()
    styleTests()
    logTests()
    transcriptTests()
    alpha3SizeTests()
    finishTests("alpha2-logic")
}
