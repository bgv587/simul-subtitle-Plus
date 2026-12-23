package io.github.korenkrita.simulsub

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/** 16 kHz mono 16-bit PCM WAV, streamed while a meeting is recorded. Thread-safe close/write for stop races. */
class WavWriter(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    @Volatile private var closed = false

    init {
        raf.setLength(0)
        writeHeader(0)
    }

    val durationMs: Long get() = dataBytes / 2 * 1000 / SAMPLE_RATE

    @Synchronized
    fun write(samples: FloatArray, count: Int = samples.size) = write(samples, 0, count)

    @Synchronized
    fun write(samples: FloatArray, offset: Int, count: Int) {
        if (closed || count <= 0) return
        val buf = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = (samples[offset + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            buf[i * 2] = (v.toInt() and 0xFF).toByte()
            buf[i * 2 + 1] = (v.toInt() shr 8 and 0xFF).toByte()
        }
        raf.seek(44 + dataBytes)
        raf.write(buf)
        dataBytes += buf.size
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { writeHeader(dataBytes); raf.close() }
    }

    private fun writeHeader(data: Long) {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt((36 + data).toInt()); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(SAMPLE_RATE); h.putInt(SAMPLE_RATE * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(data.toInt())
        raf.seek(0); raf.write(h.array())
    }

    companion object { const val SAMPLE_RATE = 16_000 }
}

/** PCM WAV decoding to 16 kHz mono float samples (8/16/24/32-bit int and 32-bit float, any channel count). */
object WavReader {
    fun isWav(file: File): Boolean = runCatching {
        file.inputStream().use { s ->
            val b = ByteArray(12); if (s.read(b) != 12) return false
            String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WAVE"
        }
    }.getOrDefault(false)

    fun read(file: File): FloatArray {
        val bytes = file.readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(bytes, 8, 4, Charsets.ISO_8859_1) == "WAVE") { "不是有效的 WAV 文件" }
        var format = 0; var channels = 0; var rate = 0; var bits = 0
        var dataAt = -1; var dataSize = 0
        var p = 12
        while (p + 8 <= bytes.size) {
            val id = String(bytes, p, 4, Charsets.ISO_8859_1)
            val size = bb.getInt(p + 4)
            val body = p + 8
            if (size < 0 || body + size > bytes.size) break
            if (id == "fmt " && size >= 16) {
                format = bb.getShort(body).toInt() and 0xFFFF
                channels = bb.getShort(body + 2).toInt() and 0xFFFF
                rate = bb.getInt(body + 4)
                bits = bb.getShort(body + 14).toInt() and 0xFFFF
                if (format == 0xFFFE && size >= 40) format = bb.getShort(body + 24).toInt() and 0xFFFF
            } else if (id == "data") {
                dataAt = body; dataSize = size
                break
            }
            p = body + size + (size and 1)
        }
        require(dataAt >= 0 && channels > 0 && rate > 0 && bits > 0) { "WAV 缺少 fmt/data 块" }
        require(format == 1 || format == 3) { "不支持的 WAV 编码（format=$format）" }
        val bps = bits / 8
        require(bps > 0) { "不支持的 WAV 位深 $bits" }
        val frames = dataSize / (bps * channels)
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                val o = dataAt + (f * channels + c) * bps
                sum += when {
                    format == 3 && bits == 32 -> bb.getFloat(o)
                    bits == 8 -> ((bytes[o].toInt() and 0xFF) - 128) / 128f
                    bits == 16 -> bb.getShort(o) / 32768f
                    bits == 24 -> {
                        val v = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                            (bytes[o + 2].toInt() shl 16)
                        v / 8388608f
                    }
                    bits == 32 -> bb.getInt(o) / 2147483648f
                    else -> 0f
                }
            }
            mono[f] = sum / channels
        }
        return if (rate == WavWriter.SAMPLE_RATE) mono else resample(mono, rate, WavWriter.SAMPLE_RATE)
    }

    /** Resample mono float samples from [rate] Hz to the app's 16 kHz. */
    fun resample16k(mono: FloatArray, rate: Int): FloatArray =
        if (rate == WavWriter.SAMPLE_RATE) mono else resample(mono, rate, WavWriter.SAMPLE_RATE)

    /** Linear interpolation; enough for speech recognition after the source's own anti-alias filtering. */
    private fun resample(src: FloatArray, from: Int, to: Int): FloatArray {
        if (src.isEmpty()) return src
        val n = (src.size.toLong() * to / from).toInt().coerceAtLeast(1)
        val out = FloatArray(n)
        val step = from.toDouble() / to
        var pos = 0.0
        for (i in 0 until n) {
            val a = pos.toInt().coerceIn(0, src.size - 1)
            val b = (a + 1).coerceAtMost(src.size - 1)
            val f = (pos - a).toFloat()
            out[i] = src[a] + (src[b] - src[a]) * f
            pos += step
        }
        return out
    }
}

