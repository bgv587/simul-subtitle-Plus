package io.github.korenkrita.simulsub

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Optional desktop components, downloaded on demand next to the app (optional-models/) so the default zip
 * stays small:
 *  - diarization + voiceprints: portable Node 24, diarization-js, onnxruntime-node/onnxruntime-common,
 *    pyannote community-1 models (segmentation-3.0, WeSpeaker ResNet34 embedding, PLDA/VBx params)
 *  - Whisper refinement: whisper.cpp Windows binary + ggml-large-v3-turbo-q5_0 (~574 MB)
 */
object OptionalModels {
    const val NODE_VERSION = "24.12.0"
    private const val NODE_URL = "https://nodejs.org/dist/v$NODE_VERSION/node-v$NODE_VERSION-win-x64.zip"
    private const val DIARIZATION_JS_URL = "https://registry.npmjs.org/diarization-js/-/diarization-js-0.1.0.tgz"
    private const val ORT_NODE_URL = "https://registry.npmjs.org/onnxruntime-node/-/onnxruntime-node-1.31.1.tgz"
    private const val ORT_COMMON_URL = "https://registry.npmjs.org/onnxruntime-common/-/onnxruntime-common-1.31.1.tgz"
    private const val SEGMENTATION_URL =
        "https://huggingface.co/briox/diarization-js-community-1/resolve/7f02c43a14eff6d4dea0a4f8099f1ca48eb163b8/segmentation-3.0.onnx"
    private const val SEGMENTATION_SHA = "eb94e5e2e6b336e8411318145cd4303bf285ea8b79637dfef3400553ac3647f4"
    private const val EMBEDDING_URL =
        "https://huggingface.co/briox/diarization-js-community-1/resolve/7f02c43a14eff6d4dea0a4f8099f1ca48eb163b8/embedding-resnet34.onnx"
    private const val EMBEDDING_SHA = "44b3f7484f7aa8fb169123626de388100ae3fa95c0cd09421fa3ae40d434e2fd"
    private const val PLDA_URL =
        "https://huggingface.co/briox/diarization-js-community-1/resolve/7f02c43a14eff6d4dea0a4f8099f1ca48eb163b8/plda-params-vbx.json"
    private const val PLDA_SHA = "528e539c912eb559e86616905b06c6d016d04dd72af7200917503d087699fa75"
    private const val WHISPER_BIN_URL =
        "https://github.com/ggml-org/whisper.cpp/releases/download/b5907/whisper-blas-bin-x64.zip"
    private const val WHISPER_CUDA_URL =
        "https://github.com/ggml-org/whisper.cpp/releases/download/b5907/whisper-bin-win-cuda-12.4.0-x64.zip"
    private const val WHISPER_MODEL_URL =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin"
    const val WHISPER_MODEL_NAME = "ggml-large-v3-turbo-q5_0.bin"

    val root: File
        get() {
            System.getProperty("simulsub.optionalModels")?.trim()?.takeIf { it.isNotEmpty() }?.let { return File(it) }
            Prefs.prefs.optionalModelsDirSetting.trim().takeIf { it.isNotEmpty() }?.let { return File(it) }
            return defaultRoot()
        }

    /** Default location: next to the portable app folder, or the repo root in a dev run (never AppData on C:). */
    private fun defaultRoot(): File {
        val resources = System.getProperty("compose.application.resources.dir")
        if (!resources.isNullOrBlank()) {
            val dir = File(resources)
            val appDir = dir.parentFile?.parentFile ?: dir
            return File(appDir, "optional-models")
        }
        val repo = System.getProperty("simulsub.root")
        if (!repo.isNullOrBlank()) return File(repo, "optional-models")
        return File(dataDir, "optional-models")
    }

    /** True when [file] is on the Windows system drive (normally C:) where large downloads must not go. */
    fun isOnSystemDrive(file: File): Boolean {
        val sys = System.getenv("SystemDrive")?.removeSuffix(":") ?: "C"
        val drive = file.toPath().toAbsolutePath().root?.toString()?.removeSuffix("\\")?.removeSuffix(":") ?: return false
        return drive.equals(sys, ignoreCase = true)
    }

