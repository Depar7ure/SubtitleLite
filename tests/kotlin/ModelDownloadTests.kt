package com.harness.subtitlelite

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val MD_GITHUB_TEST_URL =
    "https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/SubtitleLite-M2-models.zip"

private fun mdHex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun mdWrite(file: File, bytes: ByteArray) {
    file.parentFile?.mkdirs()
    file.writeBytes(bytes)
}

private fun mdRead(file: File): ByteArray = file.readBytes()

private fun mdWithTemp(block: (File) -> Unit) {
    val dir = Files.createTempDirectory("subtitlelite-models-test-").toFile()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

private fun mdFails(label: String, block: () -> Unit): ModelPolicyException {
    try {
        block()
    } catch (failure: ModelPolicyException) {
        return failure
    }
    throw AssertionError("$label: expected ModelPolicyException")
}

private fun mdRawSpec(
    data: ByteArray,
    kind: ModelKind = ModelKind.PLAMO,
    name: String = "model.gguf",
    sha: String = mdHex(data),
    url: String = MD_GITHUB_TEST_URL
): ModelSpec = ModelSpec(
    kind = kind,
    url = url,
    bytes = data.size.toLong(),
    sha256 = sha,
    zipped = false,
    members = listOf(ModelMember(name, data.size.toLong(), sha)),
    allowedHosts = listOf(HostRule("github.com"), HostRule("release-assets.githubusercontent.com")),
    sourceNote = "test source",
    licenseNote = "test license"
)

private fun mdZip(
    entries: List<Pair<String, ByteArray>>,
    method: Int = ZipEntry.STORED,
    comment: String? = null
): ByteArray {
    val buffer = ByteArrayOutputStream()
    ZipOutputStream(buffer).use { zip ->
        if (comment != null) zip.setComment(comment)
        for ((name, data) in entries) {
            val entry = ZipEntry(name)
            entry.method = method
            if (method == ZipEntry.STORED) {
                entry.size = data.size.toLong()
                entry.compressedSize = data.size.toLong()
                entry.crc = CRC32().apply { update(data) }.value
            }
            zip.putNextEntry(entry)
            if (data.isNotEmpty()) zip.write(data)
            zip.closeEntry()
        }
    }
    return buffer.toByteArray()
}

private fun mdZipSpec(
    zipBytes: ByteArray,
    entries: List<Pair<String, ByteArray>>,
    kind: ModelKind = ModelKind.SENSE_VOICE
): ModelSpec = ModelSpec(
    kind = kind,
    url = MD_GITHUB_TEST_URL,
    bytes = zipBytes.size.toLong(),
    sha256 = mdHex(zipBytes),
    zipped = true,
    members = entries.map { ModelMember(it.first, it.second.size.toLong(), mdHex(it.second)) },
    allowedHosts = listOf(HostRule("github.com")),
    sourceNote = "test source",
    licenseNote = "test license"
)

private fun mdStages(filesDir: File): List<String> =
    ModelStoragePolicy.root(filesDir).list()?.filter { it.startsWith(".stage-") } ?: emptyList()

private fun mdEntries(dir: File): Set<String> = dir.list()?.toSet() ?: emptySet()

private class MdFakeConnection(
    private val status: Int,
    private val headers: Map<String, String> = emptyMap(),
    body: ByteArray = ByteArray(0)
) : DownloadConnection {
    @Volatile var disconnected = false
    @Volatile var readCalls = 0
    private val stream = object : ByteArrayInputStream(body) {
        override fun read(): Int {
            readCalls++
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len > 0) readCalls++
            return super.read(b, off, len)
        }
    }

    override val responseCode: Int get() = status
    override fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    override val input: InputStream get() = stream
    override fun disconnect() {
        disconnected = true
    }
}

private class MdFakeFactory(private val responses: List<MdFakeConnection>) : DownloadConnectionFactory {
    val opened = mutableListOf<MdFakeConnection>()
    val urls = mutableListOf<String>()

    override fun open(url: URL, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadConnection {
        check(opened.size < responses.size) { "unexpected network open #${opened.size + 1}" }
        urls += url.toString()
        val connection = responses[opened.size]
        opened += connection
        return connection
    }
}

private fun mdExpectInstallRejected(label: String, spec: ModelSpec, body: () -> InputStream) {
    mdWithTemp { files ->
        check(!ModelStoragePolicy.initialize(files)) { "$label: fresh init" }
        val target = ModelStoragePolicy.dir(files, spec.kind)
        mdFails(label) { ModelInstaller.install(target, spec, body) }
        check(!target.exists()) { "$label: failed install must not publish target" }
        check(mdStages(files).isEmpty()) { "$label: stage residue ${mdStages(files)}" }
    }
}

fun main() {
    test("catalog: 三个固定模型规格、来源与许可提示") {
        val asr = ModelCatalog.asr
        expect(ModelKind.ASR, asr.kind, "asr kind")
        expect("asr-m2", asr.kind.dirName, "asr dir")
        expect(
            "https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/SubtitleLite-M2-models.zip",
            asr.url, "asr url"
        )
        expect(200_078_837L, asr.bytes, "asr bytes")
        expect("c31aa50088252d93430412fa403e7e66bdc1bc83fdad11f38ffb4b2fdb287d8a", asr.sha256, "asr sha")
        check(asr.zipped, "asr is zip")
        expect(
            listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "silero_vad.onnx"),
            asr.members.map { it.name }, "asr member names"
        )
        expect(
            listOf(181_895_032L, 13_091_040L, 3_228_404L, 56_317L, 1_807_522L),
            asr.members.map { it.size }, "asr member sizes"
        )
        expect(
            listOf(
                "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b",
                "1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa",
                "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0",
                "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3",
                "a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28"
            ),
            asr.members.map { it.sha256 }, "asr member hashes"
        )

        val plamo = ModelCatalog.plamo
        expect("mt-plamo", plamo.kind.dirName, "plamo dir")
        expect(
            "https://modelscope.cn/api/v1/models/pfnet/plamo-3-translate-0.8b-GGUF/repo" +
                "?Revision=master&FilePath=plamo-3-translate-0.8b-Q4_K_M.gguf",
            plamo.url, "plamo url"
        )
        expect(573_126_848L, plamo.bytes, "plamo bytes")
        expect("70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6", plamo.sha256, "plamo sha")
        check(!plamo.zipped, "plamo raw gguf")
        expect(listOf("model.gguf"), plamo.members.map { it.name }, "plamo member")
        expect(573_126_848L, plamo.members.single().size, "plamo member size")
        expect("70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6", plamo.members.single().sha256, "plamo member sha")
        check(plamo.licenseNote.contains("Built with PLaMo"), "plamo attribution")
        check(plamo.licenseNote.contains("Community License"), "plamo license note")

        val sense = ModelCatalog.senseVoice
        expect("final-sense", sense.kind.dirName, "sense dir")
        expect(
            "https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/SubtitleLite-SenseVoiceSmall-int8.zip",
            sense.url, "sense url"
        )
        expect(239_549_959L, sense.bytes, "sense bytes")
        expect("e6605169e11caf162b391bf14ef368b961bb11a1ea6d3a8d49224e8b344239e7", sense.sha256, "sense sha")
        check(sense.zipped, "sense zip")
        expect(listOf("model.int8.onnx", "tokens.txt"), sense.members.map { it.name }, "sense members")
        expect(listOf(239_233_841L, 315_894L), sense.members.map { it.size }, "sense sizes")
        expect(
            listOf(
                "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
            ),
            sense.members.map { it.sha256 }, "sense member hashes"
        )
        check(sense.licenseNote.contains("FunASR"), "sense license note")
        check(sense.licenseNote.contains("许可"), "sense license warning present")
        expect(ModelCatalog.all, listOf(asr, plamo, sense), "all specs")
        for (kind in ModelKind.values()) expect(ModelCatalog.spec(kind).kind, kind, "spec lookup $kind")

        // 按 HEAD 实测收紧：GitHub 仅起始站与该精确资产主机；ModelScope 固定主机属于其子域。
        check(asr.allowedHosts.any { it.permits("github.com") }, "github start allowed")
        check(asr.allowedHosts.any { it.permits("release-assets.githubusercontent.com") }, "github asset host allowed")
        check(!asr.allowedHosts.any { it.permits("objects.githubusercontent.com") }, "unobserved github object host not allowed")
        check(!asr.allowedHosts.any { it.permits("cdn-lfs-cn-1.modelscope.cn") }, "github family separate")
        check(plamo.allowedHosts.any { it.permits("modelscope.cn") }, "modelscope start allowed")
        check(plamo.allowedHosts.any { it.permits("cdn-lfs-cn-1.modelscope.cn") }, "measured modelscope CDN allowed")
        check(!plamo.allowedHosts.any { it.permits("github.com") }, "modelscope family separate")
    }