/**
 * Audio file → 16 kHz mono float samples. WAV and MP3 are decoded in-process (MP3 through JLayer); other formats
 * (M4A, FLAC, OGG…) still need ffmpeg on PATH.
 */
object AudioFileImport {
    fun decode(file: File): FloatArray {
        require(file.isFile) { "找不到录音文件：${file.path}" }
        if (WavReader.isWav(file)) return WavReader.read(file)
        if (isMp3(file)) return decodeMp3(file)
        val ffmpeg = findFfmpeg() ?: throw IllegalArgumentException(
            "导入 ${file.extension.uppercase()} 需要 ffmpeg：请把 ffmpeg 放进 PATH，或先转成 WAV / MP3")
        val p = ProcessBuilder(ffmpeg, "-v", "error", "-i", file.path, "-f", "f32le", "-ac", "1", "-ar", "16000", "-")
            .redirectErrorStream(false).start()
        val err = StringBuilder()
        val errThread = Thread {
            runCatching { p.errorStream.bufferedReader().forEachLine { err.appendLine(it) } }
        }.apply { isDaemon = true; start() }
        val out = ByteArrayOutputStream()
        p.inputStream.use { it.copyTo(out) }
        val code = p.waitFor()
        errThread.join(5_000)
        require(code == 0) { "ffmpeg 解码失败：${err.toString().trim().ifEmpty { "退出码 $code" }}" }
        val b = out.toByteArray()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val n = b.size / 4
        return FloatArray(n) { bb.getFloat(it * 4) }
    }

    private fun isMp3(file: File): Boolean {
        if (file.extension.equals("mp3", ignoreCase = true)) return true
        return runCatching {
            file.inputStream().use { s ->
                val b = ByteArray(3)
                if (s.read(b) < 2) return false
                (b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) ||
                    ((b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xE0) == 0xE0)
            }
        }.getOrDefault(false)
    }

    /** Decode MPEG audio with JLayer (ID3 tags and VBR handled by its Bitstream), downmix and resample to 16 kHz. */
    private fun decodeMp3(file: File): FloatArray {
        val builder = FloatBuilder()
        var sampleRate = 0
        val bitstream = javazoom.jl.decoder.Bitstream(java.io.BufferedInputStream(file.inputStream()))
        try {
            val decoder = javazoom.jl.decoder.Decoder()
            while (true) {
                val header = bitstream.readFrame() ?: break
                try {
                    val output = decoder.decodeFrame(header, bitstream) as? javazoom.jl.decoder.SampleBuffer ?: continue
                    if (sampleRate == 0) sampleRate = output.sampleFrequency
                    val channels = output.channelCount.coerceAtLeast(1)
                    val buf = output.buffer
                    val len = output.bufferLength.coerceIn(0, buf.size)
                    var i = 0
                    while (i + channels <= len) {
                        var sum = 0f
                        for (c in 0 until channels) sum += buf[i + c] / 32768f
                        builder.add(sum / channels)
                        i += channels
                    }
                } finally {
                    bitstream.closeFrame()
                }
            }
        } catch (e: javazoom.jl.decoder.JavaLayerException) {
            throw IllegalArgumentException("MP3 解码失败：${e.message ?: "文件损坏或不是有效的 MP3"}", e)
        } finally {
            runCatching { bitstream.close() }
        }
        val mono = builder.toArray()
        require(mono.isNotEmpty() && sampleRate > 0) { "MP3 文件里没有可解码的音频" }
        return WavReader.resample16k(mono, sampleRate)
    }

    private class FloatBuilder {
        private var data = FloatArray(64 * 1024)
        private var size = 0
        fun add(v: Float) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }
        fun toArray(): FloatArray = data.copyOf(size)
    }

    private fun findFfmpeg(): String? {
        for (name in listOf("ffmpeg", "ffmpeg.exe")) {
            val ok = runCatching {
                val p = ProcessBuilder(name, "-version").redirectErrorStream(true).start()
                p.inputStream.use { it.readBytes() }
                p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
            if (ok) return name
        }
        return null
    }
}