    private fun requireOffSystemDrive() {
        check(!isOnSystemDrive(root)) { "可选模型保存位置在 C 盘：请在「记录 → 可选模型」点「更改位置」，选其他盘的文件夹" }
    }

    val diarRoot: File get() = File(root, "diarization")
    val diarModels: File get() = File(diarRoot, "models")
    val whisperRoot: File get() = File(root, "whisper")
    val whisperExe: File get() = File(whisperRoot, "Release/whisper-cli.exe")
    val whisperCudaRoot: File get() = File(whisperRoot, "cuda")
    val whisperCudaExe: File get() = File(whisperCudaRoot, "Release/whisper-cli.exe")
    val whisperModel: File get() = File(whisperRoot, WHISPER_MODEL_NAME)
    val nodeExe: File get() = File(diarRoot, "node.exe")

    fun diarizationInstalled(): Boolean {
        val dir = diarRoot
        return nodeExe.isFile &&
            File(dir, "worker.mjs").isFile &&
            File(dir, "pipeline.mjs").isFile &&
            File(dir, "fast-ahc.mjs").isFile &&
            File(dir, "wav.mjs").isFile &&
            File(dir, "node_modules/diarization-js/package.json").isFile &&
            File(dir, "node_modules/onnxruntime-node/package.json").isFile &&
            File(dir, "node_modules/onnxruntime-node/bin/napi-v6/win32/x64/onnxruntime_binding.node").isFile &&
            File(dir, "node_modules/onnxruntime-common/package.json").isFile &&
            File(diarModels, "segmentation-3.0.onnx").isFile &&
            File(diarModels, "embedding-resnet34.onnx").isFile &&
            File(diarModels, "plda-params-vbx.json").isFile
    }

    fun whisperCpuInstalled(): Boolean =
        whisperExe.isFile && whisperModel.isFile && whisperModel.length() > 500_000_000L

    fun whisperCudaInstalled(): Boolean =
        whisperCudaExe.isFile && File(whisperCudaRoot, "Release/ggml-cuda.dll").isFile &&
            whisperModel.isFile && whisperModel.length() > 500_000_000L

    fun whisperInstalled(): Boolean = whisperCpuInstalled() || whisperCudaInstalled()

    /** Which whisper.cpp sidecar to run: CUDA when installed (the user chose the GPU build), else CPU. */
    fun whisperActiveExe(): File = if (whisperCudaInstalled()) whisperCudaExe else whisperExe

    fun whisperUsesCuda(): Boolean = whisperCudaInstalled()

    /** Install/repair the diarization component; [onProgress] receives (label, received bytes, total bytes). */
    fun installDiarization(onProgress: (String, Long, Long) -> Unit) {
        requireOffSystemDrive()
        val dir = diarRoot
        dir.mkdirs()
        diarModels.mkdirs()
        val downloads = File(dir, "downloads").also { it.mkdirs() }
        try {
            if (!nodeExe.isFile) {
                val zip = File(downloads, "node.zip")
                download(NODE_URL, zip, null, "Node 运行时", onProgress)
                onProgress("解压 Node 运行时", 0, 0)
                var found = false
                ZipInputStream(FileInputStream(zip)).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        if (!e.isDirectory && e.name.replace('\\', '/').endsWith("/node.exe")) {
                            FileOutputStream(nodeExe).use { out -> zis.copyTo(out) }
                            found = true
                            break
                        }
                        e = zis.nextEntry
                    }
                }
                zip.delete()
                check(found && nodeExe.isFile) { "Node 压缩包里没有 node.exe" }
            }

