package io.github.korenkrita.simulsub

import androidx.compose.runtime.mutableStateOf
import java.io.File
import java.util.concurrent.TimeUnit

/** One app in sysaudio --list: a process with an audio session on the default output device. */
data class AudioApp(val pid: Int, val name: String, val state: String) {
    val active: Boolean get() = state == "active"
    val label: String get() = if (active) "$name（$pid，正在出声）" else "$name（$pid）"
}

/**
 * The apps sysaudio can capture one of. Reads `sysaudio --list` (JSON lines); empty when it cannot be run, so the
 * settings dialog can say so instead of failing. [sysaudio] is the helper next to the app (or in the repo build).
 */
fun listAudioApps(sysaudio: File): List<AudioApp> = runCatching {
    val p = ProcessBuilder(sysaudio.path, "--list").redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val lines = p.inputStream.bufferedReader().use { it.readLines() }
    if (!p.waitFor(8, TimeUnit.SECONDS)) { p.destroy(); return@runCatching emptyList() }
    lines.mapNotNull { line ->
        runCatching {
            val o = org.json.JSONObject(line)
            AudioApp(o.getInt("pid"), o.getString("name"), o.optString("state", "active"))
        }.getOrNull()
    }.filter { it.pid > 0 && it.name.isNotEmpty() }
        .distinctBy { it.pid }
        .sortedWith(compareBy({ !it.active }, { it.name.lowercase() }))
}.getOrDefault(emptyList())

/** What the caption window shows; written on the UI thread, read by Compose. */
class OverlayState {
    val lines = mutableStateOf<List<CaptionLine>>(emptyList())
    val diag = mutableStateOf<String?>(null)
    val mtLight = mutableStateOf(ServiceStatus.Light.GREY)
    val jevLight = mutableStateOf(ServiceStatus.Light.GREY)
    val mtReason = mutableStateOf<String?>(null)
    val jevReason = mutableStateOf<String?>(null)
}

/**
 * One captioning session on Windows ([CaptionSession] does the work): system audio from tools/win-capture's
 * or win-capture's sysaudio (16 kHz mono f32 LE on its stdout), the caption window's state ([overlay]).
 */
class CaptionService private constructor(private val sysaudio: File) : SessionHost {
    val overlay = OverlayState()
    // before the session, which reads it when it is made
    override val prefs: Prefs = Prefs.prefs
    private val session = CaptionSession(this)
    /** the session ended by itself (overload, error, capture lost): the window stays with its last message */
    val ended: Boolean get() = session.ended
    /** the sysaudio child of the audio open now; any thread */
    @Volatile private var child: Process? = null

    // meeting recording: a persistent record + optional 16 kHz mono WAV for this session
    private var meetingStore: MeetingStore? = null
    private var meetingId: String? = null
    private var meetingStartedAt: java.time.LocalDateTime? = null
    private var meetingEngine = ""
    private var meetingWav: WavWriter? = null
    private val meetingLines = java.util.Collections.synchronizedList(ArrayList<TranscriptLine>())

