package com.harness.subtitlelite

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock

/**
 * 模型来源、下载与文件策略的纯 JVM 部分（不含 Android 类型，可由离线 JVM 测试直接编译）。
 * 所有会展示给用户的失败都使用 ModelPolicyException；调用方负责在模型操作期间持有全局互斥标志。
 */
class ModelPolicyException(message: String, cause: Throwable? = null) : IOException(message, cause)

enum class ModelKind(val dirName: String, val title: String) {
    ASR("asr-m2", "中英流式识别 · M2"),
    PLAMO("mt-plamo", "PLaMo 端侧翻译"),
    SENSE_VOICE("final-sense", "SenseVoice 句末精修")
}

data class ModelMember(val name: String, val size: Long, val sha256: String)

/** 官方主机规则；使用 exact 主机或点号边界的子域匹配，而不是字符串 contains/endsWith。 */
data class HostRule(val host: String, val includeSubdomains: Boolean = false) {
    fun permits(candidate: String): Boolean {
        val normalized = candidate.lowercase(Locale.ROOT)
        if (normalized == host) return true
        return includeSubdomains && normalized.endsWith(".$host")
    }
}

/**
 * 一个固定模型的不可变规格。URL、原始包长度与 SHA-256、成员清单均写死；不读取服务器建议值来放宽校验。
 * [zipped] 为 true 时先校验整个原始 ZIP 再安装其中成员；否则只安装单个原始文件成员。
 */
data class ModelSpec(
    val kind: ModelKind,
    val url: String,
    val bytes: Long,
    val sha256: String,
    val zipped: Boolean,
    val members: List<ModelMember>,
    val allowedHosts: List<HostRule>,
    val sourceNote: String,
    val licenseNote: String
)

object ModelCatalog {
    private const val RELEASE_V100 =
        "https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/"
    private const val MODELSCOPE_PLAMO =
        "https://modelscope.cn/api/v1/models/pfnet/plamo-3-translate-0.8b-GGUF/repo" +
            "?Revision=master&FilePath=plamo-3-translate-0.8b-Q4_K_M.gguf"

    // HEAD 实测两包各跳一次到 release-assets.githubusercontent.com；只放行起始站和该精确资产主机。
    private val githubHosts = listOf(
        HostRule("github.com"),
        HostRule("release-assets.githubusercontent.com")
    )

    // 实测跳转到 cdn-lfs-cn-1.modelscope.cn；按 _Scripts/Get-M2Models.py 规则只允许 modelscope.cn 及子域。
    private val modelscopeHosts = listOf(HostRule("modelscope.cn", includeSubdomains = true))

