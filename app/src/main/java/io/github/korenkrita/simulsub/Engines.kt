package io.github.korenkrita.simulsub

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * 模型打进 APK（setup.sh 放进 app/src/main/assets），sherpa-onnx 直接从 assets 读：
 *   models/asr_sv/model.int8.onnx, tokens.txt   (SenseVoice，多语种)
 *   models/vad/silero_vad.onnx
 */
private const val VAD = "models/vad/silero_vad.onnx"

/**
 * SenseVoice：中/英/日/韩/粤，可以锁语种也可以自动判断。
 * 原来的 ReazonSpeech（只认日英）已经移除——两个模型一起会让 APK 涨到 325 MB。
 */
private const val SV_DIR = "models/asr_sv"
// 桌面版还能换 Qwen3-ASR（约 940 MiB，见 desktop 的 Engines.kt）；手机端只用 SenseVoice，这个模型会把 APK 撑过 1.2 GB。

/** SenseVoice 在中文/日文词之间会插空格（它按词切分），字幕里不该有：只删两侧都是 CJK 的那个空格。 */
private val CJK_GAP = Regex("(?<=[\\u3000-\\u30ff\\u3400-\\u9fff\\uff00-\\uffef])[ \\u3000](?=[\\u3000-\\u30ff\\u3400-\\u9fff\\uff00-\\uffef])")

internal fun tidySenseVoice(s: String): String = s.replace(CJK_GAP, "")

/**
 * The bundled APK asset models/punct/model.int8.onnx (sherpa-onnx CT-Transformer, Chinese + English).
 * Null when the model is not bundled or cannot be loaded.
 */
fun punctuationModel(assets: AssetManager): OfflinePunctuation? = runCatching {
    OfflinePunctuation(assets, OfflinePunctuationConfig(OfflinePunctuationModelConfig(
        ctTransformer = "models/punct/model.int8.onnx", numThreads = 1, debug = false, provider = "cpu")))
}.getOrNull()

/** Add punctuation only when the text has none of the CJK marks (an already punctuated result is left alone). */
internal fun OfflinePunctuation?.withPunctuation(text: String): String {
    if (this == null || text.isBlank() || text.any { it in "。！？，、；：" }) return text
    return runCatching { addPunctuation(text) }.getOrDefault(text)
}

/**
 * @param language "auto" 让它自己判语种；"ja" / "zh" / "en" / "ko" 锁死一种。
 *   直播里的碎句只有零点几秒，自动判语种很容易把日语听成中文或英文，锁死语种能消掉这类误判。
 */
class SenseVoiceAsr(assets: AssetManager, threads: Int, language: String = "auto",
                    private val punct: OfflinePunctuation? = null) : Asr {
    private val rec = OfflineRecognizer(
        assets,
        OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = "$SV_DIR/model.int8.onnx",
                    language = language,
                    useInverseTextNormalization = true,
                ),
                tokens = "$SV_DIR/tokens.txt",
                numThreads = threads,
                modelType = "sensevoice",
            ),
            decodingMethod = "greedy_search",
        ),
    )

    override fun recognize(samples: FloatArray): String = recognizeTimed(samples).text
    override fun punctuate(text: String) = punct.withPunctuation(text)

    override fun recognizeTimed(samples: FloatArray): Recognition {
        val s = rec.createStream()
        try {
            s.acceptWaveform(Recognition.padded(samples), 16_000)
            rec.decode(s)
            val r = rec.getResult(s)
            return Recognition.of(tidySenseVoice(r.text), r.tokens, r.timestamps, Recognition.PAD_S)
        } finally {
            s.release()
        }
    }

    fun release() { rec.release(); punct?.release() }
}

/** Silero VAD used only for per-frame speech probability; segmentation is done by [Segmenter]. */
class SileroProb(assets: AssetManager) {
    private val vad = Vad(
        assets,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = VAD, windowSize = 512),
            sampleRate = 16_000,
            numThreads = 1,
        ),
    )
    fun prob(frame: FloatArray): Float = vad.compute(frame)
    fun release() = vad.release()
}