    override fun post(r: () -> Unit) = java.awt.EventQueue.invokeLater(r)
    override fun postDelayed(r: () -> Unit, ms: Long): AutoCloseable {
        val t = javax.swing.Timer(ms.toInt().coerceAtLeast(0)) { r() }.apply { isRepeats = false; start() }
        return AutoCloseable { t.stop() }
    }
    override fun clock() = monoMs()
    override fun logInfo(m: String) = System.err.println("I/$TAG: $m")
    override fun logWarn(m: String, e: Throwable?) { System.err.println("W/$TAG: $m"); e?.printStackTrace() }
    override val logRoot: File get() = dataDir
    override val appVersion: String get() = APP_VERSION
    override fun deviceInfo(byokUrl: String?): Map<String, Any?> = mapOf(
        "proxy" to byokUrl?.let { runCatching { java.net.ProxySelector.getDefault().select(java.net.URI(it)).toString() }.getOrNull() },
        "device" to "Windows ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
    override val deviceWord = "电脑"
    override val endHint = "点 ✕ 结束"

    // the models ship inside the app (or come from ./models when run from the repo)
    override fun loadModels(asrThreads: Int): SpeechModels {
        val vad = SileroProb(modelsDir)
        val punct = if (prefs.punctuate) punctuationModel(modelsDir) else null
        val asr: Asr
        val releaseAsr: () -> Unit
        try {
            if (prefs.asrBackend == ASR_QWEN3) {
                check(Qwen3Asr.available(modelsDir)) {
                    "Qwen3-ASR 模型未安装：${File(modelsDir, "asr_qwen3")}（在仓库目录运行 tools/fetch-qwen3.sh）"
                }
                val a = Qwen3Asr(modelsDir, asrThreads, prefs.asrSvLang, punct)
                asr = a; releaseAsr = a::release
            } else {
                val a = SenseVoiceAsr(modelsDir, asrThreads, prefs.asrSvLang, punct)
                asr = a; releaseAsr = a::release
            }
        } catch (e: Throwable) {
            punct?.release(); vad.release(); throw e
        }
        return object : SpeechModels {
            override val asr: Asr = asr
            override fun vadProb(frame: FloatArray) = vad.prob(frame)
            override fun release() { releaseAsr(); vad.release() }
        }
    }

    override fun openAudio(log: SessionLog?): AudioSource {
        // the shutdown hook ran: no new child (see killCapture)
        if (quitting) return object : AudioSource {
            override fun read(frame: FloatArray) = -1L
            override val estimated = true
            override fun endReason(): String? = null
            override fun close() {}
            override fun cancel() {}
        }
        // one app and its child processes; anything else on the machine is left out. The saved pid is refreshed when
        // the app was restarted since it was chosen: match the name among the apps that have an audio session now.
        val appPid = if (prefs.captureMode == CAPTURE_APP && prefs.capturePid > 0) {
            val saved = prefs.capturePid
            val apps = listAudioApps(sysaudio)
            if (apps.any { it.pid == saved }) saved
            else apps.firstOrNull { it.name == prefs.captureApp }?.pid ?: saved
        } else 0
        val args = buildList {
            add(sysaudio.path)
            if (appPid > 0) { add("--pid"); add(appPid.toString()) }
        }
        log?.write(mapOf("ev" to "capture_source", "mode" to prefs.captureMode,
            "pid" to appPid.takeIf { it > 0 }, "app" to prefs.captureApp.takeIf { appPid > 0 }))
        // launched and published under the hook's lock: the hook either ends this child or this sees it ran
        val p = synchronized(launchLock) {
            if (quitting) null else ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.PIPE).start().also { child = it }
        } ?: return openAudio(log) // quitting now: the source that ends at once
        // its messages (permission refused, no tap) explain an early exit: keep the last ones
        val errTail = java.util.concurrent.ConcurrentLinkedDeque<String>()
        Thread({
            p.errorStream.bufferedReader().forEachLine { l ->
                System.err.println("sysaudio: $l"); errTail.addLast(l); while (errTail.size > 5) errTail.pollFirst()
                // which device it records and how much sound arrives: the log shows it while the session runs
                log?.write(mapOf("ev" to "sysaudio", "line" to l))
            }
        }, "jpsub-sysaudio-err").apply { isDaemon = true }.start()
        val input = java.io.DataInputStream(java.io.BufferedInputStream(p.inputStream))
        return object : AudioSource {
            private var bytes = ByteArray(0)
            override fun read(frame: FloatArray): Long {
                if (bytes.size != frame.size * 4) bytes = ByteArray(frame.size * 4)
                try { input.readFully(bytes) } catch (_: java.io.IOException) { return -1 } // EOF: the child ended or was ended
                val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (i in frame.indices) frame[i] = bb.getFloat()
                // read time: the pipe buffers little (sysaudio writes every 10 ms), so this is close to capture time
                return monoMs()
            }
            override val estimated = true
            override fun endReason(): String {
                val code = p.waitFor()
                log?.write(mapOf("ev" to "capture_end", "exit" to code, "stderr" to errTail.joinToString("\n")))
                return (if (prefs.captureMode == CAPTURE_APP) "⚠ 所选应用的声音采集停止了（退出码 $code）"
                        else "⚠ 系统声音采集停止了（退出码 $code）") + (errTail.lastOrNull()?.let { "：$it" } ?: "")
            }
            override fun close() { child = null; p.destroy() }
            override fun cancel() = p.destroy() // the reader sees EOF
        }
    }

    override fun show(lines: List<CaptionLine>, diag: String?, mtLight: ServiceStatus.Light, jevLight: ServiceStatus.Light,
                      mtReason: String?, jevReason: String?) {
        overlay.lines.value = lines; overlay.diag.value = diag
        overlay.mtLight.value = mtLight; overlay.jevLight.value = jevLight
        overlay.mtReason.value = mtReason; overlay.jevReason.value = jevReason
    }
    override fun onFinalCaption(line: TranscriptLine) {
        MeetingTranscript.add(line)
        if (meetingId != null) meetingLines.add(line)
    }
    override fun onAudioFrame(samples: FloatArray) { meetingWav?.write(samples) }
    override fun ended() = post { if (current === this) { endedState.value = true; pausedState.value = false } }
    override fun finished() { if (current === this) stop() }

    /** Settings changed in the main window while subtitles run; the look itself is read by the window directly. */
    private val prefListener: (String) -> Unit = { session.prefChanged(it) }