    val asr = ModelSpec(
        kind = ModelKind.ASR,
        url = RELEASE_V100 + "SubtitleLite-M2-models.zip",
        bytes = 200_078_837L,
        sha256 = "c31aa50088252d93430412fa403e7e66bdc1bc83fdad11f38ffb4b2fdb287d8a",
        zipped = true,
        members = listOf(
            ModelMember("encoder.onnx", 181_895_032L, "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
            ModelMember("decoder.onnx", 13_091_040L, "1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa"),
            ModelMember("joiner.onnx", 3_228_404L, "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
            ModelMember("tokens.txt", 56_317L, "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3"),
            ModelMember("silero_vad.onnx", 1_807_522L, "a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28")
        ),
        allowedHosts = githubHosts,
        sourceNote = "来源：SubtitleLite v1.0.0 Release 原始 ZIP（SubtitleLite-M2-models.zip）",
        licenseNote = "许可：Zipformer 中英流式识别 Apache-2.0，Silero VAD MIT；详见 M2Models.md / THIRD_PARTY_NOTICES.md。"
    )

    val plamo = ModelSpec(
        kind = ModelKind.PLAMO,
        url = MODELSCOPE_PLAMO,
        bytes = 573_126_848L,
        sha256 = "70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6",
        zipped = false,
        members = listOf(
            ModelMember("model.gguf", 573_126_848L, "70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6")
        ),
        allowedHosts = modelscopeHosts,
        sourceNote = "来源：ModelScope pfnet/plamo-3-translate-0.8b-GGUF（Q4_K_M）",
        licenseNote = "Built with PLaMo. PLaMo 3 Translate © Preferred Networks；PLaMo Community License：个人、学术等非商业用途免费，商业用途或对外分发前请核对许可（PLAMOModel.md）。"
    )

    val senseVoice = ModelSpec(
        kind = ModelKind.SENSE_VOICE,
        url = RELEASE_V100 + "SubtitleLite-SenseVoiceSmall-int8.zip",
        bytes = 239_549_959L,
        sha256 = "e6605169e11caf162b391bf14ef368b961bb11a1ea6d3a8d49224e8b344239e7",
        zipped = true,
        members = listOf(
            ModelMember("model.int8.onnx", 239_233_841L, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
            ModelMember("tokens.txt", 315_894L, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc")
        ),
        allowedHosts = githubHosts,
        sourceNote = "来源：SubtitleLite v1.0.0 Release 原始 ZIP（SubtitleLite-SenseVoiceSmall-int8.zip）",
        licenseNote = "许可注意：SenseVoiceSmall（FunAudioLLM / Alibaba，ONNX 转换 csukuangfj）的许可标注不一致：镜像称 Apache-2.0，原模型卡指向 FunASR 模型开源协议 1.1。商用、上架或公开分发前请核对权利方条款（FinalModel.md）。"
    )

    val all: List<ModelSpec> = listOf(asr, plamo, senseVoice)

    fun spec(kind: ModelKind): ModelSpec = when (kind) {
        ModelKind.ASR -> asr
        ModelKind.PLAMO -> plamo
        ModelKind.SENSE_VOICE -> senseVoice
    }
}

/** 展示进度与大小用的纯格式函数，避免 UI 线程和后台线程各算一套。 */
object ModelFormat {
    private const val MIB = 1024.0 * 1024.0

    fun mib(bytes: Long): String = String.format(Locale.ROOT, "%.1f MiB", bytes / MIB)

    fun sizeLabel(spec: ModelSpec): String =
        String.format(Locale.ROOT, "%s（%,d 字节）", mib(spec.bytes), spec.bytes)

    fun progress(kind: ModelKind, bytes: Long, total: Long): String {
        if (total <= 0L) return "正在下载${kind.title}…"
        val clamped = bytes.coerceIn(0L, total)
        val percent = (clamped * 100L / total).coerceIn(0L, 100L)
        if (clamped >= total) return "下载完成，正在校验并安装${kind.title}…"
        return "正在下载并校验${kind.title}：${mib(clamped)} / ${mib(total)}（$percent%）"
    }
}

/**
 * 模型私有目录布局与旧版迁移。
 *
 * 新布局仅首次创建 `filesDir/models` 根目录；三个模型目录由成功安装原子发布，绝不预建空占位。
 * 旧版 rc1 目录直接位于 filesDir 下，而 Rust 以传入 asr-m2 的父目录定位 mt-plamo/final-sense，
 * 新建/空根：旧目录逐个同盘原子改名到固定暂存目录，再整目录原子改名发布成 `models`；中途失败时
 * models 不存在（不会报告已安装），暂存与尚未搬走的旧目录都保留，下一次调用继续。
 * 已有内容的新根（例如回退旧版又写入模型）：先全量检查同名冲突，再把不冲突的旧目录逐个同盘原子
 * 改名进新根，已有目标一律不覆盖。移动中途失败会抛错，所有调用方必须先收到成功才可使用任何模型。
 */
object ModelStoragePolicy {
    const val ROOT_NAME = "models"
    const val MIGRATION_STAGE = ".models-migrate"
    val NAMES: List<String> = ModelKind.values().map { it.dirName }

    private val initLock = Any()

    fun root(filesDir: File): File = File(filesDir, ROOT_NAME)

    fun dir(filesDir: File, kind: ModelKind): File = File(root(filesDir), kind.dirName)

    fun dir(filesDir: File, name: String): File = File(root(filesDir), name)

    /**
     * 幂等、仅本地元数据操作；调用方不得在用户点击前做任何网络动作。
     * @return 本次调用是否把旧目录迁移到了新根；失败抛 [ModelPolicyException]，不会报告成功。
     */
    fun initialize(filesDir: File): Boolean = synchronized(initLock) {
        if (!Files.isDirectory(filesDir.toPath(), NOFOLLOW_LINKS)) {
            throw ModelPolicyException("应用私有存储不可用，未初始化模型目录。")
        }
        val root = root(filesDir)
        val stage = File(filesDir, MIGRATION_STAGE)
        val rootExists = existsNoFollow(root)
        val stageExists = existsNoFollow(stage)
        if (rootExists) {
            if (!isRealDirectory(root)) throw ModelPolicyException("模型目录不是普通目录，未改动文件。")
            if (stageExists) {
                throw ModelPolicyException("检测到未完成的模型迁移：原目录与暂存目录同时存在，未改动文件；请重试。")
            }
            val legacy = legacyEntries(filesDir)
            if (legacy.isEmpty()) return false
            if (isDirectoryEmpty(root)) {
                // 新根还是空目录：把空根当作暂存骨架，整组迁移后一次原子发布。
                moveAtomically(root, stage)
                migrateIntoStage(filesDir, stage)
                publish(stage, root)
                return true
            }
            // 新根里已有模型（例如 Alpha3 下载过一个，随后旧版回退又写入另一模型）。
            // 先全量检查同名冲突/类型，再把不冲突的旧目录逐个同盘原子并入新根；已有目标绝不覆盖。
            // 任一移动失败都会抛出，调用方不会在未完成时启用识别；下一次调用继续搬运剩余旧目录。
            for (name in NAMES) {
                val old = File(filesDir, name)
                if (!existsNoFollow(old)) continue
                if (!isRealDirectory(old)) throw ModelPolicyException("旧版模型条目不是普通目录，未迁移；原条目保留。")
                if (existsNoFollow(File(root, name))) {
                    throw ModelPolicyException("检测到旧版模型目录与现有模型目录同名冲突，未覆盖任何文件；请保留一组模型后重试。")
                }
            }
            for (name in NAMES) {
                val old = File(filesDir, name)
                if (existsNoFollow(old)) moveAtomically(old, File(root, name))
            }
            return true
        }
        if (stageExists) {
            if (!isRealDirectory(stage)) throw ModelPolicyException("模型迁移暂存不是普通目录，未改动文件。")
            // 上一次已把部分或全部旧目录搬到暂存；继续处理剩余旧目录后整体发布。
            migrateIntoStage(filesDir, stage)
            publish(stage, root)
            return true
        }
        if (legacyEntries(filesDir).isEmpty()) {
            try {
                Files.createDirectory(root.toPath())
            } catch (failure: FileAlreadyExistsException) {
                if (!isRealDirectory(root)) throw ModelPolicyException("模型目录不是普通目录，未改动文件。", failure)
            } catch (failure: IOException) {
                throw ModelPolicyException("无法创建应用私有模型目录，请检查存储空间后重试。", failure)
            }
            return false
        }
        try {
            Files.createDirectory(stage.toPath())
        } catch (failure: IOException) {
            throw ModelPolicyException("无法创建模型迁移暂存目录，原模型未改动；请检查存储空间后重试。", failure)
        }
        migrateIntoStage(filesDir, stage)
        publish(stage, root)
        true
    }

    private fun legacyEntries(filesDir: File): List<File> =
        NAMES.map { File(filesDir, it) }.filter { existsNoFollow(it) }

    private fun migrateIntoStage(filesDir: File, stage: File) {
        for (name in NAMES) {
            val legacy = File(filesDir, name)
            val staged = File(stage, name)
            val hasLegacy = existsNoFollow(legacy)
            val hasStaged = existsNoFollow(staged)
            if (hasStaged) {
                if (!isRealDirectory(staged)) throw ModelPolicyException("模型迁移暂存包含非普通目录，未发布。")
                if (hasLegacy) {
                    throw ModelPolicyException("旧版模型目录与迁移暂存同名并存，未覆盖任何文件；请排除冲突后重试。")
                }
                continue
            }
            if (hasLegacy) {
                if (!isRealDirectory(legacy)) throw ModelPolicyException("旧版模型条目不是普通目录，未迁移；原条目保留。")
                moveAtomically(legacy, staged)
            }
        }
        val present = stage.list()?.toSet() ?: throw ModelPolicyException("无法读取模型迁移暂存目录，未发布。")
        if (present.any { it !in NAMES }) throw ModelPolicyException("模型迁移暂存目录包含未知条目，未发布。")
        for (name in present) {
            if (!isRealDirectory(File(stage, name))) throw ModelPolicyException("模型迁移暂存包含非普通目录，未发布。")
        }
    }

    private fun publish(stage: File, root: File) {
        if (existsNoFollow(root)) throw ModelPolicyException("模型根目录已存在，未覆盖。")
        moveAtomically(stage, root)
    }
}

/** 目标目录是否像对应完整模型（结构检查，不读约数百 MB 的字节）；首次运行不再有空占位目录。 */
enum class ModelPresence { ABSENT, READY, INCOMPLETE }

object ModelInstalledPolicy {
    fun presence(dir: File, spec: ModelSpec): ModelPresence {
        if (!existsNoFollow(dir)) return ModelPresence.ABSENT
        if (!isRealDirectory(dir)) return ModelPresence.INCOMPLETE
        val entries = try { dir.list()?.toSet() } catch (_: SecurityException) { null } ?: return ModelPresence.INCOMPLETE
        if (entries.isEmpty()) return ModelPresence.ABSENT
        return if (shapeMatches(dir, entries, spec)) ModelPresence.READY else ModelPresence.INCOMPLETE
    }

    private fun shapeMatches(dir: File, entries: Set<String>, spec: ModelSpec): Boolean {
        if (entries != spec.members.map { it.name }.toSet()) return false
        return spec.members.all { member ->
            val file = File(dir, member.name)
            isRealRegularFile(file) && file.length() == member.size
        }
    }

    /** 读取每个成员并核对精确长度与 SHA-256；文件缺失、多出、被替换或读取失败一律 false。 */
    fun verify(dir: File, spec: ModelSpec): Boolean = try {
        if (!isRealDirectory(dir)) {
            false
        } else {
            val entries = dir.list()?.toSet()
            if (entries == null || !shapeMatches(dir, entries, spec)) {
                false
            } else {
                spec.members.all { member -> verifyMember(File(dir, member.name), member) }
            }
        }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun verifyMember(file: File, member: ModelMember): Boolean {
        if (!isRealRegularFile(file) || file.length() != member.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = member.size
        file.inputStream().use { input ->
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count <= 0) return false
                digest.update(buffer, 0, count)
                remaining -= count
            }
            if (input.read() != -1) return false
        }
        return hex(digest.digest()) == member.sha256
    }
}

/**
 * 单模型同文件系统安装：在 `models/` 下创建唯一暂存目录，验证完整成员与原始 SHA-256 后，
 * 只把整目录原子改名到目标。目标若已有任何文件（包括不完整副本）在读取来源前即拒绝覆盖。
 */
object ModelInstaller {
    private val installLock = ReentrantLock()
    private const val STAGE_PREFIX = ".stage-"

    @Throws(ModelPolicyException::class)
    fun install(target: File, spec: ModelSpec, openSource: () -> InputStream): File = installLock.withLock {
        val parent = target.parentFile ?: throw ModelPolicyException("模型安装位置无效，未安装。")
        if (target.name != spec.kind.dirName) throw ModelPolicyException("模型安装位置无效，未安装。")
        if (!isRealDirectory(parent)) throw ModelPolicyException("模型存储目录尚未就绪，请先初始化后重试。")
        validateSpec(spec)
        cleanupStaleStages(parent)
        // 在打开任何网络/文档来源之前检查目标，已安装或半成品一律不覆盖。
        requireReplaceable(target)
        val stage = try {
            Files.createTempDirectory(parent.toPath(), STAGE_PREFIX + spec.kind.dirName + "-").toFile()
        } catch (failure: IOException) {
            throw ModelPolicyException("无法创建模型暂存目录，请检查可用空间后重试。", failure)
        }
        var published = false
        try {
            val source = try {
                openSource()
            } catch (failure: ModelPolicyException) {
                throw failure
            } catch (failure: IOException) {
                throw ModelPolicyException("无法读取模型数据，请检查网络或所选文件后重试。", failure)
            }
            source.use { input ->
                if (spec.zipped) installZip(input, stage, spec) else installRaw(input, stage, spec)
            }
            publishStage(stage, target)
            published = true
            target
        } finally {
            if (!published) deleteTreeNoFollow(stage)
        }
    }

    /** 移除单个模型目录；只删该规格列出的普通成员文件，有未知条目时拒绝删除任何内容。 */
    fun remove(filesDir: File, spec: ModelSpec): Boolean = installLock.withLock {
        val root = ModelStoragePolicy.root(filesDir)
        val target = ModelStoragePolicy.dir(filesDir, spec.kind)
        if (!isRealDirectory(root)) throw ModelPolicyException("模型目录尚未就绪，未删除任何文件。")
        if (!existsNoFollow(target)) return false
        if (!isRealDirectory(target)) throw ModelPolicyException("模型位置不是普通目录，未删除任何文件。")
        val entries = target.list()?.toSet() ?: throw ModelPolicyException("无法读取模型目录，未删除任何文件。")
        val allowed = spec.members.map { it.name }.toSet()
        if (entries.any { it !in allowed }) throw ModelPolicyException("模型目录包含未知条目，未删除任何文件。")
        // 先验证全部条目都是允许名称的普通文件，再开始删除；任何异常条目都保证一个文件也不删。
        for (name in entries) {
            val file = File(target, name)
            if (!isRealRegularFile(file)) throw ModelPolicyException("模型目录包含非普通文件，未删除任何文件。")
        }
        for (name in entries) {
            val file = File(target, name)
            try {
                Files.delete(file.toPath())
            } catch (failure: IOException) {
                throw ModelPolicyException("无法移除模型文件，未改动其他模型；请重试。", failure)
            }
        }
        try {
            Files.deleteIfExists(target.toPath())
        } catch (failure: IOException) {
            throw ModelPolicyException("无法移除模型目录，请重试。", failure)
        }
        true
    }

    private fun validateSpec(spec: ModelSpec) {
        if (spec.bytes <= 0L || spec.sha256.length != 64 || spec.members.isEmpty() ||
            spec.members.map { it.name }.toSet().size != spec.members.size
        ) {
            throw ModelPolicyException("模型规格无效，未安装。")
        }
        if (spec.members.any { it.size < 0 || it.sha256.length != 64 || !isSafeName(it.name) }) {
            throw ModelPolicyException("模型规格无效，未安装。")
        }
        if (!spec.zipped) {
            val member = spec.members.singleOrNull() ?: throw ModelPolicyException("模型规格无效，未安装。")
            if (spec.bytes != member.size || spec.sha256 != member.sha256) {
                throw ModelPolicyException("模型规格无效，未安装。")
            }
        }
    }

    private fun isSafeName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

    private fun installRaw(input: InputStream, stage: File, spec: ModelSpec) {
        val member = spec.members.singleOrNull() ?: throw ModelPolicyException("模型规格无效，未安装。")
        val output = try {
            FileOutputStream(File(stage, member.name))
        } catch (failure: IOException) {
            throw ModelPolicyException("无法写入模型暂存文件，请检查可用空间后重试。", failure)
        }
        output.use { out ->
            val digest = sha256()
            val buffer = ByteArray(BUFFER_SIZE)
            var remaining = member.size
            while (remaining > 0) {
                val count = try {
                    input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                } catch (failure: IOException) {
                    throw ModelPolicyException("读取模型数据中断，请检查网络或所选文件后重试。", failure)
                }
                if (count < 0) throw ModelPolicyException("模型数据不完整（文件被截断），未安装。")
                if (count == 0) throw ModelPolicyException("读取模型数据时输入停止推进，未安装。")
                digest.update(buffer, 0, count)
                try {
                    out.write(buffer, 0, count)
                } catch (failure: IOException) {
                    throw ModelPolicyException("写入模型暂存文件失败，请检查可用空间后重试。", failure)
                }
                remaining -= count
            }
            val extra = try { input.read() } catch (failure: IOException) {
                throw ModelPolicyException("读取模型数据中断，请检查网络或所选文件后重试。", failure)
            }
            if (extra != -1) throw ModelPolicyException("模型文件超过固定大小，已停止读取且未安装。")
            if (!matches(digest, member.sha256)) {
                throw ModelPolicyException("模型文件 SHA-256 校验失败，未安装；请重试或核对官方来源。")
            }
            try { out.fd.sync() } catch (failure: IOException) {
                throw ModelPolicyException("模型暂存文件落盘失败，请检查存储空间后重试。", failure)
            }
        }
    }

    private fun installZip(input: InputStream, stage: File, spec: ModelSpec) {
        val raw = BoundedDigestInput(input, spec)
        try {
            ZipInputStream(raw).use { zip ->
                for (member in spec.members) {
                    val entry = try { zip.nextEntry } catch (failure: ZipException) {
                        throw ModelPolicyException("模型 ZIP 格式无效或已损坏，未安装。", failure)
                    } catch (failure: IOException) {
                        throw ModelPolicyException("读取模型 ZIP 时中断，请重试。", failure)
                    } ?: throw ModelPolicyException("模型 ZIP 缺少固定成员，未安装。")
                    if (entry.name != member.name || entry.isDirectory || entry.method != ZipEntry.STORED ||
                        entry.size != member.size || entry.compressedSize != member.size
                    ) throw ModelPolicyException("模型 ZIP 成员名称、顺序、长度或存储格式与固定规格不符，未安装。")
                    // ZipInputStream 仅解析本地文件头，不暴露中央目录里的注释；归档与成员的附加数据
                    // 都会改变原始包长度或 SHA-256，由固定原始摘要校验拒绝。成员本身只用内置名称创建普通文件。
                    readZipMember(zip, entry, member, stage)
                }
                val extraEntry = try { zip.nextEntry } catch (failure: ZipException) {
                    throw ModelPolicyException("模型 ZIP 格式无效或已损坏，未安装。", failure)
                } catch (failure: IOException) {
                    throw ModelPolicyException("读取模型 ZIP 时中断，请重试。", failure)
                }
                if (extraEntry != null) throw ModelPolicyException("模型 ZIP 包含额外成员，未安装。")
                // 归档注释/中央目录的额外内容无法由 ZipInputStream 暴露，但都计入原始包长度与 SHA-256；
                // 固定的原始 SHA-256 与成员严格校验同时成立才允许发布。
                raw.verifyComplete()
            }
        } catch (failure: ModelPolicyException) {
            throw failure
        } catch (failure: ZipException) {
            throw ModelPolicyException("模型 ZIP 格式无效或已损坏，未安装。", failure)
        } catch (failure: IOException) {
            throw ModelPolicyException("模型 ZIP 校验或解压失败，未安装。", failure)
        } catch (failure: IllegalArgumentException) {
            // 部分 ZIP 实现把无法解码的文件名或损坏的数值报告为 IllegalArgumentException。
            throw ModelPolicyException("模型 ZIP 格式无效，未安装。", failure)
        }
    }

    private fun readZipMember(zip: ZipInputStream, entry: ZipEntry, member: ModelMember, stage: File) {
        val digest = sha256()
        val crc = CRC32()
        val buffer = ByteArray(BUFFER_SIZE)
        val file = File(stage, member.name)
        val output = try {
            FileOutputStream(file)
        } catch (failure: IOException) {
            throw ModelPolicyException("无法写入模型暂存文件，请检查可用空间后重试。", failure)
        }
        output.use { out ->
            var remaining = member.size
            while (remaining > 0) {
                val count = try {
                    zip.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                } catch (failure: ZipException) {
                    throw ModelPolicyException("模型 ZIP 成员校验失败，未安装。", failure)
                } catch (failure: IOException) {
                    throw ModelPolicyException("读取模型 ZIP 成员时中断，请重试。", failure)
                }
                if (count < 0) throw ModelPolicyException("模型 ZIP 成员不完整，未安装。")
                if (count == 0) throw ModelPolicyException("读取模型 ZIP 成员时输入停止推进，未安装。")
                digest.update(buffer, 0, count)
                crc.update(buffer, 0, count)
                try {
                    out.write(buffer, 0, count)
                } catch (failure: IOException) {
                    throw ModelPolicyException("写入模型暂存文件失败，请检查可用空间后重试。", failure)
                }
                remaining -= count
            }
            val end = try {
                zip.read()
            } catch (failure: ZipException) {
                throw ModelPolicyException("模型 ZIP 成员校验失败，未安装。", failure)
            } catch (failure: IOException) {
                throw ModelPolicyException("读取模型 ZIP 成员时中断，请重试。", failure)
            }
            if (end != -1) throw ModelPolicyException("模型 ZIP 成员实际长度超过声明，未安装。")
            if (entry.crc < 0L || entry.crc != crc.value) throw ModelPolicyException("模型 ZIP 成员 CRC 校验失败，未安装。")
            if (!matches(digest, member.sha256)) {
                throw ModelPolicyException("模型 ZIP 成员 SHA-256 校验失败，未安装；请重试或核对官方来源。")
            }
            try { out.fd.sync() } catch (failure: IOException) {
                throw ModelPolicyException("模型暂存文件落盘失败，请检查存储空间后重试。", failure)
            }
        }
    }

    /** 有界原始 ZIP 读取器：ZIP 解析器读到的每个原始字节都计入长度与 SHA-256，包括中央目录和结束记录。 */
    private class BoundedDigestInput(private val source: InputStream, private val spec: ModelSpec) : InputStream() {
        private val digest = sha256()
        private var remaining = spec.bytes
        private var reachedEnd = false
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) {
                if (!reachedEnd) {
                    val extra = try { source.read() } catch (failure: IOException) {
                        throw ModelPolicyException("读取模型 ZIP 时中断，请重试。", failure)
                    }
                    if (extra != -1) throw ModelPolicyException("模型 ZIP 超过固定大小，已停止读取且未安装。")
                    reachedEnd = true
                }
                return -1
            }
            val count = try {
                source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            } catch (failure: IOException) {
                throw ModelPolicyException("读取模型 ZIP 时中断，请重试。", failure)
            }
            if (count == 0) throw ModelPolicyException("读取模型 ZIP 时数据流停止推进，未安装。")
            if (count < 0) {
                reachedEnd = true
                return -1
            }
            digest.update(buffer, offset, count)
            remaining -= count
            return count
        }

        override fun close() = source.close()

        fun verifyComplete() {
            val buffer = ByteArray(BUFFER_SIZE)
            while (read(buffer, 0, buffer.size) != -1) {
                // 读完 ZIP 解析器尚未取走的中央目录/结束记录，全部计入原始包摘要。
            }
            if (remaining != 0L) throw ModelPolicyException("模型 ZIP 不完整（实际大小小于固定规格），未安装。")
            if (!matches(digest, spec.sha256)) {
                throw ModelPolicyException("模型 ZIP 原始包 SHA-256 校验失败，未安装；请重试或核对官方来源。")
            }
        }
    }

    private fun requireReplaceable(target: File) {
        if (!existsNoFollow(target)) return
        if (!isRealDirectory(target) || !isDirectoryEmpty(target)) {
            throw ModelPolicyException("模型目录已存在或无法确认；为保护既有模型，未执行覆盖。")
        }
    }

    private fun publishStage(stage: File, target: File) {
        // 再次检查，确保暂存期间目标未被外部改成已安装或不完整目录。
        requireReplaceable(target)
        try {
            if (existsNoFollow(target)) Files.delete(target.toPath())
            Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
        } catch (failure: FileAlreadyExistsException) {
            throw ModelPolicyException("目标模型目录已存在，未覆盖。", failure)
        } catch (failure: AtomicMoveNotSupportedException) {
            throw ModelPolicyException("当前存储不支持同盘原子安装，未覆盖既有模型；请重试。", failure)
        } catch (failure: IOException) {
            throw ModelPolicyException("模型安装失败，未覆盖既有模型；请检查可用空间后重试。", failure)
        }
    }

    private fun cleanupStaleStages(root: File) {
        // 只有持有 installLock 时才调用；这里只会是此前失败/崩溃遗留的暂存目录，不包含正在写入的暂存。
        val children = try { root.listFiles() } catch (_: SecurityException) { null } ?: return
        for (child in children) {
            if (child.name.startsWith(STAGE_PREFIX) && existsNoFollow(child) && isRealDirectory(child)) {
                deleteTreeNoFollow(child)
            }
        }
    }
}

/** 仅接受 HTTPS、指定官方主机、默认端口且无用户信息的初始地址与重定向。 */
object RedirectPolicy {
    fun initialUri(spec: ModelSpec): URI {
        val uri = try {
            URI(spec.url)
        } catch (failure: URISyntaxException) {
            throw ModelPolicyException("模型来源地址无效。", failure)
        }
        if (!isAllowed(uri, spec)) throw ModelPolicyException("模型来源必须是允许的官方 HTTPS 地址。")
        return uri
    }

    fun resolve(current: URI, location: String?, spec: ModelSpec): URI {
        if (location.isNullOrBlank()) throw ModelPolicyException("模型源重定向缺少目标地址，已停止下载。")
        val target = try {
            current.resolve(location.trim())
        } catch (failure: IllegalArgumentException) {
            throw ModelPolicyException("模型源重定向地址无效，已停止下载。", failure)
        }
        if (!isAllowed(target, spec)) throw ModelPolicyException("模型源重定向到了未允许的地址，已停止下载。")
        return target
    }

    private fun isAllowed(uri: URI, spec: ModelSpec): Boolean {
        if (!uri.isAbsolute || !"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null || uri.rawFragment != null) return false
        val port = uri.port
        if (port != -1 && port != 443) return false
        val host = uri.host ?: return false
        if (host.isEmpty()) return false
        return spec.allowedHosts.any { it.permits(host) }
    }
}

/** 可离线用假连接验证的 HTTP 下载策略；实际 HTTPS 连接由 Android 层的最小适配器提供。 */
interface DownloadConnection {
    val responseCode: Int
    fun header(name: String): String?
    val input: InputStream
    fun disconnect()
}

fun interface DownloadConnectionFactory {
    fun open(url: URL, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadConnection
}

object DownloadPolicy {
    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 30_000
    const val TOTAL_TIMEOUT_NANOS = 60L * 60L * 1_000_000_000L
    const val MAX_REDIRECTS = 5
    private val redirectCodes = setOf(301, 302, 303, 307, 308)

    /**
     * 跟随受限重定向，只有最终 HTTP 200 且 Content-Length（若有）等于固定长度时返回正文流。
     * 不自动重试；失败后由用户再次点击重试。返回流按总时限检查并报告累计已读字节。
     */
    @Throws(ModelPolicyException::class)
    fun open(
        spec: ModelSpec,
        connections: DownloadConnectionFactory,
        clock: () -> Long = { System.nanoTime() },
        totalTimeoutNanos: Long = TOTAL_TIMEOUT_NANOS,
        onProgress: (Long) -> Unit = {}
    ): InputStream {
        var uri = RedirectPolicy.initialUri(spec)
        val startedAt = clock()
        var redirects = 0
        while (true) {
            if (clock() - startedAt > totalTimeoutNanos) throw ModelPolicyException("模型下载超时，请重试。")
            val connection = try {
                connections.open(uri.toURL(), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
            } catch (failure: ModelPolicyException) {
                throw failure
            } catch (failure: MalformedURLException) {
                throw ModelPolicyException("模型来源地址无效，已停止下载。", failure)
            } catch (failure: IOException) {
                throw ModelPolicyException("无法连接模型来源，请检查网络后重试。", failure)
            } catch (failure: RuntimeException) {
                throw ModelPolicyException("无法连接模型来源，请检查网络后重试。", failure)
            }
            var handedOff = false
            try {
                val code = try {
                    connection.responseCode
                } catch (failure: IOException) {
                    throw ModelPolicyException("模型来源响应超时或网络中断，请重试。", failure)
                }
                if (code == 200) {
                    val declared = connection.header("Content-Length")
                    if (declared != null) {
                        val length = declared.trim().toLongOrNull()
                        if (length == null || length != spec.bytes) {
                            throw ModelPolicyException("模型来源声明的文件大小与固定规格不符，已停止下载。")
                        }
                    }
                    val body = try {
                        connection.input
                    } catch (failure: IOException) {
                        throw ModelPolicyException("读取模型来源响应时网络中断，请重试。", failure)
                    }
                    val stream = ConnectionInput(
                        DeadlineProgressInput(body, clock, startedAt, totalTimeoutNanos, onProgress),
                        connection
                    )
                    handedOff = true
                    return stream
                }
                if (code in redirectCodes) {
                    redirects += 1
                    if (redirects > MAX_REDIRECTS) throw ModelPolicyException("模型来源重定向次数过多，已停止下载。")
                    uri = RedirectPolicy.resolve(uri, connection.header("Location"), spec)
                } else {
                    throw ModelPolicyException("模型来源返回 HTTP $code，下载未完成，请稍后重试。")
                }
            } finally {
                if (!handedOff) connection.disconnect()
            }
        }
    }

    private class ConnectionInput(
        private val source: InputStream,
        private val connection: DownloadConnection
    ) : InputStream() {
        private var closed = false

        override fun read(): Int = source.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = source.read(buffer, offset, length)

        override fun close() {
            if (closed) return
            closed = true
            try {
                source.close()
            } finally {
                connection.disconnect()
            }
        }
    }

    private class DeadlineProgressInput(
        private val source: InputStream,
        private val clock: () -> Long,
        private val startedAt: Long,
        private val totalTimeoutNanos: Long,
        private val onProgress: (Long) -> Unit
    ) : InputStream() {
        private var delivered = 0L
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (clock() - startedAt > totalTimeoutNanos) throw ModelPolicyException("模型下载超时，请重试。")
            val count = try {
                source.read(buffer, offset, length)
            } catch (failure: IOException) {
                throw ModelPolicyException("下载中断或超时，请检查网络后重试。", failure)
            }
            if (count > 0) {
                delivered += count
                try {
                    onProgress(delivered)
                } catch (_: RuntimeException) {
                    // 进度展示只是旁路；回调异常不得破坏已在进行或完成的校验/安装。
                }
            }
            return count
        }

        override fun close() = source.close()
    }
}

private const val BUFFER_SIZE = 128 * 1024

private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

private fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val out = CharArray(bytes.size * 2)
    for (index in bytes.indices) {
        val value = bytes[index].toInt() and 0xff
        out[index * 2] = digits[value ushr 4]
        out[index * 2 + 1] = digits[value and 0x0f]
    }
    return String(out)
}

private fun matches(digest: MessageDigest, expected: String): Boolean = hex(digest.digest()) == expected

private fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), NOFOLLOW_LINKS)

private fun isRealDirectory(file: File): Boolean = Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)