    test("layout: 首次只建 models 根，三模型同一父目录且不预建空子目录") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "fresh init")
            val root = ModelStoragePolicy.root(files)
            check(root.isDirectory, "models root exists")
            expect("models", root.name, "root name")
            expect(emptySet<String>(), mdEntries(root), "no empty model placeholders")
            for (kind in ModelKind.values()) {
                val dir = ModelStoragePolicy.dir(files, kind)
                expect("models", dir.parentFile?.name, "parent ${kind.name}")
                expect(root, dir.parentFile, "same root ${kind.name}")
                expect(false, dir.exists(), "dir absent ${kind.name}")
                expect(ModelPresence.ABSENT, ModelInstalledPolicy.presence(dir, ModelCatalog.spec(kind)), "absent ${kind.name}")
            }
            expect(false, ModelStoragePolicy.initialize(files), "second init is no-op")
            expect(emptySet<String>(), mdEntries(root), "still no placeholders")
        }
    }

    test("layout: 旧版三目录整体迁移并保留内容，幂等") {
        mdWithTemp { files ->
            val a = "legacy-m2".toByteArray()
            val b = "legacy-plamo".toByteArray()
            val c = "legacy-sense".toByteArray()
            mdWrite(File(files, "asr-m2/encoder.onnx"), a)
            mdWrite(File(files, "mt-plamo/model.gguf"), b)
            mdWrite(File(files, "final-sense/model.int8.onnx"), c)
            expect(true, ModelStoragePolicy.initialize(files), "migrated")
            val root = ModelStoragePolicy.root(files)
            expect(setOf("asr-m2", "mt-plamo", "final-sense"), mdEntries(root), "all in new root")
            check(mdRead(File(root, "asr-m2/encoder.onnx")).contentEquals(a), "asr content preserved")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(b), "plamo content preserved")
            check(mdRead(File(root, "final-sense/model.int8.onnx")).contentEquals(c), "sense content preserved")
            for (name in listOf("asr-m2", "mt-plamo", "final-sense")) {
                check(!File(files, name).exists(), "legacy $name moved")
            }
            check(!File(files, ModelStoragePolicy.MIGRATION_STAGE).exists(), "migration stage removed")
            expect(false, ModelStoragePolicy.initialize(files), "idempotent after migration")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(b), "content still intact")
        }
    }

    test("layout: 旧版只有部分模型时只迁移已有目录，不补空占位") {
        mdWithTemp { files ->
            val a = "partial-m2".toByteArray()
            val c = "partial-sense".toByteArray()
            mdWrite(File(files, "asr-m2/encoder.onnx"), a)
            mdWrite(File(files, "final-sense/tokens.txt"), c)
            expect(true, ModelStoragePolicy.initialize(files), "partial migrated")
            val root = ModelStoragePolicy.root(files)
            expect(setOf("asr-m2", "final-sense"), mdEntries(root), "only existing legacy dirs")
            check(!File(root, "mt-plamo").exists(), "missing legacy does not create placeholder")
            check(mdRead(File(root, "asr-m2/encoder.onnx")).contentEquals(a), "asr intact")
            check(mdRead(File(root, "final-sense/tokens.txt")).contentEquals(c), "sense intact")
            for (name in listOf("asr-m2", "final-sense")) check(!File(files, name).exists(), "legacy $name gone")
        }
    }

    test("layout: 中断的旧目录迁移可恢复，发布前不出现假根") {
        mdWithTemp { files ->
            val stage = File(files, ModelStoragePolicy.MIGRATION_STAGE)
            val stagedAsr = "already-in-stage".toByteArray()
            val legacyPlamo = "still-legacy".toByteArray()
            mdWrite(File(stage, "asr-m2/encoder.onnx"), stagedAsr)
            mdWrite(File(files, "mt-plamo/model.gguf"), legacyPlamo)
            val root = ModelStoragePolicy.root(files)
            check(!root.exists(), "root absent before resume")
            check(!File(files, "asr-m2").exists(), "moved legacy dir no longer at old path")
            expect(true, ModelStoragePolicy.initialize(files), "resume migrated")
            expect(setOf("asr-m2", "mt-plamo"), mdEntries(root), "resumed group")
            check(mdRead(File(root, "asr-m2/encoder.onnx")).contentEquals(stagedAsr), "staged asr preserved")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(legacyPlamo), "remaining legacy moved")
            check(!stage.exists(), "stage published")
            check(!File(files, "mt-plamo").exists(), "legacy plamo moved")
        }
    }

    test("layout: 空的新根可迁移后续旧目录，不丢已有内容") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "fresh empty root first")
            val root = ModelStoragePolicy.root(files)
            check(root.isDirectory && mdEntries(root).isEmpty(), "empty new root")
            val a = "downgrade-m2".toByteArray()
            val b = "downgrade-plamo".toByteArray()
            mdWrite(File(files, "asr-m2/encoder.onnx"), a)
            mdWrite(File(files, "mt-plamo/model.gguf"), b)
            expect(true, ModelStoragePolicy.initialize(files), "empty root migration")
            expect(setOf("asr-m2", "mt-plamo"), mdEntries(root), "migrated into root")
            check(mdRead(File(root, "asr-m2/encoder.onnx")).contentEquals(a), "asr preserved")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(b), "plamo preserved")
            for (name in listOf("asr-m2", "mt-plamo")) check(!File(files, name).exists(), "legacy $name gone")
            check(!File(files, ModelStoragePolicy.MIGRATION_STAGE).exists(), "stage gone")
        }
    }

    test("layout: 非空新根与不冲突旧目录可安全并入同根，已有新模型不被覆盖") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init fresh")
            val root = ModelStoragePolicy.root(files)
            val newPlamo = ByteArray(1200) { (it % 233 + 1).toByte() }
            val plamoSpec = mdRawSpec(newPlamo, kind = ModelKind.PLAMO)
            ModelInstaller.install(ModelStoragePolicy.dir(files, ModelKind.PLAMO), plamoSpec) { ByteArrayInputStream(newPlamo) }
            // 模拟旧版回退后把识别和精修写进旧根，而新根已有翻译模型。
            val oldAsr = "old-root-asr".toByteArray()
            val oldSense = "old-root-sense".toByteArray()
            mdWrite(File(files, "asr-m2/encoder.onnx"), oldAsr)
            mdWrite(File(files, "final-sense/tokens.txt"), oldSense)
            expect(true, ModelStoragePolicy.initialize(files), "non-conflicting legacy merged")
            expect(setOf("asr-m2", "mt-plamo", "final-sense"), mdEntries(root), "all models in one root")
            check(mdRead(File(root, "asr-m2/encoder.onnx")).contentEquals(oldAsr), "legacy asr moved into root")
            check(mdRead(File(root, "final-sense/tokens.txt")).contentEquals(oldSense), "legacy sense moved into root")
            check(ModelInstalledPolicy.verify(File(root, "mt-plamo"), plamoSpec), "existing new plamo not overwritten")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(newPlamo), "existing new plamo bytes intact")
            for (name in listOf("asr-m2", "final-sense")) check(!File(files, name).exists(), "legacy $name moved")
            check(!File(files, ModelStoragePolicy.MIGRATION_STAGE).exists(), "no migration stage left")
            expect(false, ModelStoragePolicy.initialize(files), "idempotent after merge")
        }
    }

    test("layout: 新旧同名并存拒绝覆盖、不发布、清理冲突后可重试") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init fresh")
            val root = ModelStoragePolicy.root(files)
            val newData = "new-root-model".toByteArray()
            val oldData = "old-legacy-model".toByteArray()
            mdWrite(File(root, "mt-plamo/model.gguf"), newData)
            mdWrite(File(files, "mt-plamo/model.gguf"), oldData)
            mdWrite(File(files, "asr-m2/encoder.onnx"), "old-asr".toByteArray())
            val error = mdFails("conflict") { ModelStoragePolicy.initialize(files) }
            check(error.message!!.contains("冲突"), "conflict message: ${error.message}")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(newData), "existing new root not overwritten")
            check(mdRead(File(files, "mt-plamo/model.gguf")).contentEquals(oldData), "legacy conflict not deleted")
            check(File(files, "asr-m2/encoder.onnx").exists(), "legacy asr not partially moved")
            check(!File(files, ModelStoragePolicy.MIGRATION_STAGE).exists(), "no stage created on root conflict")
            // 排除旧目录冲突后重试；已存在的新根模型保持不变。
            check(File(files, "asr-m2").deleteRecursively(), "test resolution removes only legacy asr dir")
            check(File(files, "mt-plamo").deleteRecursively(), "test resolution removes only legacy plamo dir")
            expect(false, ModelStoragePolicy.initialize(files), "retry after resolving conflict")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(newData), "new root still untouched")
            check(!File(root, "asr-m2").exists(), "conflicting legacy asr was not imported")
        }
    }

    test("layout: 旧条目类型错误时迁移失败不误报，修复后可重试完成") {
        mdWithTemp { files ->
            mdWrite(File(files, "asr-m2"), "not-a-directory".toByteArray())
            val plamo = "legacy-plamo".toByteArray()
            mdWrite(File(files, "mt-plamo/model.gguf"), plamo)
            val root = ModelStoragePolicy.root(files)
            val error = mdFails("legacy file conflict") { ModelStoragePolicy.initialize(files) }
            check(error.message!!.contains("不是普通目录"), "clear error: ${error.message}")
            check(!root.exists(), "must not report models root as published")
            check(File(files, "asr-m2").isFile, "bad legacy entry preserved")
            check(mdRead(File(files, "mt-plamo/model.gguf")).contentEquals(plamo), "unmoved plamo preserved")
            expect(
                ModelPresence.ABSENT,
                ModelInstalledPolicy.presence(ModelStoragePolicy.dir(files, ModelKind.ASR), ModelCatalog.asr),
                "not reported installed"
            )
            // 修复旧条目后重试，已经移动到暂存或仍未移动的目录都要归位到同根。
            check(File(files, "asr-m2").delete(), "test removes bad legacy file")
            val asr = "fixed-asr".toByteArray()
            mdWrite(File(files, "asr-m2/encoder.onnx"), asr)
            expect(true, ModelStoragePolicy.initialize(files), "retry succeeds")
            check(mdRead(File(root, "asr-m2/encoder.onnx")).contentEquals(asr), "fixed asr moved")
            check(mdRead(File(root, "mt-plamo/model.gguf")).contentEquals(plamo), "plamo finally moved")
            check(!File(files, "mt-plamo").exists(), "legacy plamo gone after retry")
            check(!File(files, ModelStoragePolicy.MIGRATION_STAGE).exists(), "stage published")
        }
    }

    test("install raw: 暂存校验后原子发布，已安装时不打开来源也不覆盖") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val data = ByteArray(3000) { (it % 251).toByte() }
            val spec = mdRawSpec(data)
            val target = ModelStoragePolicy.dir(files, spec.kind)
            val opened = AtomicInteger()
            val installed = ModelInstaller.install(target, spec) {
                opened.incrementAndGet()
                ByteArrayInputStream(data)
            }
            expect(target, installed, "installed dir")
            expect(1, opened.get(), "source opened once")
            check(mdRead(File(target, "model.gguf")).contentEquals(data), "content")
            expect(ModelPresence.READY, ModelInstalledPolicy.presence(target, spec), "ready structure")
            check(ModelInstalledPolicy.verify(target, spec), "full verify")
            check(mdStages(files).isEmpty(), "no stage residue after success")
            mdFails("existing target") {
                ModelInstaller.install(target, spec) {
                    opened.incrementAndGet()
                    throw AssertionError("existing target must be rejected before opening source")
                }
            }
            expect(1, opened.get(), "source not opened for existing target")
            check(mdRead(File(target, "model.gguf")).contentEquals(data), "existing install unchanged")
        }
    }

    test("install raw: 已存在的空目录可被原子替换；不存在根拒绝安装") {
        mdWithTemp { files ->
            val data = "raw-data".toByteArray()
            val spec = mdRawSpec(data)
            mdFails("missing root") { ModelInstaller.install(ModelStoragePolicy.dir(files, spec.kind), spec) { ByteArrayInputStream(data) } }
            check(!ModelStoragePolicy.root(files).exists(), "failed install does not create root")
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val target = ModelStoragePolicy.dir(files, spec.kind)
            Files.createDirectory(target.toPath())
            ModelInstaller.install(target, spec) { ByteArrayInputStream(data) }
            check(mdRead(File(target, "model.gguf")).contentEquals(data), "empty dir replaced with model")
            check(mdStages(files).isEmpty(), "no stage residue")
        }
    }

    test("install raw: 截断、超长、哈希错误均不发布并清暂存") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val data = ByteArray(2048) { (it % 239 + 1).toByte() }
            val spec = mdRawSpec(data)
            val target = ModelStoragePolicy.dir(files, spec.kind)
            mdFails("short raw") { ModelInstaller.install(target, spec) { ByteArrayInputStream(data.copyOf(data.size - 1)) } }
            check(!target.exists() && mdStages(files).isEmpty(), "short: no target/stage")
            mdFails("oversized raw") { ModelInstaller.install(target, spec) { ByteArrayInputStream(data + byteArrayOf(0)) } }
            check(!target.exists() && mdStages(files).isEmpty(), "oversized: no target/stage")
            val badSha = "0".repeat(64)
            val badSpec = spec.copy(sha256 = badSha, members = listOf(spec.members.single().copy(sha256 = badSha)))
            mdFails("wrong raw hash") { ModelInstaller.install(target, badSpec) { ByteArrayInputStream(data) } }
            check(!target.exists() && mdStages(files).isEmpty(), "hash: no target/stage")
            mdFails("empty raw") { ModelInstaller.install(target, spec) { ByteArrayInputStream(ByteArray(0)) } }
            check(!target.exists() && mdStages(files).isEmpty(), "empty: no target/stage")
        }
    }

    test("install zip: 严格顺序、存储方式、成员长度和成员哈希，发布后完整校验通过") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val entries = listOf(
                "model.int8.onnx" to ByteArray(1500) { (it % 233).toByte() },
                "tokens.txt" to "a\nb\nc\n".toByteArray()
            )
            val zip = mdZip(entries)
            val spec = mdZipSpec(zip, entries)
            val target = ModelStoragePolicy.dir(files, spec.kind)
            val installed = ModelInstaller.install(target, spec) { ByteArrayInputStream(zip) }
            expect(target, installed, "zip installed dir")
            expect(setOf("model.int8.onnx", "tokens.txt"), mdEntries(target), "members written")
            check(mdRead(File(target, entries[0].first)).contentEquals(entries[0].second), "onnx bytes")
            check(mdRead(File(target, entries[1].first)).contentEquals(entries[1].second), "tokens bytes")
            expect(ModelPresence.READY, ModelInstalledPolicy.presence(target, spec), "ready")
            check(ModelInstalledPolicy.verify(target, spec), "verify installed zip model")
            check(mdStages(files).isEmpty(), "no stage residue after zip success")
            mdFails("zip existing target") {
                ModelInstaller.install(target, spec) { throw AssertionError("existing zip target must not open source") }
            }
            check(mdRead(File(target, entries[0].first)).contentEquals(entries[0].second), "zip target unchanged")
        }
    }

    test("install zip: 错序、缺成员、额外成员、目录项与重压缩包都拒绝") {
        val entries = listOf(
            "model.int8.onnx" to ByteArray(1300) { (it % 197 + 3).toByte() },
            "tokens.txt" to "tokens".toByteArray()
        )
        val good = mdZip(entries)
        val goodSpec = mdZipSpec(good, entries)

        mdExpectInstallRejected("wrong order", goodSpec.copy(members = goodSpec.members.reversed())) {
            ByteArrayInputStream(good)
        }
        val deflated = mdZip(entries, method = ZipEntry.DEFLATED)
        mdExpectInstallRejected("deflated", mdZipSpec(deflated, entries)) { ByteArrayInputStream(deflated) }
        val extraBytes = "extra".toByteArray()
        val extraZip = mdZip(entries + ("extra.txt" to extraBytes))
        val extraRawSpec = goodSpec.copy(bytes = extraZip.size.toLong(), sha256 = mdHex(extraZip))
        mdExpectInstallRejected("extra member", extraRawSpec) { ByteArrayInputStream(extraZip) }
        val extraDirZip = mdZip(entries + listOf("extra/" to ByteArray(0)))
        val extraDirRawSpec = goodSpec.copy(bytes = extraDirZip.size.toLong(), sha256 = mdHex(extraDirZip))
        mdExpectInstallRejected("extra directory entry", extraDirRawSpec) { ByteArrayInputStream(extraDirZip) }
        val missingSpec = goodSpec.copy(members = goodSpec.members + ModelMember("missing.txt", 1, mdHex(byteArrayOf(1))))
        mdExpectInstallRejected("missing member", missingSpec) { ByteArrayInputStream(good) }
        val traversal = mdZip(entries + listOf("../evil" to ByteArray(0)))
        val traversalRawSpec = goodSpec.copy(bytes = traversal.size.toLong(), sha256 = mdHex(traversal))
        mdExpectInstallRejected("path traversal extra", traversalRawSpec) { ByteArrayInputStream(traversal) }
        val dirEntries = listOf("sub/" to ByteArray(0)) + entries
        val dirZip = mdZip(dirEntries)
        mdExpectInstallRejected("directory member", mdZipSpec(dirZip, dirEntries)) { ByteArrayInputStream(dirZip) }
        // 规格本身带成员名字典序之外，成员校验先拒绝。
        val badNames = goodSpec.copy(members = goodSpec.members.map { it.copy(name = "../x") })
        mdExpectInstallRejected("unsafe spec name", badNames) { ByteArrayInputStream(good) }
    }

    test("install zip: 成员哈希、原始包哈希、大小、截断、追加、注释与附加字段") {
        val entries = listOf(
            "model.int8.onnx" to ByteArray(1000) { (it % 223).toByte() },
            "tokens.txt" to "t".toByteArray()
        )
        val good = mdZip(entries)
        val goodSpec = mdZipSpec(good, entries)

        val badMemberHash = goodSpec.copy(members = goodSpec.members.mapIndexed { i, m ->
            if (i == 0) m.copy(sha256 = "0".repeat(64)) else m
        })
        mdExpectInstallRejected("member hash", badMemberHash) { ByteArrayInputStream(good) }

        mdExpectInstallRejected("raw hash", goodSpec.copy(sha256 = "1".repeat(64))) { ByteArrayInputStream(good) }

        val shortZip = good.copyOf(good.size - 7)
        mdExpectInstallRejected("truncated zip", goodSpec) { ByteArrayInputStream(shortZip) }

        val appended = good + "appended".toByteArray()
        mdExpectInstallRejected("appended raw", goodSpec) { ByteArrayInputStream(appended) }

        val truncatedSpec = goodSpec.copy(bytes = (good.size + 5).toLong())
        mdExpectInstallRejected("spec larger than body", truncatedSpec) { ByteArrayInputStream(good) }

        val commented = mdZip(entries, comment = "unofficial comment")
        mdExpectInstallRejected("archive comment changes raw hash", goodSpec) { ByteArrayInputStream(commented) }

        val prefix = "prefix".toByteArray() + good
        val prefixSpec = goodSpec.copy(bytes = prefix.size.toLong(), sha256 = mdHex(prefix))
        mdExpectInstallRejected("raw prefix", prefixSpec) { ByteArrayInputStream(prefix) }
    }

    test("installed: 结构检查、完整哈希、半成品与只删除本模型的成员安全") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val data = ByteArray(1500) { (it % 241 + 2).toByte() }
            val spec = mdRawSpec(data)
            val target = ModelStoragePolicy.dir(files, spec.kind)
            ModelInstaller.install(target, spec) { ByteArrayInputStream(data) }
            expect(ModelPresence.READY, ModelInstalledPolicy.presence(target, spec), "ready")
            check(ModelInstalledPolicy.verify(target, spec), "verify ok")

            // 同长度的比特损坏：结构仍是 READY（首页快速检查），完整校验必须失败。
            val corrupt = data.copyOf()
            corrupt[0] = (corrupt[0].toInt() xor 0xff).toByte()
            mdWrite(File(target, "model.gguf"), corrupt)
            expect(ModelPresence.READY, ModelInstalledPolicy.presence(target, spec), "same-size corruption is still structurally ready")
            check(!ModelInstalledPolicy.verify(target, spec), "corruption detected by full verify")

            // 未知文件：不 READY，完整校验失败，移除拒绝且一个文件都不删。
            mdWrite(File(target, "model.gguf"), data)
            mdWrite(File(target, "unknown.bin"), byteArrayOf(1))
            expect(ModelPresence.INCOMPLETE, ModelInstalledPolicy.presence(target, spec), "unknown file incomplete")
            check(!ModelInstalledPolicy.verify(target, spec), "unknown file fails verify")
            mdFails("remove unknown entry") { ModelInstaller.remove(files, spec) }
            check(File(target, "model.gguf").exists() && File(target, "unknown.bin").exists(), "unknown entry remove preserves all")

            // 只含允许成员的截断半成品可被用户移除。
            check(File(target, "unknown.bin").delete(), "remove test unknown only")
            mdWrite(File(target, "model.gguf"), data.copyOf(data.size - 1))
            expect(ModelPresence.INCOMPLETE, ModelInstalledPolicy.presence(target, spec), "truncated incomplete")
            check(!ModelInstalledPolicy.verify(target, spec), "truncated fails verify")
            expect(true, ModelInstaller.remove(files, spec), "remove partial")
            expect(false, target.exists(), "model dir removed")
            expect(ModelPresence.ABSENT, ModelInstalledPolicy.presence(target, spec), "absent after remove")
            expect(false, ModelInstaller.remove(files, spec), "second remove no-op false")

            // 空目录按 ABSENT 处理，不当作已安装。
            Files.createDirectory(target.toPath())
            expect(ModelPresence.ABSENT, ModelInstalledPolicy.presence(target, spec), "empty dir absent")
            check(!ModelInstalledPolicy.verify(target, spec), "empty dir not verified")
        }
    }

    test("installed: 移除只影响指定模型目录") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val data = "same-bytes-different-models".toByteArray()
            val plamo = mdRawSpec(data, kind = ModelKind.PLAMO)
            val sense = mdRawSpec(data, kind = ModelKind.SENSE_VOICE)
            val dirs = listOf(
                ModelStoragePolicy.dir(files, plamo.kind),
                ModelStoragePolicy.dir(files, sense.kind)
            )
            for ((i, spec) in listOf(plamo, sense).withIndex()) {
                ModelInstaller.install(ModelStoragePolicy.dir(files, spec.kind), spec) { ByteArrayInputStream(data) }
            }
            check(ModelInstalledPolicy.verify(ModelStoragePolicy.dir(files, plamo.kind), plamo), "plamo installed")
            check(ModelInstalledPolicy.verify(ModelStoragePolicy.dir(files, sense.kind), sense), "sense installed")
            check(ModelInstaller.remove(files, plamo), "remove plamo")
            check(!ModelStoragePolicy.dir(files, plamo.kind).exists(), "plamo dir gone")
            check(ModelInstalledPolicy.verify(ModelStoragePolicy.dir(files, sense.kind), sense), "sense untouched by plamo remove")
            check(mdStages(files).isEmpty(), "no stage residue")
            // 引用 dirs 仅用于确认两个不同目录。
            check(dirs[0] != dirs[1], "distinct model dirs")
        }
    }

    test("redirect: 仅 HTTPS、官方精确主机/子域、默认端口与无用户信息") {
        val asr = ModelCatalog.asr
        val plamo = ModelCatalog.plamo
        expect(URI(asr.url), RedirectPolicy.initialUri(asr), "asr initial")
        expect(URI(plamo.url), RedirectPolicy.initialUri(plamo), "plamo initial")
        val githubAsset = "https://release-assets.githubusercontent.com/github-production-release-asset/123?sig=a%2Bb"
        expect(
            URI(githubAsset), RedirectPolicy.resolve(URI(asr.url), githubAsset, asr), "measured github asset redirect"
        )
        val cdn = "https://cdn-lfs-cn-1.modelscope.cn/models/a.gguf?x=1"
        expect(URI(cdn), RedirectPolicy.resolve(URI(plamo.url), cdn, plamo), "measured modelscope CDN redirect")
        expect(
            URI("https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/next.zip"),
            RedirectPolicy.resolve(URI(asr.url), "next.zip", asr), "relative Location same official host"
        )
        expect(
            URI("https://release-assets.githubusercontent.com/x"),
            RedirectPolicy.resolve(URI(asr.url), "//release-assets.githubusercontent.com/x", asr), "scheme-relative stays HTTPS"
        )
        expect(
            URI("https://www.modelscope.cn/api/x"),
            RedirectPolicy.resolve(URI(plamo.url), "https://www.modelscope.cn/api/x", plamo), "modelscope subdomain"
        )

        val rejectedGithub = listOf(
            "http://release-assets.githubusercontent.com/x",
            "https://github.com.evil.example/x",
            "https://evilgithub.com/x",
            "https://release-assets.githubusercontent.com.evil.example/x",
            "https://objects.githubusercontent.com/x",
            "https://github.com:8443/x",
            "https://user:pass@github.com/x",
            "https://github.com@evil.example/x",
            "https://evil.example/x",
            "//evil.example/x",
            "data:text/plain,x",
            "file:///etc/passwd",
            "https://github.com./x",
            "https://github.com/x#frag",
            "https://cdn-lfs-cn-1.modelscope.cn/x",
            "https://[::1]/x"
        )
        for (location in rejectedGithub) {
            mdFails("github reject $location") { RedirectPolicy.resolve(URI(asr.url), location, asr) }
        }
        val rejectedModelscope = listOf(
            "http://modelscope.cn/x",
            "https://modelscope.cn.evil.example/x",
            "https://evilmodelscope.cn/x",
            "https://modelscope.cn:444/x",
            "https://cdn-lfs-cn-1.modelscope.cn@evil.example/x",
            "https://github.com/x",
            "https://cdn-lfs-cn-1.modelscope.cn:443.evil.example/x"
        )
        for (location in rejectedModelscope) {
            mdFails("modelscope reject $location") { RedirectPolicy.resolve(URI(plamo.url), location, plamo) }
        }
        mdFails("missing Location") { RedirectPolicy.resolve(URI(asr.url), null, asr) }
        mdFails("blank Location") { RedirectPolicy.resolve(URI(asr.url), "   ", asr) }
        mdFails("malformed Location") { RedirectPolicy.resolve(URI(asr.url), "https://exa mple.com/", asr) }
        mdFails("initial http") { RedirectPolicy.initialUri(asr.copy(url = "http://github.com/x")) }
        mdFails("initial other host") { RedirectPolicy.initialUri(asr.copy(url = "https://evil.example/x")) }
        mdFails("initial userinfo") { RedirectPolicy.initialUri(asr.copy(url = "https://user@github.com/x")) }
        mdFails("initial wrong port") { RedirectPolicy.initialUri(asr.copy(url = "https://github.com:8443/x")) }
    }

    test("download policy: 重定向链、Content-Length、进度与关闭释放均受控") {
        val data = ByteArray(4096) { (it % 211).toByte() }
        val spec = mdRawSpec(data)
        val redirect = MdFakeConnection(302, mapOf("Location" to "https://release-assets.githubusercontent.com/asset?sig=ok"))
        val body = MdFakeConnection(200, mapOf("content-length" to data.size.toString()), data)
        val factory = MdFakeFactory(listOf(redirect, body))
        val progress = mutableListOf<Long>()
        var now = 0L
        val stream = DownloadPolicy.open(spec, factory, clock = { now }, onProgress = { progress += it })
        expect(MD_GITHUB_TEST_URL, factory.urls[0], "initial url")
        expect("https://release-assets.githubusercontent.com/asset?sig=ok", factory.urls[1], "redirect url")
        val got = stream.readBytes()
        stream.close()
        check(got.contentEquals(data), "stream bytes equal")
        expect(data.size.toLong(), progress.last(), "final cumulative progress")
        check(progress.zipWithNext().all { (a, b) -> a <= b }, "progress monotonic")
        check(factory.opened.all { it.disconnected }, "all connections disconnected")
        expect(0, redirect.readCalls, "redirect body not read")
        check(body.readCalls > 0, "final body was read")

        // 没有 Content-Length 时仍可由安装器限长并按 SHA-256 校验（这里流本身能读完）。
        val chunked = MdFakeConnection(200, emptyMap(), data)
        val chunkedFactory = MdFakeFactory(listOf(chunked))
        val chunkedStream = DownloadPolicy.open(spec, chunkedFactory)
        check(chunkedStream.readBytes().contentEquals(data), "missing Content-Length accepted by length-independent stream")
        chunkedStream.close()
        check(chunked.disconnected, "chunked connection disconnected")
    }

    test("download policy: 状态码、尺寸不符、拒绝的重定向与次数上限不重试") {
        val data = ByteArray(1024) { (it % 199).toByte() }
        val spec = mdRawSpec(data)
        val offline = MdFakeConnection(404, emptyMap(), data)
        val offlineFactory = MdFakeFactory(listOf(offline))
        val error = mdFails("HTTP 404") { DownloadPolicy.open(spec, offlineFactory) }
        check(error.message!!.contains("404"), "HTTP code in message: ${error.message}")
        expect(1, offlineFactory.opened.size, "no automatic retry")
        check(offline.disconnected && offline.readCalls == 0, "error disconnected without body read")

        val wrongSize = MdFakeConnection(200, mapOf("Content-Length" to (data.size + 1).toString()), data)
        val wrongFactory = MdFakeFactory(listOf(wrongSize))
        mdFails("wrong Content-Length") { DownloadPolicy.open(spec, wrongFactory) }
        check(wrongSize.disconnected && wrongSize.readCalls == 0, "size mismatch rejected before body read")
        val invalidLength = MdFakeConnection(200, mapOf("Content-Length" to "not-a-number"), data)
        mdFails("invalid Content-Length") { DownloadPolicy.open(spec, MdFakeFactory(listOf(invalidLength))) }
        check(invalidLength.disconnected, "invalid length disconnected")

        val badRedirect = MdFakeConnection(302, mapOf("Location" to "https://evil.example/steal"))
        val badFactory = MdFakeFactory(listOf(badRedirect, MdFakeConnection(200, emptyMap(), data)))
        val redirectError = mdFails("reject redirect host") { DownloadPolicy.open(spec, badFactory) }
        check(redirectError.message!!.contains("未允许"), "redirect rejection message")
        expect(1, badFactory.opened.size, "must not open rejected redirect")
        check(badRedirect.disconnected, "rejected redirect disconnected")

        val responses = (1..DownloadPolicy.MAX_REDIRECTS + 2).map {
            MdFakeConnection(302, mapOf("Location" to "https://github.com/next"))
        }
        val loopFactory = MdFakeFactory(responses)
        val loopError = mdFails("redirect limit") { DownloadPolicy.open(spec, loopFactory) }
        check(loopError.message!!.contains("次数过多"), "redirect limit message")
        expect(DownloadPolicy.MAX_REDIRECTS + 1, loopFactory.opened.size, "open count capped")
        check(loopFactory.opened.all { it.disconnected }, "all redirect connections closed")
        check(loopFactory.opened.all { it.readCalls == 0 }, "redirect bodies never read")

        val offlineCalls = AtomicInteger()
        val offlineFactory2 = DownloadConnectionFactory { _, _, _ ->
            offlineCalls.incrementAndGet()
            throw IOException("offline")
        }
        val offlineError = mdFails("offline") { DownloadPolicy.open(spec, offlineFactory2) }
        check(offlineError.message!!.contains("无法连接"), "offline user message")
        expect(1, offlineCalls.get(), "offline attempt is not retried automatically")
    }

    test("download policy: 总时限在重定向与正文读取阶段都生效") {
        val data = ByteArray(2048) { it.toByte() }
        val spec = mdRawSpec(data)
        var now = 0L
        val first = MdFakeConnection(302, mapOf("Location" to "https://github.com/next"))
        val opened = mutableListOf<MdFakeConnection>()
        val factory = DownloadConnectionFactory { _, _, _ ->
            opened += first
            now = 101L
            first
        }
        val redirectTimeout = mdFails("redirect timeout") {
            DownloadPolicy.open(spec, factory, clock = { now }, totalTimeoutNanos = 100L)
        }
        check(redirectTimeout.message!!.contains("超时"), "timeout message")
        check(first.disconnected && opened.size == 1, "timed out before opening next")

        var readNow = 0L
        val body = MdFakeConnection(200, mapOf("Content-Length" to data.size.toString()), data)
        val stream = DownloadPolicy.open(spec, MdFakeFactory(listOf(body)), clock = { readNow }, totalTimeoutNanos = 100L)
        readNow = 101L
        val readError = mdFails("body timeout") { stream.readBytes() }
        check(readError.message!!.contains("超时"), "body timeout message")
        try { stream.close() } catch (_: IOException) {}
        check(body.disconnected, "timed-out body connection disconnected")
    }

    test("download install: 假 HTTP 成功流与安装器串接，失败不发布且清暂存") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val data = ByteArray(7000) { (it % 251 + 4).toByte() }
            val spec = mdRawSpec(data)
            val connection = MdFakeConnection(200, mapOf("Content-Length" to data.size.toString()), data)
            val factory = MdFakeFactory(listOf(connection))
            val progress = mutableListOf<Long>()
            val target = ModelStoragePolicy.dir(files, spec.kind)
            ModelInstaller.install(target, spec) {
                DownloadPolicy.open(spec, factory, onProgress = { progress += it })
            }
            check(mdRead(File(target, "model.gguf")).contentEquals(data), "downloaded raw installed")
            check(ModelInstalledPolicy.verify(target, spec), "downloaded raw verifies")
            expect(data.size.toLong(), progress.last(), "download progress reaches exact size")
            check(connection.disconnected, "download connection closed after install")
            check(mdStages(files).isEmpty(), "no stage residue after download install")

            // 下一模型：HTTP 成功但正文损坏，安装器不得发布，连接与暂存都要释放。
            val other = ByteArray(5000) { (it % 233 + 1).toByte() }
            val otherSpec = mdRawSpec(other, kind = ModelKind.SENSE_VOICE, name = "model.int8.onnx")
            val corrupt = other.copyOf().also { it[10] = (it[10].toInt() xor 0xff).toByte() }
            val badConn = MdFakeConnection(200, mapOf("Content-Length" to corrupt.size.toString()), corrupt)
            val badFactory = MdFakeFactory(listOf(badConn))
            val otherTarget = ModelStoragePolicy.dir(files, otherSpec.kind)
            mdFails("corrupt HTTP body") {
                ModelInstaller.install(otherTarget, otherSpec) {
                    DownloadPolicy.open(otherSpec, badFactory, onProgress = {})
                }
            }
            check(!otherTarget.exists(), "corrupt body not published")
            check(mdStages(files).isEmpty(), "stage cleaned after corrupt body")
            check(badConn.disconnected, "connection closed after corrupt body")
            check(ModelInstalledPolicy.verify(target, spec), "earlier plamo model untouched by failed sense download")

            // HTTP 404 经安装器进入时也不创建目标或残留暂存。
            val missing = mdRawSpec("missing".toByteArray(), kind = ModelKind.ASR, name = "model.gguf")
            val notFound = MdFakeConnection(404)
            val missingFactory = MdFakeFactory(listOf(notFound))
            val missingTarget = ModelStoragePolicy.dir(files, missing.kind)
            mdFails("HTTP failure through installer") {
                ModelInstaller.install(missingTarget, missing) { DownloadPolicy.open(missing, missingFactory) }
            }
            check(!missingTarget.exists() && mdStages(files).isEmpty(), "HTTP failure leaves no target/stage")
            check(notFound.disconnected, "HTTP failure disconnects")
        }
    }

    test("download install: 假 HTTP ZIP 走同一严格成员与原始哈希校验") {
        mdWithTemp { files ->
            expect(false, ModelStoragePolicy.initialize(files), "init")
            val entries = listOf(
                "model.int8.onnx" to ByteArray(2600) { (it % 223).toByte() },
                "tokens.txt" to "w1\nw2\n".toByteArray()
            )
            val zip = mdZip(entries)
            val spec = mdZipSpec(zip, entries)
            val conn = MdFakeConnection(200, mapOf("Content-Length" to zip.size.toString()), zip)
            val factory = MdFakeFactory(listOf(conn))
            val target = ModelStoragePolicy.dir(files, spec.kind)
            val progress = mutableListOf<Long>()
            ModelInstaller.install(target, spec) {
                DownloadPolicy.open(spec, factory, onProgress = { progress += it })
            }
            check(mdRead(File(target, entries[0].first)).contentEquals(entries[0].second), "downloaded zip member 0")
            check(mdRead(File(target, entries[1].first)).contentEquals(entries[1].second), "downloaded zip member 1")
            check(ModelInstalledPolicy.verify(target, spec), "downloaded zip verifies")
            expect(zip.size.toLong(), progress.last(), "zip raw progress reaches exact size")
            check(conn.disconnected, "zip connection disconnected")
            check(mdStages(files).isEmpty(), "no stage residue after zip download")
        }
    }

    test("concurrency: 并发初始化幂等，同目标并发安装只有一个发布者") {
        mdWithTemp { files ->
            val start = CountDownLatch(1)
            val done = CountDownLatch(6)
            val migrated = AtomicInteger()
            val unexpected = AtomicInteger()
            repeat(6) {
                Thread({
                    try {
                        start.await()
                        if (ModelStoragePolicy.initialize(files)) migrated.incrementAndGet()
                    } catch (_: Throwable) {
                        unexpected.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }, "md-init-$it").start()
            }
            start.countDown()
            check(done.await(15, TimeUnit.SECONDS), "init threads completed")
            expect(0, unexpected.get(), "no concurrent init errors")
            expect(0, migrated.get(), "only fresh creation once; all callers see no migration")
            val root = ModelStoragePolicy.root(files)
            check(root.isDirectory && mdEntries(root).isEmpty(), "single empty models root")

            val data = ByteArray(96 * 1024) { (it % 251).toByte() }
            val spec = mdRawSpec(data)
            val target = ModelStoragePolicy.dir(files, spec.kind)
            val startInstall = CountDownLatch(1)
            val doneInstall = CountDownLatch(2)
            val opened = AtomicInteger()
            val success = AtomicInteger()
            val policyFailures = AtomicInteger()
            val failures = AtomicInteger()
            repeat(2) {
                Thread({
                    try {
                        startInstall.await()
                        ModelInstaller.install(target, spec) {
                            opened.incrementAndGet()
                            ByteArrayInputStream(data)
                        }
                        success.incrementAndGet()
                    } catch (_: ModelPolicyException) {
                        policyFailures.incrementAndGet()
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        doneInstall.countDown()
                    }
                }, "md-install-$it").start()
            }
            startInstall.countDown()
            check(doneInstall.await(20, TimeUnit.SECONDS), "install threads completed")
            expect(0, failures.get(), "no unexpected install errors")
            expect(1, success.get(), "exactly one publisher")
            expect(1, policyFailures.get(), "the other sees target exists")
            expect(1, opened.get(), "only winning publisher opens source")
            check(mdRead(File(target, "model.gguf")).contentEquals(data), "winner file intact")
            check(ModelInstalledPolicy.verify(target, spec), "winner verifies")
            check(mdStages(files).isEmpty(), "no stage residue after concurrent installs")
        }
    }

    // 可选真实模型入口：仅当显式传入以下任一 JVM 参数时才读取对应本地官方原件，默认不依赖任何机器路径或网络。
    // -Dsubtitlelite.models.e2e.m2=<v1.0.0 SubtitleLite-M2-models.zip>；
    // -Dsubtitlelite.models.e2e.sense=<v1.0.0 SubtitleLite-SenseVoiceSmall-int8.zip>；
    // -Dsubtitlelite.models.e2e.plamo=<固定 PLaMo Q4_K_M GGUF>。
    val realM2 = System.getProperty("subtitlelite.models.e2e.m2")
    val realSense = System.getProperty("subtitlelite.models.e2e.sense")
    val realPlamo = System.getProperty("subtitlelite.models.e2e.plamo")
    if (realM2 != null || realSense != null || realPlamo != null) {
        test("optional real-model e2e: 本地官方原件走同一安装与完整复核") {
            mdRealModelE2E(ModelCatalog.asr, realM2)
            mdRealModelE2E(ModelCatalog.senseVoice, realSense)
            mdRealModelE2E(ModelCatalog.plamo, realPlamo)
        }
    }
    finishTests("model-download-tests")
}

private fun mdRealModelE2E(spec: ModelSpec, path: String?) {
    if (path == null) return
    val source = File(path)
    check(source.isFile) { "optional real-model e2e: ${spec.kind} file is missing: $path" }
    mdWithTemp { files ->
        check(!ModelStoragePolicy.initialize(files)) { "optional real-model e2e: fresh initialize" }
        val target = ModelStoragePolicy.dir(files, spec.kind)
        ModelInstaller.install(target, spec) { source.inputStream().buffered(128 * 1024) }
        expect(spec.members.map { it.name }.toSet(), mdEntries(target), "${spec.kind} installed member set")
        expect(ModelPresence.READY, ModelInstalledPolicy.presence(target, spec), "${spec.kind} ready after real install")
        check(ModelInstalledPolicy.verify(target, spec), "${spec.kind} full installed verification")
        check(mdStages(files).isEmpty(), "${spec.kind} no stage residue after real install")
    }
}