            val modules = File(dir, "node_modules").also { it.mkdirs() }
            if (!File(modules, "diarization-js/package.json").isFile) {
                val tgz = File(downloads, "diarization-js.tgz")
                download(DIARIZATION_JS_URL, tgz, null, "diarization-js", onProgress)
                extractPackage(tgz, modules, "diarization-js", onProgress)
                tgz.delete()
            }
            if (!File(modules, "onnxruntime-node/package.json").isFile) {
                val tgz = File(downloads, "onnxruntime-node.tgz")
                download(ORT_NODE_URL, tgz, null, "ONNX Runtime (Node)", onProgress)
                extractPackage(
                    tgz, modules, "onnxruntime-node", onProgress,
                    "package/package.json", "package/dist", "package/bin/napi-v6/win32/x64",
                )
                tgz.delete()
            }
            if (!File(modules, "onnxruntime-common/package.json").isFile) {
                val tgz = File(downloads, "onnxruntime-common.tgz")
                download(ORT_COMMON_URL, tgz, null, "ONNX Runtime common", onProgress)
                extractPackage(tgz, modules, "onnxruntime-common", onProgress)
                tgz.delete()
            }

            writeWorkerFiles(dir)

            val models = diarModels
            downloadVerified(SEGMENTATION_URL, File(models, "segmentation-3.0.onnx"), SEGMENTATION_SHA, "分离模型 segmentation", onProgress)
            downloadVerified(EMBEDDING_URL, File(models, "embedding-resnet34.onnx"), EMBEDDING_SHA, "声纹模型 WeSpeaker", onProgress)
            downloadVerified(PLDA_URL, File(models, "plda-params-vbx.json"), PLDA_SHA, "PLDA/VBx 参数", onProgress)
            check(diarizationInstalled()) { "说话人分离组件安装不完整" }
        } finally {
            runCatching { downloads.deleteRecursively() }
        }
    }

    /**
     * Install/repair Whisper refinement; [onProgress] receives (label, received bytes, total bytes).
     * [cuda] installs the NVIDIA CUDA 12 build (~1.3 GB unpacked, needs an NVIDIA GPU/driver) instead of the
     * CPU BLAS build (~25 MB sidecar); both share the same ~574 MB model.
     */
    fun installWhisper(onProgress: (String, Long, Long) -> Unit, cuda: Boolean = false) {
        requireOffSystemDrive()
        val dir = whisperRoot.also { it.mkdirs() }
        val downloads = File(dir, "downloads").also { it.mkdirs() }
        try {
            val targetRoot = if (cuda) whisperCudaRoot.also { it.mkdirs() } else dir
            val exe = if (cuda) whisperCudaExe else whisperExe
            if (!exe.isFile) {
                val zip = File(downloads, if (cuda) "whisper-cuda.zip" else "whisper-cpu.zip")
                download(
                    if (cuda) WHISPER_CUDA_URL else WHISPER_BIN_URL, zip, null,
                    if (cuda) "whisper.cpp CUDA 侧车" else "whisper.cpp CPU 侧车", onProgress,
                )
                onProgress("解压 whisper.cpp", 0, 0)
                if (cuda) unzipTo(zip, targetRoot) { name ->
                    name == "Release/whisper-cli.exe" || (name.startsWith("Release/") && name.endsWith(".dll"))
                } else unzipTo(zip, targetRoot)
                zip.delete()
            }
            check(exe.isFile) { "whisper.cpp 压缩包里没有 Release/whisper-cli.exe" }
            val model = whisperModel
            if (!model.isFile || model.length() <= 500_000_000L) {
                model.delete()
                download(WHISPER_MODEL_URL, model, null, "Whisper large-v3-turbo 模型", onProgress)
                check(model.length() > 500_000_000L) { "Whisper 模型下载不完整" }
            }
        } finally {
            runCatching { downloads.deleteRecursively() }
        }
    }

    private fun writeWorkerFiles(dir: File) {
        val loader = OptionalModels::class.java.classLoader
        for (name in listOf("worker.mjs", "pipeline.mjs", "fast-ahc.mjs", "wav.mjs")) {
            val bytes = loader.getResourceAsStream("diar/$name")?.use { it.readBytes() }
                ?: error("app 资源缺少 diar/$name")
            File(dir, name).writeBytes(bytes)
        }
    }

    private fun downloadVerified(url: String, dest: File, sha256: String, label: String, onProgress: (String, Long, Long) -> Unit) {
        if (dest.isFile && sha256(dest) == sha256) return
        download(url, dest, sha256, label, onProgress)
    }

    private fun download(
        url: String,
        dest: File,
        expectedSha256: String?,
        label: String,
        onProgress: (String, Long, Long) -> Unit,
    ) {
        dest.parentFile?.mkdirs()
        if (dest.isFile) {
            if (expectedSha256 == null) return
            if (sha256(dest) == expectedSha256) return
            dest.delete()
        }
        val tmp = File(dest.path + ".part")
        var lastError: Throwable? = null
        for (attempt in 1..3) {
            try {
                val existing = if (tmp.isFile) tmp.length() else 0L
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    setRequestProperty("User-Agent", "SimulSub/$APP_VERSION")
                    setRequestProperty("Accept-Encoding", "identity")
                    if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                }
                val code = conn.responseCode
                if (code == 416) {
                    tmp.delete()
                    throw IllegalStateException("HTTP 416，重新下载")
                }
                if (code != 200 && code != 206) {
                    throw IllegalStateException("HTTP $code")
                }
                val append = code == 206 && existing > 0
                val total = if (append) existing + conn.contentLengthLong.coerceAtLeast(0) else conn.contentLengthLong
                var received = if (append) existing else 0L
                var lastTick = 0L
                onProgress(label, received, total.coerceAtLeast(0))
                conn.inputStream.use { input ->
                    FileOutputStream(tmp, append).use { output ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            received += n
                            val now = System.currentTimeMillis()
                            if (now - lastTick >= 150) {
                                lastTick = now
                                onProgress(label, received, total.coerceAtLeast(0))
                            }
                        }
                    }
                }
                if (expectedSha256 != null) {
                    val got = sha256(tmp)
                    if (got != expectedSha256) {
                        tmp.delete()
                        throw IllegalStateException("SHA-256 不匹配：$got")
                    }
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                onProgress(label, dest.length(), dest.length())
                return
            } catch (e: Throwable) {
                lastError = e
                if (attempt < 3) Thread.sleep(800L * attempt)
            }
        }
        throw IllegalStateException("下载失败：$label：${lastError?.message ?: lastError?.javaClass?.simpleName}", lastError)
    }

    private fun extractPackage(
        tgz: File,
        modules: File,
        name: String,
        onProgress: (String, Long, Long) -> Unit,
        vararg entries: String,
    ) {
        onProgress("解压 $name", 0, 0)
        val stage = File(modules, ".stage-$name").also {
            it.deleteRecursively()
            it.mkdirs()
        }
        try {
            val tar = File("C:\\Windows\\System32\\tar.exe").takeIf { it.isFile }?.path ?: "tar"
            val cmd = mutableListOf(tar, "-xzf", tgz.absolutePath, "-C", stage.absolutePath)
            cmd.addAll(entries)
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            val code = p.waitFor()
            if (code != 0) error("解压 $name 失败（$code）：${text.takeLast(300)}")
            val pkg = File(stage, "package")
            check(pkg.isDirectory) { "解压 $name 后没有 package 目录" }
            val dest = File(modules, name)
            dest.deleteRecursively()
            if (!pkg.renameTo(dest)) {
                pkg.copyRecursively(dest, overwrite = true)
            }
        } finally {
            stage.deleteRecursively()
        }
    }

    private fun unzipTo(zip: File, dest: File, filter: (String) -> Boolean = { true }) {
        val base = dest.canonicalFile
        ZipInputStream(FileInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                if (!entry.isDirectory && name.isNotBlank() && filter(name)) {
                    val target = File(base, name)
                    require(target.canonicalPath.startsWith(base.path + File.separator)) { "非法的压缩包路径：$name" }
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out -> zis.copyTo(out) }
                }
                entry = zis.nextEntry
            }
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