    private fun beginTranscript() {
        val asr = if (prefs.asrBackend == ASR_QWEN3) "Qwen3-ASR" else "SenseVoice"
        val engine = buildString {
            append(asr).append(" → ").append(prefs.byokModel.ifBlank { "LLM" })
            if (prefs.judgeModel.isNotBlank()) append(" · 检查 ").append(prefs.judgeModel)
        }
        val now = java.time.LocalDateTime.now()
        MeetingTranscript.begin(now, prefs.sourceLang?.zh ?: "自动",
            prefs.targetLang.zh, prefs.scene.label, engine)
        meetingStore = null; meetingId = null; meetingWav = null; meetingStartedAt = null; meetingLines.clear()
        if (prefs.saveMeetings) {
            val store = MeetingStore(File(dataDir, "meetings"))
            val id = store.newId(now)
            val wav = if (prefs.saveMeetingAudio) runCatching { WavWriter(store.audioPath(id)) }
                .onFailure { logWarn("meeting wav: $it", null) }.getOrNull() else null
            meetingStore = store; meetingId = id; meetingStartedAt = now; meetingEngine = engine; meetingWav = wav
        }
    }

    /** Close the recording and save the persistent meeting record (and optional minutes) on stop. */
    private fun finishMeeting() {
        val id = meetingId ?: return
        val store = meetingStore
        val wav = meetingWav
        val started = meetingStartedAt
        val lines = synchronized(meetingLines) { meetingLines.toList() }
        meetingId = null; meetingStore = null; meetingWav = null; meetingStartedAt = null
        meetingLines.clear()
        wav?.close()
        if (store == null || started == null) return
        val wavFile = store.audioPath(id)
        val audio = if (wav != null && wavFile.isFile && wavFile.length() > 44) "$id.wav" else null
        if (audio == null) wavFile.delete()
        if (lines.isEmpty() && audio == null) { store.delete(id); return }
        val duration = maxOf(lines.lastOrNull()?.endMs ?: 0, wav?.durationMs ?: 0)
        val time = started.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val rec = MeetingRecord(
            id = id, title = "会议记录 " + started.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
            startedAt = time, durationMs = duration,
            sourceLang = prefs.sourceLang?.zh ?: "自动", targetLang = prefs.targetLang.zh,
            scene = prefs.scene.label, engine = meetingEngine,
            lines = lines.map { it.toMeetingLine() }, audioFile = audio, imported = false,
        )
        runCatching { store.save(rec) }.onFailure { logWarn("meeting save: $it", null) }
        val autoPost = audio != null && rec.lines.isNotEmpty() &&
            ((prefs.autoDiarize && OptionalModels.diarizationInstalled()) ||
                (prefs.autoRefine && OptionalModels.whisperInstalled()))
        if (autoPost) {
            Thread({
                val processed = runCatching { autoProcessMeeting(rec, store, prefs) }.getOrElse { rec }
                if (prefs.autoMinutes && processed.lines.isNotEmpty()) {
                    runCatching { generateMinutesForRecord(processed, store, prefs) }
                        .onFailure { logWarn("auto minutes: $it", null) }
                }
            }, "jpsub-auto-meeting").start()
        } else if (prefs.autoMinutes && rec.lines.isNotEmpty()) {
            Thread({ runCatching { generateMinutesForRecord(rec, store, prefs) }.onFailure { logWarn("auto minutes: $it", null) } },
                "jpsub-minutes").start()
        }
    }

    companion object {
        private const val TAG = "jpsub"

        /** The session on screen (running, or ended with its message still shown); UI thread. */
        @Volatile var current: CaptionService? = null; private set
        /** set by the shutdown hook: no session starts sysaudio after it */
        @Volatile private var quitting = false
        /** guards the launch of a sysaudio child against [killCapture] */
        private val launchLock = Any()
        /**
         * shutdown hook: ends the sysaudio child of the session on screen; any thread. [quitting] is set and the child
         * read under the lock a launch holds, so a launch either happened before (and is ended here) or sees it.
         */
        fun killCapture() = synchronized(launchLock) { quitting = true; current?.child?.destroy() }
        /** Compose mirrors of [current] != null and of [ended], for the home screen and the menu bar */
        val runningState = mutableStateOf(false)
        val endedState = mutableStateOf(false)
        /** the session on screen is paused (see [CaptionSession.paused]) */
        val pausedState = mutableStateOf(false)
        val running: Boolean get() = current != null

        /** UI thread. A session that ended by itself (its message still shown) is replaced. */
        fun start(sysaudio: File) {
            current?.let { if (it.ended) stop() else return }
            val s = CaptionService(sysaudio)
            current = s; runningState.value = true; endedState.value = false; pausedState.value = false
            s.prefs.listen(s.prefListener)
            s.beginTranscript()
            s.session.start()
        }

        /** UI thread. */
        fun togglePause() {
            val s = current ?: return
            s.session.setPaused(!s.session.paused); pausedState.value = s.session.paused
        }
        /** UI thread. */
        fun stop() {
            val s = current ?: return
            current = null; runningState.value = false; endedState.value = false; pausedState.value = false
            s.prefs.unlisten(s.prefListener)
            s.session.stop()
            MeetingTranscript.end()
            s.finishMeeting()
        }
    }
}