private fun isRealRegularFile(file: File): Boolean = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)

private fun isDirectoryEmpty(dir: File): Boolean {
    val stream = try {
        Files.newDirectoryStream(dir.toPath())
    } catch (failure: IOException) {
        throw ModelPolicyException("无法读取模型目录。", failure)
    }
    try {
        return !stream.iterator().hasNext()
    } finally {
        try { stream.close() } catch (_: IOException) {}
    }
}

private fun moveAtomically(from: File, to: File) {
    try {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    } catch (failure: AtomicMoveNotSupportedException) {
        throw ModelPolicyException("当前存储不支持同盘原子移动，模型目录未改动；请重试。", failure)
    } catch (failure: IOException) {
        throw ModelPolicyException("模型目录原子移动失败，原文件已保留；请重试。", failure)
    }
}

private fun deleteTreeNoFollow(file: File) {
    try {
        val path = file.toPath()
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            val children = file.listFiles()
            if (children != null) for (child in children) deleteTreeNoFollow(child)
            Files.deleteIfExists(path)
        } else {
            Files.deleteIfExists(path)
        }
    } catch (_: IOException) {
        // 暂存清理是尽力而为；残留暂存不会被当作已安装模型，下次安装开始时会再次清理。
    } catch (_: SecurityException) {
        // 同上，不吞掉主流程的校验失败原因。
    }
}
