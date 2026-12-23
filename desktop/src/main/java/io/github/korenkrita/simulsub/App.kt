package io.github.korenkrita.simulsub

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.filechooser.FileNameExtensionFilter

private val prefs get() = Prefs.prefs
private const val REPO = "https://github.com/bgv587/simul-subtitle-Plus"

private fun open(url: String) = runCatching { Desktop.getDesktop().browse(URI(url)) }
private fun reveal(f: File) = runCatching {
    ProcessBuilder("explorer.exe", "/select,", f.path).start()
}
private fun sizeText(b: Long) = if (b >= 1e6) "%.1f MB".format(b / 1e6) else "%.0f KB".format(b / 1e3)

private val EXPORT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")
private val SEGMENT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

/** A name Windows accepts, with the meeting's date so exports of the same title do not collide. */
private fun exportFileName(title: String, at: LocalDateTime, extension: String): String {
    val base = title.trim().map { if (it.isISOControl() || it in "\\/:*?\"<>|") '_' else it }
        .joinToString("").trim(' ', '.').take(60).ifEmpty { "会议记录" }
    return "$base ${at.format(FILE_TIME)}.$extension"
}

/** The save dialog and the file; null when the user cancelled, a failure as [Result.failure]. */
private fun exportTranscript(snapshot: MeetingTranscript.Snapshot, title: String): Result<File>? {
    val format = prefs.exportFormat
    val meta = TranscriptMeta(
        title = title.trim().ifEmpty { snapshot.suggestedTitle },
        startedAt = snapshot.startedAt.format(EXPORT_TIME),
        durationMs = snapshot.durationMs,
        sourceLang = snapshot.sourceLang,
        targetLang = snapshot.targetLang,
        scene = snapshot.scene,
        engine = snapshot.engine,
    )
    val body = TranscriptExport.format(format, meta, snapshot.lines, TranscriptOptions(
        includeSource = prefs.exportSource, includeTimestamps = prefs.exportTimestamps, includeMeta = prefs.exportMeta))
    val chooser = JFileChooser().apply {
        dialogTitle = "导出会议记录"
        fileFilter = FileNameExtensionFilter("${format.label} (*.${format.extension})", format.extension)
        selectedFile = File(exportFileName(meta.title, snapshot.startedAt, format.extension))
    }
    if (chooser.showSaveDialog(null) != JFileChooser.APPROVE_OPTION) return null
    var file = chooser.selectedFile
    if (!file.name.lowercase().endsWith(".${format.extension}")) file = File(file.parentFile, file.name + "." + format.extension)
    return runCatching { file.writeText(body, Charsets.UTF_8); file }
}

/** Starts captions from the home screen, the menu bar or the toolbar; null when it cannot, with the reason. */
private fun startCaptions(): String? {
    if (!prefs.byokReady) return "LLM API 还没填完整：请在设置「翻译」里填好服务地址、模型 ID 和 API Key 并保存。"
    if (!sysaudioFile.canExecute()) return "找不到系统声音采集程序（${sysaudioFile.path}）"
    // a 测试连接 still running would probe the same service the session probes on first use (billed twice)
    byokTest.value?.cancel(); byokTest.value = null
    CaptionService.start(sysaudioFile)
    return null
}

fun app() = application {
    var mainOpen by remember { mutableStateOf(true) }
    var startError by remember { mutableStateOf<String?>(null) }
    val running by CaptionService.runningState
    val dark = when (prefs.theme) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    // Windows: the taskbar's own theme (it can be dark while apps are light), checked again every few seconds
    var trayDark by remember { mutableStateOf(taskbarDark()) }
    LaunchedEffect(Unit) { while (true) { delay(5_000); trayDark = taskbarDark() } }

    Tray(icon = TrayIcon(running, trayDark), tooltip = "SIMSUB Plus", menu = {
        if (running) {
            if (!CaptionService.endedState.value) Item(if (CaptionService.pausedState.value) "继续字幕" else "暂停字幕", onClick = { CaptionService.togglePause() })
            Item("停止字幕", onClick = { CaptionService.stop() })
        }
        else Item("开始字幕", onClick = { startError = startCaptions(); if (startError != null) mainOpen = true })
        Item("打开 SIMSUB Plus", onClick = { mainOpen = true })
        Separator()
        Item("退出", onClick = { CaptionService.stop(); exitApplication() })
    })

    // the caption window lives with the session, not with the main window
    CaptionService.current?.takeIf { running }?.let { s ->
        Themed(true) { OverlayWindow(s.overlay, prefs, onStop = { CaptionService.stop() }) }
    }

    if (mainOpen) {
        val state = rememberWindowState(size = DpSize(520.dp, 820.dp))
        // closing the window keeps the app (and its captions) in the menu bar
        Window(onCloseRequest = { mainOpen = false }, state = state, title = "SIMSUB Plus", icon = painterResource("icon.png")) {
            // the title bar is the system's: follow the page colour, not just the system's own setting
            Themed(dark) {
                Box(Modifier.fillMaxSize().background(C.bg)) { MainScreen(startError) { startError = it } }
            }
        }
    }
    AutoUpdateCheck()
}

/** True when the Windows taskbar is dark (the default), from the registry. */
private fun taskbarDark(): Boolean = runCatching {
    com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER,
        "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "SystemUsesLightTheme") == 0
}.getOrDefault(true)

/**
 * The notification area icon: a caption card, filled while captions run. Drawn, so it follows no file.
 * White on a dark Windows taskbar, black on a light one.
 */
private class TrayIcon(val on: Boolean, val dark: Boolean) : Painter() {
    override val intrinsicSize = Size(64f, 64f)
    override fun DrawScope.onDraw() {
        val w = size.width; val h = size.height
        val c = if (dark) Color.White else Color.Black
        val r = androidx.compose.ui.geometry.CornerRadius(w * 0.14f)
        val tl = androidx.compose.ui.geometry.Offset(w * 0.08f, h * 0.2f)
        val sz = Size(w * 0.84f, h * 0.6f)
        if (on) drawRoundRect(c, tl, sz, r)
        else drawRoundRect(c, tl, sz, r, style = androidx.compose.ui.graphics.drawscope.Stroke(w * 0.07f))
        // the lines on a filled card are cut out (transparent), so a template image keeps them
        val blend = if (on) androidx.compose.ui.graphics.BlendMode.Clear else androidx.compose.ui.graphics.BlendMode.SrcOver
        drawRect(c, androidx.compose.ui.geometry.Offset(w * 0.24f, h * 0.42f), Size(w * 0.52f, h * 0.07f), blendMode = blend)
        drawRect(c, androidx.compose.ui.geometry.Offset(w * 0.32f, h * 0.56f), Size(w * 0.36f, h * 0.07f), blendMode = blend)
    }
    override fun equals(other: Any?) = other is TrayIcon && other.on == on && other.dark == dark
    override fun hashCode() = on.hashCode() * 31 + dark.hashCode()
}

@Composable
private fun MainScreen(startError: String?, setStartError: (String?) -> Unit) {
    var settings by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    // 设置 › 翻译, where the LLM API is filled in (the home card's service row and its 去填写)
    val openTranslate = { tab = 1; settings = true }
    Column(Modifier.fillMaxSize()) {
        if (!settings) {
            Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 14.dp, top = 18.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("SIMSUB Plus", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Grow()
                TextBtn("设置") { settings = true }
            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) { Home(startError, setStartError, openTranslate) }
        } else {
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp)) {
                TextBtn("‹ 返回") { settings = false }
                Text("设置", fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
            }
            Box(Modifier.padding(horizontal = 18.dp)) {
                Seg(listOf(0 to "字幕", 1 to "翻译", 2 to "页面", 3 to "记录"), tab) { tab = it }
            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, bottom = 24.dp)) {
                when (tab) { 0 -> CaptionTab(); 1 -> TranslateTab(); 2 -> { PageTab(); AboutSection() }; else -> LogsTab() }
            }
        }
    }
}

// ---- home --------------------------------------------------------------------------------------------------

@Composable
private fun Home(startError: String?, setStartError: (String?) -> Unit, openTranslate: () -> Unit) {
    val running by CaptionService.runningState
    val ended by CaptionService.endedState
    val paused by CaptionService.pausedState
    Text("把视频、直播里的声音，实时变成字幕", color = C.text2, fontSize = 14.sp, modifier = Modifier.padding(start = 4.dp, bottom = 14.dp))
    /** the language name being typed for 其他; null while that editor is closed */
    var typing by remember { mutableStateOf<String?>(null) }
    // one card: status, the two languages, the one action, and the LLM API it translates with
    Card {
        @Composable fun status(color: Color, title: String, body: String) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(color); Spacer(Modifier.width(10.dp)); Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            Text(body, color = C.text2, fontSize = 14.sp, lineHeight = 21.sp, modifier = Modifier.padding(start = 19.dp, top = 6.dp, bottom = 12.dp))
        }
        @Composable fun bigButton(fill: Color, onClick: () -> Unit, content: @Composable () -> Unit) =
            Box(Modifier.fillMaxWidth().height(44.dp).background(fill, RoundedCornerShape(10.dp)).clickable { onClick() },
                contentAlignment = Alignment.Center) { content() }
        val ready = prefs.byokReady
        when {
            running && ended -> status(C.warn, "字幕已经停了", "原因写在字幕框里。点下面的按钮关掉它，然后可以重新开始。")
            running && paused -> status(C.warn, "字幕已暂停", "声音不再识别，字幕窗口保留。点「继续字幕」接着出字幕。")
            running -> status(C.ok, "字幕正在显示", "回到你要看的视频或直播就行。\n点一下字幕，可以调大小、暂停或停止；关掉这个窗口字幕也会继续，任务栏右下角的图标里可以停止。")
            !ready -> status(C.warn, "先填翻译用的 LLM API", "填好服务地址、模型 ID 和 API Key，点「测试连接」，就能开始。声音识别已经装在 App 里，不用下载。")
            startError != null -> status(C.err, "还不能开始", startError)
            else -> status(C.brand, "可以开始了", "点下面的按钮开始。")
        }
        // DIY: 左边是「识别语种」，和手机端一致；引擎在设置里选（SenseVoice / Qwen3）。
        // 选「自动」时把翻译的源语言也交给模型自己判断。
        val asrLangs = listOf("ja" to "日语", "auto" to "自动（中日英韩粤）", "zh" to "中文", "ko" to "韩语", "yue" to "粤语")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dropdown(asrLangs.map { it.second }, asrLangs.indexOfFirst { it.first == prefs.asrSvLang }.coerceAtLeast(0), modifier = Modifier.weight(1f)) {
                val code = asrLangs[it].first
                prefs.asrSvLangSetting = code
                prefs.sourceLang = Lang.of(code) // 识别成什么语种，翻译的源语言就跟着它
            }
            Text("→", color = C.muted, fontSize = 16.sp, modifier = Modifier.padding(horizontal = 10.dp))
            // the presets, the typed language in use (if any), and 其他 to type one below
            val presets = Target.PRESETS
            val current = prefs.targetLang
            val targets = if (current in presets) presets else presets + current
            Dropdown(targets.map { it.zh } + "自己填…", targets.indexOf(current), modifier = Modifier.weight(1f)) {
                if (it == targets.size) typing = current.takeIf { c -> c.lang == null }?.name ?: ""
                else { typing = null; prefs.targetLang = targets[it] }
            }
        }
        if (prefs.asrBackend == ASR_QWEN3) Hint("Qwen3-ASR 自动判语种；左边这个选择只决定翻译的源语言。")
        // 其他: a language name typed in, saved with 确定; 取消 or a blank name keeps the language in use. Shown again by
        // picking 其他 once more (a typed language in use is in the list, so 其他 is never the selected item).
        typing?.let { t ->
            Spacer(Modifier.height(10.dp))
            Field(t, { v -> typing = v.take(Target.MAX_NAME) }, "例如 繁体中文、粤语、文言文")
            Hint("写上想要的语言，会原样交给你填的 LLM 去翻译。")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Grow()
                TextBtn("取消") { typing = null }
                Btn("确定", primary = true, enabled = Target.custom(t) != null) {
                    Target.custom(t)?.let { prefs.targetLang = it }; typing = null
                }
            }
        }
        Hint(if (running) "视频里说的语言 → 字幕的语言。字幕运行中，改了从下一句开始生效。" else "视频里说的语言 → 字幕的语言。知道是哪种语言就选上，翻译会更准。")
        Spacer(Modifier.height(12.dp))
        when {
            running && ended -> Btn("关掉字幕", modifier = Modifier.fillMaxWidth()) { CaptionService.stop() }
            running -> {
                bigButton(C.errSoft, { CaptionService.stop() }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(12.dp).background(C.err, RoundedCornerShape(2.dp)))
                        Spacer(Modifier.width(10.dp)); Text("停止字幕", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Btn(if (paused) "▶  继续字幕" else "⏸  暂停字幕", modifier = Modifier.fillMaxWidth()) { CaptionService.togglePause() }
            }
            !ready -> bigButton(C.brand, openTranslate) { Text("去填写", color = C.onBrand, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            else -> bigButton(C.brand, { setStartError(startCaptions()) }) {
                Text("▶  开始字幕", color = C.onBrand, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(12.dp)); Divider()
        // the LLM API in use; opens 设置 › 翻译
        val host = ByokTranslator.chatUrl(prefs.byokUrl).second?.let { java.net.URI(it).host }
        Row(Modifier.fillMaxWidth().clickable { openTranslate() }.padding(top = 10.dp, bottom = 2.dp, start = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (ready) {
                val p = prefs.byokProfile.name.takeIf { prefs.byokProfiles.size > 1 }
                "翻译：" + (if (p != null) "$p · " else "") + "${prefs.byokModel} · $host"
            } else "翻译：还没填 LLM API", color = C.text2, fontSize = 14.sp,
                modifier = Modifier.weight(1f), maxLines = 1)
            Text("›", color = C.muted, fontSize = 18.sp)
        }
    }
    Hint("声音只在电脑上识别，不会上传；翻译时只把识别出的文字发给你填的 LLM API。")
}

// ---- 字幕 --------------------------------------------------------------------------------------------------

@Composable
private fun CaptionTab() {
    val sample = remember { OverlayState() }
    sample.lines.value = listOf(CaptionLine("这一句已经说完，是正式字幕", if (prefs.showJa) "（这里显示原文）" else null, true),
        CaptionLine("正在说的这一句…", if (prefs.showJa) "（原文）" else null, false))
    sample.diag.value = if (prefs.showStats) "这里显示识别和翻译用了多久" else null
    Group("外观") {
        Box(Modifier.fillMaxWidth().background(Color(0xFF3A3A40), RoundedCornerShape(10.dp)).padding(vertical = 16.dp, horizontal = 12.dp),
            contentAlignment = Alignment.Center) {
            CaptionCard(sample, prefs, modifier = Modifier.fillMaxWidth(prefs.widthFrac.coerceIn(Prefs.MIN_WIDTH, 1f)))
        }
        Label("字幕字体")
        val fonts = CaptionFonts.choices(prefs.captionFont)
        var fontMsg by remember { mutableStateOf<String?>(null) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dropdown(fonts.map { it.label }, fonts.indexOfFirst { it.id == prefs.captionFont }.coerceAtLeast(0),
                modifier = Modifier.weight(1f)) { prefs.captionFont = fonts[it].id; fontMsg = null }
            Spacer(Modifier.width(8.dp))
            TextBtn("选择文件…") {
                val chooser = javax.swing.JFileChooser().apply {
                    dialogTitle = "选择字幕字体"
                    fileFilter = javax.swing.filechooser.FileNameExtensionFilter("字体文件 (*.ttf, *.otf, *.ttc)", "ttf", "otf", "ttc")
                }
                if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
                    val f = chooser.selectedFile
                    if (CaptionFonts.file(CaptionFonts.customId(f)) == null)
                        fontMsg = "这个文件读不出来，请换一个 .ttf / .otf / .ttc 字体"
                    else { prefs.captionFont = CaptionFonts.customId(f); fontMsg = null }
                }
            }
        }
        if (prefs.captionFont != CaptionFonts.SYSTEM && CaptionFonts.file(prefs.captionFont) == null)
            Hint("这个字体现在用不了（文件不存在或无法读取），字幕先用系统字体。", C.err)
        fontMsg?.let { Hint(it, C.err) }
        Hint("只改字幕文字，预览会跟着变；自己选的字体在文件被移动或删除后回到系统字体。")
        Label("字幕配色")
        // wraps onto more lines: a sideways scroll needs a trackpad (a mouse wheel scrolls the page)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (p in PALETTES + prefs.customOf()) {
                val sel = p.id == prefs.paletteOf().id
                Row(Modifier.height(40.dp).background(C.card, RoundedCornerShape(20.dp))
                    .border(if (sel) 2.dp else 1.dp, if (sel) C.text else C.line, RoundedCornerShape(20.dp))
                    .clickable { prefs.palette = p.id }.padding(start = 4.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(30.dp).background(Color(p.bg or 0xFF000000), CircleShape).border(1.dp, Color(0x33888888), CircleShape),
                        contentAlignment = Alignment.Center) { Text("字", color = Color(p.zh), fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.width(8.dp))
                    Text(p.label, fontSize = 14.sp, color = if (sel) C.text else C.text2)
                }
            }
        }
        if (prefs.palette == CaptionColors.CUSTOM_ID) ColorEditor()
        Label("文字大小  ${Math.round(prefs.textSp.coerceIn(MIN_SP, MAX_SP))}")
        Slider2(Math.round(prefs.textSp.coerceIn(MIN_SP, MAX_SP)).toFloat(), MIN_SP..MAX_SP, (MAX_SP - MIN_SP).toInt() - 1) { prefs.textSp = Math.round(it).toFloat() }
        Label("背景浓淡  ${Math.round(prefs.bgAlpha * 100)}%")
        Slider2(prefs.bgAlpha * 100, 0f..100f, 19) { prefs.bgAlpha = Math.round(it / 5) * 5 / 100f }
        Label("字幕背景")
        Seg(listOf("block" to "整块", "strip" to "每行", "none" to "无"), prefs.bgMode) { prefs.bgMode = it }
        SwitchRow("文字描边", "在文字外加一圈深色边，亮画面或没有背景时更容易看清。", prefs.outline) { prefs.outline = it }
        Label("译文大小  ${Math.round(prefs.translationScale * 100)}%")
        Slider2(prefs.translationScale * 100, 80f..120f, 39) { prefs.translationScale = it / 100f }
        Label("对齐")
        Seg(listOf("center" to "居中", "start" to "靠左"), prefs.captionAlign) { prefs.captionAlign = it }
    }
    Group("显示") {
        SwitchRow("同时显示原文", null, prefs.showJa) { prefs.showJa = it }
        Divider()
        SwitchRow("显示识别和翻译用时", null, prefs.showStats) { prefs.showStats = it }
    }
    Group("字幕框大小和保留几句") {
        Label("字幕宽度  ${Math.round(prefs.widthFrac * 100)}%")
        Slider2((Math.round(prefs.widthFrac * 20) * 5f).coerceIn(40f, 100f), 40f..100f, 11) { prefs.widthFrac = Math.round(it / 5) * 5 / 100f }
        Label(if (prefs.heightFrac <= 0f) "字幕高度  自动（跟着内容变）" else "字幕高度  屏幕的 ${Math.round(prefs.heightFrac * 100)}%")
        Slider2(if (prefs.heightFrac <= 0f) 0f else (Math.round(prefs.heightFrac * 20) * 5f).coerceIn(5f, 40f), 0f..40f, 7) { prefs.heightFrac = Math.round(it / 5) * 5 / 100f }
        Label("屏幕上至少留  ${prefs.keepSentences.coerceIn(1, 6)} 句")
        Slider2(prefs.keepSentences.coerceIn(1, 6).toFloat(), 1f..6f, 4) { prefs.keepSentences = Math.round(it) }
        Label("字数超过  ${(Math.round(prefs.keepChars / 10f) * 10).coerceIn(0, 300)} 字后，收起最早的句子")
        Slider2((Math.round(prefs.keepChars / 10f) * 10f).coerceIn(0f, 300f), 0f..300f, 29) { prefs.keepChars = Math.round(it / 10) * 10 }
        Hint("屏幕上会留着刚说完的几句话，方便回看；句数和字数都超过上面的数字时，最早的一句才会收起。字幕框放不下时，只显示最新的内容。字幕框也可以直接拖动：点一下字幕，拖四个角上的小箭头。")
    }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Grow()
        TextBtn("恢复默认") { prefs.resetStyle(); prefs.setOverlay(null, null, null, Prefs.DEFAULT_WIDTH, 0f) }
    }
}

/**
 * The 自定义 chip's editor: three colours to pick or type. The swatch opens Windows' own picker, which edits the RGB
 * and keeps whatever alpha the colour already had; nothing reaches the captions before 保存, which writes all three at
 * once. Kept outside the composable, like [ByokDraft], so moving to another tab does not drop what was typed.
 */
private class ColorDraft {
    var zh by mutableStateOf(CaptionColors.hex(prefs.colorZh))
    var ja by mutableStateOf(CaptionColors.hex(prefs.colorJa))
    var bg by mutableStateOf(CaptionColors.hex(prefs.colorBg))
    var msg by mutableStateOf<String?>(null)
}

private val colorDraft = mutableStateOf(ColorDraft())

@Composable
private fun ColorEditor() {
    val d = colorDraft.value
    ColorRow("译文颜色", d.zh, prefs.colorZh) { d.zh = it; d.msg = null }
    ColorRow("原文颜色", d.ja, prefs.colorJa) { d.ja = it; d.msg = null }
    ColorRow("背景颜色", d.bg, prefs.colorBg) { d.bg = it; d.msg = null }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        d.msg?.let { Text(it, color = C.err, fontSize = 13.sp) }
        Grow()
        TextBtn("恢复墨色") {
            prefs.setColors(CaptionColors.DEFAULT_ZH, CaptionColors.DEFAULT_JA, CaptionColors.DEFAULT_BG)
            d.zh = CaptionColors.hex(CaptionColors.DEFAULT_ZH)
            d.ja = CaptionColors.hex(CaptionColors.DEFAULT_JA)
            d.bg = CaptionColors.hex(CaptionColors.DEFAULT_BG)
            d.msg = null
        }
        Btn("保存", primary = true) {
            val zh = CaptionColors.parse(d.zh); val ja = CaptionColors.parse(d.ja); val bg = CaptionColors.parse(d.bg)
            if (zh == null || ja == null || bg == null) d.msg = "写成 6 位（FFFFFF）或 8 位（80FFFFFF）的十六进制"
            else { prefs.setColors(zh, ja, bg); d.msg = null }
        }
    }
    Hint("草稿行和用时那一行跟着译文颜色自动调暗，不用单独配；背景的深浅用下面的「背景浓淡」。保存后正在显示的字幕立刻跟着变。")
}

/** one row of [ColorEditor]: the label, the colour as a dot that opens the system picker, and its HEX */
@Composable
private fun ColorRow(label: String, text: String, stored: Int, onChange: (String) -> Unit) {
    val shown = CaptionColors.parse(text) ?: stored
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 14.sp, color = C.text2, modifier = Modifier.width(70.dp))
        Box(Modifier.size(30.dp).background(Color(shown.toLong() and 0xFFFF_FFFFL), CircleShape)
            .border(1.dp, Color(0x33888888), CircleShape).clickable {
                val picked = javax.swing.JColorChooser.showDialog(null, label,
                    java.awt.Color(shown shr 16 and 0xFF, shown shr 8 and 0xFF, shown and 0xFF))
                if (picked != null) onChange(CaptionColors.hex(shown and 0xFF00_0000.toInt() or picked.rgb))
            })
        Spacer(Modifier.width(10.dp))
        Field(text, onChange, "FFFFFF", modifier = Modifier.weight(1f))
    }
}

// ---- 翻译 --------------------------------------------------------------------------------------------------

/** The scene being edited in 设置 › 翻译 › 内容 (the editor's text), null while closed. [old] null = 新建. */
private class SceneDraft(val old: Scene?) {
    var label by mutableStateOf(old?.label ?: "")
    var background by mutableStateOf(old?.background ?: "")
    /** the term rows as typed (原文, 译文); a new scene starts with one empty row */
    var terms by mutableStateOf(old?.terms?.ifEmpty { null } ?: listOf("" to ""))
    /** the language the 译文 are in (a new scene: the captions' language at the time) */
    var termsLang by mutableStateOf(old?.termsLang ?: prefs.targetLang)
    var count by mutableStateOf("20")
    var status by mutableStateOf<String?>(null)
    var generating by mutableStateOf(false)
    var confirm by mutableStateOf(false)
}
private val sceneDraft = mutableStateOf<SceneDraft?>(null)

/**
 * 内容类型: pick a scene, 编辑 it or 新建 one. The editor: name, background, terms one per line; 生成术语 asks the LLM
 * API for up to the typed number of terms and only appends them (lines already there, saved or typed, stay as they
 * are); 保存 checks the text; 删除 a user's scene, 恢复默认 an edited built-in (each confirmed once).
 */
@Composable
private fun Scenes() {
    val scenes = prefs.scenes
    val scene = prefs.scene
    val d = sceneDraft.value
    Row(verticalAlignment = Alignment.CenterVertically) {
        Dropdown(scenes.map { it.label }, scenes.indexOfFirst { it.id == scene.id }.coerceAtLeast(0), enabled = d == null,
            modifier = Modifier.weight(1f)) { prefs.scene = scenes[it] }
        Spacer(Modifier.width(8.dp))
        Btn("编辑", enabled = d == null) { sceneDraft.value = SceneDraft(scene) }
        Spacer(Modifier.width(8.dp))
        Btn("新建", enabled = d == null) { sceneDraft.value = SceneDraft(null) }
    }
    if (d == null) {
        Hint(scene.summary(prefs.targetLang))
        return
    }
    Spacer(Modifier.height(10.dp))
    Text(if (d.old == null) "新建内容类型" else "编辑「${d.old.label}」", color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    Label("名字")
    Field(d.label, { d.label = it.take(Scene.MAX_LABEL) }, "例如 游戏实况、某主播的直播")
    Label("背景说明")
    Area(d.background, { d.background = it }, "这是什么内容、谁在说话、在聊什么，翻译会参考", 2)
    Label("术语")
    // the language the 译文 are in: the terms are used only when the captions are in it
    val captions = prefs.targetLang
    val langs = (Target.PRESETS + d.termsLang + captions).distinct()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("译文是", color = C.text, fontSize = 14.sp, modifier = Modifier.padding(end = 10.dp))
        Dropdown(langs.map { it.zh }, langs.indexOf(d.termsLang), modifier = Modifier.weight(1f)) { d.termsLang = langs[it] }
    }
    Hint(if (d.termsLang == captions) "现在字幕翻成${captions.zh}，这些术语会用上。"
        else "现在字幕翻成${captions.zh}，这些${d.termsLang.zh}术语不会用上；字幕换成${d.termsLang.zh}才用。")
    Hint("左边写视频里说的词，右边写想要的译法，例如 ボス 和 头目。")
    // one row of two boxes each; the arrow between them is ours
    d.terms.forEachIndexed { i, (src, dst) ->
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Field(src, { v -> d.terms = d.terms.toMutableList().also { it[i] = v.take(Scene.MAX_TERM) to it[i].second } }, "原文") }
            Text(Scene.TERM_SEP, color = C.muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 8.dp))
            Box(Modifier.weight(1f)) { Field(dst, { v -> d.terms = d.terms.toMutableList().also { it[i] = it[i].first to v.take(Scene.MAX_TERM) } }, "译文") }
            TextBtn("×") { d.terms = d.terms.toMutableList().also { it.removeAt(i) } }
        }
    }
    TextBtn("+ 加一条") { if (d.terms.size < Scene.MAX_TERMS) d.terms = d.terms + ("" to "") }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Btn(if (d.generating) "生成中…" else "生成术语", enabled = !d.generating) {
            val service = prefs.byokService()
            val chat = service?.url
            val n = d.count.trim().toIntOrNull()
            d.status = when {
                service == null || service.model.isEmpty() -> "先在上面「LLM API」里填好服务并保存。"
                d.label.isBlank() && d.background.isBlank() -> "先写名字或背景说明，LLM 才知道要哪类术语。"
                n == null || n < 1 || n > MAX_GENERATE -> "生成条数填 1 到 $MAX_GENERATE。"
                d.terms.count { it.first.isNotBlank() || it.second.isNotBlank() } >= Scene.MAX_TERMS -> "术语已经有 ${Scene.MAX_TERMS} 条，满了。"
                else -> null
            }
            if (d.status != null) return@Btn
            d.generating = true; d.status = "正在生成…（最多一分钟）"
            val model = prefs.byokModel; val stored = prefs.byokVariant(chat!!, model)
            val label = d.label.trim(); val bg = d.background; val src = prefs.sourceLang; val tgt = d.termsLang
            val have = Scene.sources(d.terms)
            val room = Scene.MAX_TERMS - d.terms.count { it.first.isNotBlank() || it.second.isNotBlank() }
            Thread {
                val (got, err) = generateTerms(service!!, stored, { prefs.setByokVariant(chat, model, it) }, label, bg, have, minOf(n!!, room), src, tgt)
                java.awt.EventQueue.invokeLater {
                    d.generating = false
                    if (sceneDraft.value !== d) return@invokeLater // closed meanwhile
                    // appended to what is in the box now (the user may have typed meanwhile), skipping 原文 now there
                    // a lone empty row (the one a new scene starts with) gives way to the generated ones
                    val now = d.terms.takeUnless { it.size == 1 && it[0].first.isBlank() && it[0].second.isBlank() }.orEmpty()
                    val (text, added) = appendTerms(now, got.orEmpty())
                    d.status = when {
                        err != null -> "⚠ 没能生成：$err"
                        added == 0 -> "没有生成新的术语（可能都已经有了，或者满了），可以把背景说明写详细些再试。"
                        else -> { d.terms = text; "加了 $added 条，看一下有没有不对的，再点「保存」。" }
                    }
                }
            }.apply { isDaemon = true }.start()
        }
        Text("最多", color = C.text2, fontSize = 14.sp, modifier = Modifier.padding(start = 12.dp, end = 6.dp))
        Box(Modifier.width(64.dp)) { Field(d.count, { d.count = it.filter(Char::isDigit).take(3) }, "20") }
        Text("条", color = C.text2, fontSize = 14.sp, modifier = Modifier.padding(start = 6.dp))
    }
    d.status?.let { Hint(it, color = if (it.startsWith("⚠")) C.err else C.text2) }
    Hint("「生成术语」用你填的 LLM API，按名字和背景说明想出这类内容的常见词，只往下面加，不改也不删已有的术语。")
    Spacer(Modifier.height(8.dp))
    val old = d.old
    if (d.confirm && old != null) {
        Note(if (old.builtin) "把「${old.label}」恢复成自带的说明和术语？你改过的内容会丢掉。" else "删除「${old.label}」？")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Grow()
            TextBtn("取消") { d.confirm = false }
            Btn(if (old.builtin) "恢复默认" else "删除", danger = true) {
                val shipped = Scene.DEFAULTS.firstOrNull { it.id == old.id }
                val inUse = prefs.scene.id == old.id
                prefs.scenes = if (shipped != null) prefs.scenes.map { if (it.id == old.id) shipped else it }
                    else prefs.scenes.filter { it.id != old.id }
                if (shipped == null && inUse) prefs.scene = prefs.scenes.first()
                sceneDraft.value = null
            }
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        when {
            old != null && !old.builtin -> TextBtn("删除", danger = true) { d.confirm = true }
            old != null && !old.shipped -> TextBtn("恢复默认") { d.confirm = true }
        }
        Grow()
        TextBtn("取消") { sceneDraft.value = null }
        Btn("保存", primary = true) {
            val (s, err) = Scene.edit(old?.id ?: "u${System.currentTimeMillis()}", d.label, d.background, d.terms, d.termsLang)
            if (s == null) { d.status = "⚠ $err"; return@Btn }
            val list = prefs.scenes
            prefs.scenes = if (list.any { it.id == s.id }) list.map { if (it.id == s.id) s else it } else list + s
            prefs.scene = s
            sceneDraft.value = null
        }
    }
}

/** the running BYOK connection test, so a second click or a new screen does not show a stale result */
private val byokTest = mutableStateOf<ByokTranslator?>(null)
private val byokResult = mutableStateOf<String?>(null)

@Composable
private fun TranslateTab() {
    val running by CaptionService.runningState
    if (running) Note("字幕正在运行：内容类型、结合上文、去掉重复的字、LLM API（切换配置或点保存后）、精修模型从下一句开始生效；智能断句、检查译文（含是否走 Jev）和 Hybrid 开关从下次开始字幕时生效；显示方式马上生效。")
    Group("翻译 LLM API") { Byok(running); ByokAdvanced() }
    Group("会议纪要 LLM API（可选，独立于翻译）") { MinutesLlm() }
    Group("内容") {
        Label("内容类型")
        Scenes()
        SwitchRow("结合上文来翻译", "翻译每句话时，把前面刚说过的几句一起交给翻译参考，帮助它理解人称、指代和省略的内容。参考的句子越多，翻译要处理的文字越多，可能更慢。",
            prefs.contextOn) { prefs.contextOn = it }
        if (prefs.contextOn) {
            Label("参考前面 ${prefs.contextSentences} 句")
            Slider2(prefs.contextSentences.toFloat(), 1f..Pipeline.MAX_PREVIOUS_SENTENCES.toFloat(), Pipeline.MAX_PREVIOUS_SENTENCES - 2) {
                prefs.contextSentences = Math.round(it)
            }
        }
    }
    Group("字幕怎么出现") {
        Seg(listOf(false to "边听边出", true to "说完再出"), prefs.finalOnly) { prefs.finalOnly = it }
        Hint("「边听边出」：一边说一边显示，灰色的字还会修改，说完一句后变成正式字幕。「说完再出」：每句话说完才显示，画面更干净，但会晚一点。字幕上的工具栏也能随时切换。")
        SwitchRow("去掉重复的字", "一句话分段识别时，接口处偶尔会把同一段话识别两遍。打开后自动去掉多出来的那一遍；如果说话人真的重复说了，也可能被去掉。",
            prefs.dedupeJoin) { prefs.dedupeJoin = it }
    }
    Group("语音识别") {
        val qwen3 = Qwen3Asr.available(modelsDir)
        val engines = buildList {
            add(ASR_SENSEVOICE to "SenseVoice（快，239 MB）")
            if (qwen3 || prefs.asrBackend == ASR_QWEN3) add(ASR_QWEN3 to "Qwen3-ASR（更准，约 940 MB）")
        }
        Label("识别引擎")
        Dropdown(engines.map { it.second }, engines.indexOfFirst { it.first == prefs.asrBackend }.coerceAtLeast(0)) {
            prefs.asrBackendSetting = engines[it].first
        }
        if (!qwen3) Hint("Qwen3-ASR 未安装。在仓库目录运行 tools/fetch-qwen3.sh（约 940 MB），重启后这里会多出这个选项。")
        Hint("SenseVoice 快、体积小，适合「边听边出」；Qwen3-ASR 更准但 CPU 上慢得多，建议配「说完再出」。下次开始字幕时生效。")
        val langs = listOf("ja" to "日语", "auto" to "自动（中日英韩粤）", "zh" to "中文", "ko" to "韩语", "yue" to "粤语")
        Label(if (prefs.asrBackend == ASR_QWEN3) "翻译源语言（Qwen3 自动判语种）" else "识别语种")
        Dropdown(langs.map { it.second }, langs.indexOfFirst { it.first == prefs.asrSvLang }.coerceAtLeast(0)) {
            prefs.asrSvLangSetting = langs[it].first
        }
        if (prefs.asrBackend == ASR_QWEN3) {
            Hint("Qwen3 在本版固定自动判语种，不能锁定日语；这个选择只告诉翻译原文是什么语种。")
        } else {
            Hint("直播里的句子只有零点几秒，让模型自己判语种容易把日语听成中文或英文。纯日语场次选「日语」；中日混说才用「自动」。下次开始字幕时生效。")
        }
        val pauses = listOf(200, 300, 350, 500, 800)
        Label("停顿切段")
        Dropdown(pauses.map { "%.2f 秒".format(it / 1000f) }, pauses.indexOf(prefs.endSilenceMs).let { if (it < 0) 2 else it }) {
            prefs.endSilenceSetting = pauses[it]
        }
        val maxes = listOf(3_000, 4_000, 6_000, 8_000, 12_000)
        Label("单句最长")
        Dropdown(maxes.map { "%.1f 秒".format(it / 1000f) }, maxes.indexOf(prefs.maxUtteranceMs).let { if (it < 0) 2 else it }) {
            prefs.maxUtteranceSetting = maxes[it]
        }
        Hint("调小出字更快但句子更碎（太碎识别会变差）；调大句子更完整但更晚出现。下次开始字幕时生效。")
        SwitchRow("智能断句（Jev）", "在停顿处把刚识别的话发给 Jev 免费云端模型，问「这句说完了吗」：没说完就等下一段接上，少把一句话切成两半。关掉只按停顿切。需要联网；被限流时自动改按停顿切。下次开始字幕时生效。",
            prefs.jevOn) { prefs.jevOn = it }
        SwitchRow("本地标点断句（免 key）", "停顿处用刚识别出的文字判断这句说完没有：以逗号、顿号或「けど／から／因为／但是」这类词结尾就再等一段，不联网。Jev 可用时优先问 Jev。下次开始字幕时生效。",
            prefs.localEnds) { prefs.localEnds = it }
        SwitchRow("自动补标点（中英）", "识别结果没有中文标点时，用内置的中英标点模型补一遍，断句和翻译都会更准。模型约 72 MB，只在本机运行。下次开始字幕时生效。",
            prefs.punctuate) { prefs.punctuate = it }
    }
    Group("音频来源（Windows）") {
        val appMode = prefs.captureMode == CAPTURE_APP
        Seg(listOf(false to "默认输出设备", true to "指定应用"), appMode) { on ->
            prefs.setCapture(if (on) CAPTURE_APP else CAPTURE_DEVICE, 0, "")
        }
        if (appMode) {
            if (prefs.capturePid > 0)
                Hint("现在只抓「${prefs.captureApp}」（pid ${prefs.capturePid}）和它子进程的声音，其他应用的声音不会进字幕。应用退出后采集会停止。")
            else Hint("还没有选应用：在下面选一个；没选之前仍按默认输出设备采集。")
        } else Hint("采集默认播放设备上的所有声音。耳机和音箱切换时会自动跟随。")
        var apps by remember { mutableStateOf<List<AudioApp>?>(null) }
        var err by remember { mutableStateOf<String?>(null) }
        var tick by remember { mutableIntStateOf(0) }
        // sysaudio --list blocks (it starts a process): keep it off the UI thread. Only the app mode needs the list;
        // showing it in device mode made clicking an app look like "默认输出设备 jumped to 指定应用".
        LaunchedEffect(appMode, tick) {
            if (!appMode) { apps = null; err = null; return@LaunchedEffect }
            apps = null
            val found = withContext(Dispatchers.IO) { listAudioApps(sysaudioFile) }
            apps = found
            err = if (found.isEmpty()) "没有找到正在使用默认输出设备的应用，或采集程序不可用。先让它播放一点声音，再点刷新。" else null
        }
        if (appMode) {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (apps == null) "正在读取应用列表…" else "找到 ${apps!!.size} 个应用",
                    fontSize = 13.sp, color = C.text2)
                Grow()
                TextBtn("刷新") { tick++ }
            }
            val list = apps.orEmpty()
            if (list.isNotEmpty()) {
                Label("选择要采集的应用")
                Dropdown(list.map { it.label }, list.indexOfFirst { it.pid == prefs.capturePid }) { i ->
                    val a = list[i]
                    prefs.setCapture(CAPTURE_APP, a.pid, a.name)
                }
            } else err?.let { Hint(it, C.err) }
        }
        Hint("列表只显示在默认输出设备上有声音会话的应用；浏览器标签页不能单独采集（整个浏览器算一个应用）。切换后立刻生效。")
    }
    Group("译文检查（可选，需要联网）") {
        Hint("建议只在用 qwen-mt 这类单句翻译模型时才打开：它看不到上下文，容易把否定或转折翻反。用 qwen-flash 这类通用模型时通常不必开——每句会多一次请求，延迟约 +0.4 秒。")
        SwitchRow("检查译文", "每句译文出来后由模型再看一遍：有没有把意思译反、漏了否定、把比喻按字面直译。发现问题就带着提示重新翻译这一句。", prefs.jevCheck) { prefs.jevCheck = it }
        if (prefs.jevCheck) {
            SwitchRow("用 Jev 云端检查（免 key）", "用内置的免费 Jev（OpenCode Zen）检查，不用填模型、地址和 key。被限流或断网时这句译文照常显示，只是不检查。", prefs.jevCheckJev) { prefs.jevCheckJev = it }
        }
        if (prefs.jevCheck && prefs.jevCheckJev) {
            Hint("每句会多一次请求（只发送识别出的文字和译文，不发送声音）；免费服务可能限流。下次开始字幕时生效。")
        }
        if (prefs.jevCheck && !prefs.jevCheckJev) {
            var model by remember { mutableStateOf(prefs.judgeModelSetting) }
            var url by remember { mutableStateOf(prefs.judgeUrlSetting) }
            var key by remember { mutableStateOf("") }
            var err by remember { mutableStateOf<String?>(null) }
            Label("校验模型")
            Field(model, { model = it; err = null }, "例如 qwen-flash")
            Label("校验地址（留空则用翻译那套）")
            Field(url, { url = it; err = null }, "例如 https://dashscope.aliyuncs.com/compatible-mode/v1")
            Label(if (prefs.hasJudgeKey) "校验 API Key：已保存（留空则用翻译的 key）" else "校验 API Key（留空则用翻译的 key）")
            Field(key, { key = it; err = null }, if (prefs.hasJudgeKey) "输入新的 key 来替换" else "在这里粘贴 key", password = true)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                err?.let { Text(it, color = C.err, fontSize = 13.sp) }
                Grow()
                TextBtn("清除 key", enabled = prefs.hasJudgeKey) { if (!prefs.setJudgeKey(null)) err = "没能从钥匙串删掉 key，请再试一次" }
                Btn("保存", primary = true) {
                    val k = key.trim()
                    when {
                        k.isNotEmpty() && !Jev.validKey(k) -> err = "key 里有空格、换行或特殊字符，请重新复制"
                        k.isNotEmpty() && !prefs.setJudgeKey(k) -> err = "key 没能存进钥匙串，请再试一次"
                        else -> { prefs.judgeModelSetting = model; prefs.judgeUrlSetting = url; key = "" }
                    }
                }
            }
            Hint("只发送识别出的文字和译文，不发送声音。下次开始字幕时生效。")
        }
    }
    Group("Hybrid 精修（可选，需要联网）") {
        Hint("定稿先显示快速译文，整句说完后再让模型润色一遍并替换。适合用快速模型出字、好模型修质量；每句会多一次请求。")
        SwitchRow("整句说完后再润色", "快速译文立即上屏；定稿后把原文和初译一起交给精修模型，改好就替换这一句。润色失败或没有变化时保留快速译文。",
            prefs.hybridOn) { prefs.hybridOn = it }
        if (prefs.hybridOn) {
            var model by remember { mutableStateOf(prefs.refineModelSetting) }
            Label("精修模型（留空则用上面的翻译模型）")
            Field(model, { model = it }, "例如 qwen3.7-plus")
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Grow()
                Btn("保存模型", primary = true) { prefs.refineModelSetting = model }
            }
            Hint("精修复用上面的服务地址、API Key 和高级设置。换成别的模型后没测过怎么关闭思考，可能慢一些。" +
                "开关下次开始字幕时生效；模型在运行中改，从下一句起生效。")
        }
    }
}

/**
 * What the LLM API boxes hold but 保存 has not saved yet: address, model, a typed key, "clear the saved key", and the
 * 高级设置 (null: unchanged). All of it is saved by one 保存, so a running session never pairs one service's headers or
 * key with another's address. Outside the composable so switching tabs keeps it.
 */
private class ByokDraft {
    var url by mutableStateOf(prefs.byokUrl)
    var model by mutableStateOf(prefs.byokModel)
    var key by mutableStateOf("")
    var clearKey by mutableStateOf(false)
    var userAgent by mutableStateOf<String?>(null)
    var headers by mutableStateOf<List<Pair<String, String>>?>(null)
}
private val byokDraft = mutableStateOf(ByokDraft())

/** The 高级设置 being edited (null: closed): the User-Agent and the extra headers, as typed. */
private class ByokAdvancedDraft(d: ByokDraft) {
    var userAgent by mutableStateOf(d.userAgent ?: prefs.byokUserAgent)
    var headers by mutableStateOf((d.headers ?: prefs.byokHeaders).ifEmpty { listOf("" to "") })
    var status by mutableStateOf<String?>(null)
}
private val byokAdvanced = mutableStateOf<ByokAdvancedDraft?>(null)

/** 会议纪要 LLM 的独立配置草稿（留空表示沿用翻译 LLM）。 */
private class MinutesLlmDraft {
    var url by mutableStateOf(prefs.minutesUrl)
    var model by mutableStateOf(prefs.minutesModel)
    var key by mutableStateOf("")
    var clearKey by mutableStateOf(false)
    var msg by mutableStateOf<String?>(null)
    var ok by mutableStateOf(false)
}
private val minutesLlmDraft = mutableStateOf(MinutesLlmDraft())

@Composable
private fun MinutesLlm() {
    val d = minutesLlmDraft.value
    val savedKey = prefs.minutesKey
    val independent = prefs.minutesIndependent
    Hint("会议纪要、行动项和复核用这里的 LLM；留空则沿用上面的翻译 LLM。只发送转写文字，不发送声音。")
    Label("会议纪要服务地址（OpenAI 兼容）")
    Field(d.url, { d.url = it; d.msg = null }, "留空 = 沿用翻译 LLM")
    Label("会议纪要模型 ID")
    Field(d.model, { d.model = it; d.msg = null }, "留空 = 沿用翻译 LLM")
    Label(when {
        savedKey != null -> "会议纪要 API Key：已保存（…${savedKey.takeLast(4)}）"
        d.clearKey -> "会议纪要 API Key：保存后清除（不需要 key 的服务可以空着）"
        else -> "会议纪要 API Key：没填（不需要 key 的服务可以空着）"
    })
    Field(d.key, { d.key = it; d.msg = null }, if (savedKey != null) "输入新的 key 来替换" else "在这里粘贴 key", password = true)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        TextBtn("清除独立配置", enabled = independent || d.url.isNotBlank() || d.model.isNotBlank() || d.key.isNotBlank()) {
            if (!prefs.clearMinutesLlm()) { d.msg = "⚠ 清除 key/请求头失败，请再试一次"; d.ok = false }
            else {
                minutesLlmDraft.value = MinutesLlmDraft().also { it.msg = "已清除独立配置，会议纪要沿用翻译 LLM"; it.ok = true }
            }
        }
        Grow()
        TextBtn("清除 key", enabled = savedKey != null) { d.clearKey = true; d.key = ""; d.msg = null }
        Btn("保存", primary = true) {
            val u = d.url.trim(); val m = d.model.trim(); val k = d.key.trim()
            when {
                u.isEmpty() && m.isEmpty() -> {
                    if (!prefs.clearMinutesLlm()) { d.msg = "⚠ 清除独立配置失败，请再试一次"; d.ok = false }
                    else { minutesLlmDraft.value = MinutesLlmDraft().also { it.msg = "已保存：会议纪要沿用翻译 LLM"; it.ok = true } }
                }
                u.isEmpty() || m.isEmpty() -> { d.msg = "⚠ 地址和模型 ID 要一起填；都留空则沿用翻译 LLM"; d.ok = false }
                else -> {
                    val (bad, _) = ByokTranslator.chatUrl(u)
                    when {
                        bad != null -> { d.msg = "⚠ $bad"; d.ok = false }
                        m.any { it.isWhitespace() } -> { d.msg = "⚠ 模型 ID 里不要有空格"; d.ok = false }
                        k.isNotEmpty() && !Jev.validKey(k) -> { d.msg = "⚠ key 里有空格、换行或特殊字符，请重新复制"; d.ok = false }
                        else -> {
                            val keyArg = k.ifEmpty { if (d.clearKey) "" else null }
                            if (!prefs.saveMinutesLlm(u, m, keyArg)) { d.msg = "⚠ key 没能存进加密文件，请再试一次"; d.ok = false }
                            else { minutesLlmDraft.value = MinutesLlmDraft().also { it.msg = "已保存会议纪要 LLM（独立于翻译）"; it.ok = true } }
                        }
                    }
                }
            }
        }
    }
    val shown = d.msg ?: if (independent) "当前：会议纪要使用独立配置 ${prefs.minutesUrl} · ${prefs.minutesModel}" else "当前：会议纪要沿用翻译 LLM"
    Hint(shown, if (d.msg != null && !d.ok) C.err else C.text2)
}

/**
 * 高级设置 of the LLM API: the User-Agent (empty = ours) and extra request headers, one row of two boxes each. 好
 * checks them and puts them in the draft; the LLM API's 保存 saves them with the rest of the service (the headers kept
 * like the key), and a running session takes them from the next sentence.
 */
@Composable
private fun ByokAdvanced() {
    val d = byokAdvanced.value ?: return
    Spacer(Modifier.height(10.dp))
    Text("高级设置", color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    Label("User-Agent")
    Field(d.userAgent, { d.userAgent = it }, ByokTranslator.defaultUserAgent)
    Hint("空着就用 ${ByokTranslator.defaultUserAgent}。有的服务会拦下不认识的 User-Agent，例如 B 站 Index 的免费接口要求填 Index-Translate-Client/1.0。")
    Label("自定义请求头")
    Hint("左边写名字，右边写值，每个请求都会带上。值和 key 一样保存在加密文件里，使用记录里只记名字。")
    d.headers.forEachIndexed { i, (k, v) ->
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Field(k, { n -> d.headers = d.headers.toMutableList().also { it[i] = n to it[i].second } }, "名字") }
            Text(":", color = C.muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 8.dp))
            Box(Modifier.weight(1.4f)) { Field(v, { n -> d.headers = d.headers.toMutableList().also { it[i] = it[i].first to n } }, "值") }
            TextBtn("×") { d.headers = d.headers.toMutableList().also { it.removeAt(i) } }
        }
    }
    TextBtn("+ 加一个") { if (d.headers.size < ByokService.MAX_HEADERS) d.headers = d.headers + ("" to "") }
    d.status?.let { Hint(it, C.err) }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Grow()
        TextBtn("取消") { byokAdvanced.value = null }
        Btn("好", primary = true) {
            val agent = d.userAgent.trim()
            val headers = d.headers.map { it.first.trim() to it.second.trim() }.filter { it.first.isNotEmpty() || it.second.isNotEmpty() }
            val err = ByokService.badAdvanced(agent, headers)
            if (err != null) { d.status = "⚠ $err"; return@Btn }
            byokDraft.value.userAgent = agent; byokDraft.value.headers = headers
            byokAdvanced.value = null
            byokResult.value = "高级设置改好了，点「保存」才会生效。"
        }
    }
}

@Composable
private fun Byok(running: Boolean) {
    val profiles = prefs.byokProfiles
    val active = prefs.byokProfile
    var naming by remember { mutableStateOf<Boolean?>(null) }
    var nameText by remember { mutableStateOf("") }
    var nameErr by remember { mutableStateOf<String?>(null) }
    var confirmDel by remember { mutableStateOf(false) }
    val busy = byokTest.value != null || naming != null || confirmDel
    Label("配置")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Dropdown(profiles.map { it.name }, profiles.indexOfFirst { it.id == active.id }.coerceAtLeast(0), enabled = !busy,
            modifier = Modifier.weight(1f)) {
            if (profiles[it].id != active.id) {
                prefs.useByokProfile(profiles[it])
                byokDraft.value = ByokDraft(); byokAdvanced.value = null
                byokResult.value = "已切换到「${profiles[it].name}」，字幕从下一句开始用这个配置。".takeIf { running && prefs.byokReady }
            }
        }
        Spacer(Modifier.width(8.dp))
        Btn("重命名", enabled = !busy) { byokAdvanced.value = null; naming = true; nameText = active.name; nameErr = null }
        Spacer(Modifier.width(8.dp))
        Btn("新建", enabled = !busy && profiles.size < LlmProfile.MAX_PROFILES) { byokAdvanced.value = null; naming = false; nameText = ""; nameErr = null }
        if (profiles.size > 1) {
            Spacer(Modifier.width(8.dp))
            Btn("删除", danger = true, enabled = !busy) { byokAdvanced.value = null; confirmDel = true }
        }
    }
    fun useBilibili() {
        val p = prefs.byokProfiles.firstOrNull { it.name == BilibiliIndex.PROFILE_NAME }
        if (p == null && prefs.byokProfiles.size >= LlmProfile.MAX_PROFILES) {
            byokResult.value = "⚠ 配置已经有 ${LlmProfile.MAX_PROFILES} 个，先删一个再加。"
            return
        }
        val target = p ?: prefs.addByokProfile(BilibiliIndex.PROFILE_NAME)
        if (target.id != prefs.byokProfile.id) prefs.useByokProfile(target)
        if (!prefs.saveByok(BilibiliIndex.URL, BilibiliIndex.MODEL, "", BilibiliIndex.USER_AGENT, emptyList())) {
            byokResult.value = "⚠ 配置没能存进加密文件，请再试一次。"
            return
        }
        naming = null; confirmDel = false
        byokDraft.value = ByokDraft(); byokAdvanced.value = null
        byokResult.value = "已切换到「${BilibiliIndex.PROFILE_NAME}」：不用填 key，字幕从下一句开始用它翻译。" +
            "这是 B 站公开的免费接口，没有服务保障，可能限流、停用或改规则；不要发送敏感内容。"
    }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Btn("使用 B 站 Index 免费翻译", enabled = !busy) { useBilibili() }
        Spacer(Modifier.width(8.dp))
        Text("无需 key；免费服务没有保障", fontSize = 12.sp, color = C.muted)
    }
    val testing = byokTest.value != null
    naming?.let { rename ->
        Label(if (rename) "重命名配置" else "新建配置")
        Field(nameText, { nameText = it.take(LlmProfile.MAX_NAME); nameErr = null }, "例如 千问、DeepSeek", enabled = !testing)
        nameErr?.let { Hint(it, C.err) }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Grow()
            TextBtn("取消", enabled = !testing) { naming = null }
            Btn("确定", primary = true, enabled = !testing) {
                val (ok, e) = LlmProfile.name(nameText, profiles, self = active.id.takeIf { rename })
                if (ok == null) { nameErr = "⚠ $e"; return@Btn }
                if (rename) prefs.renameByokProfile(active, ok) else {
                    prefs.addByokProfile(ok)
                    byokDraft.value = ByokDraft(); byokAdvanced.value = null; byokResult.value = null
                }
                naming = null
            }
        }
    }
    if (confirmDel) {
        Spacer(Modifier.height(8.dp))
        Note("删除「${active.name}」？这个配置里的服务地址、模型 ID、API Key 和高级设置都会删掉。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Grow()
            TextBtn("取消", enabled = !testing) { confirmDel = false }
            Btn("删除", danger = true, enabled = !testing) {
                confirmDel = false
                if (!prefs.deleteByokProfile(active)) {
                    byokResult.value = "⚠ key 或请求头没能从加密文件删掉，请再试一次；钥匙串要求授权时请选「允许」。"
                    return@Btn
                }
                byokDraft.value = ByokDraft(); byokAdvanced.value = null
                byokResult.value = "已切换到「${prefs.byokProfile.name}」，字幕从下一句开始用这个配置。".takeIf { running && prefs.byokReady }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    Hint("填一个 OpenAI 兼容接口的 LLM 服务来翻译字幕，只发送识别出的文字，不发送声音。\n模型要求：必须能关闭思考（深度思考 / reasoning），否则每句都要等很久；尽量选回复速度快的模型，字幕才跟得上。")
    val d = byokDraft.value
    val saved = prefs.byokKey?.takeUnless { d.clearKey }
    var msg by byokResult
    Label("服务地址（OpenAI 兼容）")
    Field(d.url, { d.url = it }, "例如 https://api.deepseek.com，结尾有没有 /v1 都可以", enabled = !busy)
    Label("模型 ID")
    Field(d.model, { d.model = it }, "例如 deepseek-chat", enabled = !busy)
    Label(when {
        saved != null -> "API Key：已保存（…${saved.takeLast(4)}）"
        d.clearKey -> "API Key：保存后清除（不需要 key 的服务可以空着）"
        else -> "API Key：没填（不需要 key 的服务可以空着）"
    })
    Field(d.key, { d.key = it }, if (saved != null) "输入新的 key 来替换" else "在这里粘贴 key", password = true, enabled = !busy)
    // save what is in the boxes; null when something is wrong (and says what)
    fun save(): String? {
        val u = d.url.trim(); val m = d.model.trim(); val k = d.key.trim()
        val (bad, _) = ByokTranslator.chatUrl(u)
        when {
            bad != null -> { msg = "⚠ $bad"; return null }
            m.isEmpty() -> { msg = "⚠ 还没填模型 ID"; return null }
            m.any { it.isWhitespace() } -> { msg = "⚠ 模型 ID 里不要有空格"; return null }
            k.isNotEmpty() && !Jev.validKey(k) -> { msg = "⚠ key 里有空格、换行或特殊字符，请重新复制"; return null }
        }
        // one edit; a running session switches to the saved service from the next sentence, as one change
        if (!prefs.saveByok(u, m, k.ifEmpty { if (d.clearKey) "" else null }, d.userAgent, d.headers)) {
            msg = "⚠ key 或请求头没能存进加密文件，请再试一次；钥匙串要求授权时请选「允许」。"; return null
        }
        byokDraft.value = ByokDraft()
        return ByokTranslator.chatUrl(u).second
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val extra = listOfNotNull((d.userAgent ?: prefs.byokUserAgent).ifEmpty { null }?.let { "自定义 User-Agent" },
            (d.headers ?: prefs.byokHeaders).size.takeIf { it > 0 }?.let { "$it 个请求头" },
            "未保存".takeIf { d.userAgent != null || d.headers != null }).joinToString("、")
        TextBtn("高级设置" + if (extra.isEmpty()) "" else "（$extra）", enabled = !busy && byokAdvanced.value == null) { byokAdvanced.value = ByokAdvancedDraft(d) }
        Grow()
        // running: "保存" switches the session from the next sentence (it tests a new model itself), so no test
        // (two probes would bill twice); clearing the key is a draft change like the rest, saved by 保存
        TextBtn("清除 key", enabled = saved != null && !busy) { d.clearKey = true; d.key = "" }
        Btn("保存", enabled = !busy) {
            if (save() != null) msg = if (running) "已保存，字幕从下一句开始用新的设置；第一次用这个模型时会先自动测试怎样关闭思考。" else null
        }
        Btn(if (testing) "测试中…" else "测试连接", primary = true, enabled = !running && !busy) {
            val chatUrl = save() ?: return@Btn
            val m = prefs.byokModel; val service = prefs.byokService() ?: return@Btn
            val t = ByokTranslator(service, byokSystem(prefs.scene, prefs.sourceLang, prefs.targetLang), null,
                maxTokens = mtMaxTokens(prefs.targetLang))
            byokTest.value = t; msg = null
            Thread {
                val steps = mutableListOf<ByokTranslator.Step>()
                val v = t.probe(steps)
                java.awt.EventQueue.invokeLater {
                    if (byokTest.value !== t) return@invokeLater // cancelled (captions started)
                    byokTest.value = null
                    val ok = steps.firstOrNull { it.variant === v }?.result
                    val none = v == null && t.exhausted(steps)
                    when {
                        v != null -> prefs.setByokVariant(chatUrl, m, v.name)
                        none -> prefs.setByokVariant(chatUrl, m, ByokTranslator.NONE_WORKED)
                    }
                    byokResult.value = when {
                        ok != null -> "✓ 可以用。参数：${v!!.label}（这次没检测到思考，已记住）；收到第一个字 ${ok.firstContentMs ?: "?"} ms" +
                            (if ((ok.firstContentMs ?: 0) > FIRST_CONTENT_MS) "（超过 ${FIRST_CONTENT_MS / 1000} 秒，翻译时这句会判为失败）" else "") + "。\n测试译文：${ok.text.take(60)}"
                        none -> "⚠ 连得上，但试过的 ${steps.size} 种参数都没能关掉思考，翻译可能很慢或经常失败。仍然可以使用。"
                        else -> "✗ 不能用：${steps.lastOrNull()?.result?.let { ByokTranslator.why(it) } ?: "没有回应"}"
                    }
                }
            }.apply { isDaemon = true }.start()
        }
    }
    val chat = ByokTranslator.chatUrl(prefs.byokUrl).second
    val known = chat?.let { prefs.byokVariant(it, prefs.byokModel) }
    Hint(msg ?: when {
        testing -> "正在依次尝试关闭思考的参数（最多 ${ByokTranslator.THINKING_OFF.size} 次，每次最多 8 秒，每次都会计费）…"
        chat == null || prefs.byokModel.isEmpty() -> "填好地址、模型 ID 和 key 后点「测试连接」。第一次使用时会依次试最多 ${ByokTranslator.THINKING_OFF.size} 种关闭思考的参数（每种是一次计费请求），找到没检测到思考的就记住。"
        known == ByokTranslator.NONE_WORKED -> "⚠ 上次测试：已知的参数都关不掉这个模型的思考，翻译可能很慢。仍然可以使用。"
        known != null -> "上次测试可用（用的参数：${ByokTranslator.variant(known)?.label}，那次没检测到思考）。实际请求地址：$chat"
        else -> "还没测试，第一次开始字幕时会自动测。实际请求地址：$chat"
    })
}

// ---- 页面 --------------------------------------------------------------------------------------------------

@Composable
private fun PageTab() {
    Group("页面颜色") {
        Hint("这个窗口用白天还是夜间颜色。不影响悬浮字幕，字幕颜色在「字幕」里选。")
        Seg(listOf("system" to "跟随系统", "light" to "白天", "dark" to "夜间"), prefs.theme) { prefs.theme = it }
    }
}

// ---- 记录 --------------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MeetingsSection() {
    val store = remember { meetingStore() }
    var tick by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    var workPct by remember { mutableStateOf<Int?>(null) }
    var workStage by remember { mutableStateOf("") }
    val vpStore = remember { voiceprintStore() }
    LaunchedEffect(Unit) { while (true) { delay(3_000); tick++ } }
    val meetings = remember(tick) { store.list() }
    val rec = selected?.let { id -> meetings.firstOrNull { it.id == id } } ?: meetings.firstOrNull()
    var recut by remember(rec?.id) { mutableStateOf(false) }
    val hasRecut = rec?.recutLines != null
    val activeLines = rec?.linesFor(recut && hasRecut) ?: emptyList()
    val diarReady = remember(tick) { OptionalModels.diarizationInstalled() }
    val whisperReady = remember(tick) { OptionalModels.whisperInstalled() }
    val stageLabel: (String) -> String = { s ->
        when (s) {
            "segmentation" -> "分析录音"
            "features" -> "准备声纹特征"
            "embedding" -> "提取声纹"
            "clustering" -> "聚类说话人"
            "reconstruction" -> "整理发言片段"
            "done" -> "完成"
            else -> s
        }
    }

    Group("会议记录（录音、转写、纪要）") {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn("导入录音…", primary = true, enabled = busy == null) {
                val chooser = JFileChooser().apply {
                    dialogTitle = "导入录音（WAV / MP3 可直接；M4A/FLAC/OGG 需要 ffmpeg）"
                    fileFilter = FileNameExtensionFilter("音频 (*.wav, *.mp3, *.m4a, *.flac, *.ogg)",
                        "wav", "mp3", "m4a", "flac", "ogg")
                }
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    val file = chooser.selectedFile
                    busy = "正在导入 ${file.name}"; err = null; msg = null; workPct = 0; workStage = "准备中"
                    Thread({
                        runCatching {
                            var r = importAudioMeeting(file, store, prefs) { stage, pct ->
                                java.awt.EventQueue.invokeLater { workStage = stage; workPct = pct * 10 }
                            }
                            autoProcessMeeting(r, store, prefs) { stage, pct ->
                                java.awt.EventQueue.invokeLater { workStage = stage; workPct = pct * 10 }
                            }
                        }
                            .onSuccess { r -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; workStage = ""; selected = r.id; tick++
                                msg = "已导入：${r.title}（${r.lines.size} 句）"
                            } }
                            .onFailure { e -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; workStage = ""
                                err = "导入失败：${e.message ?: e.javaClass.simpleName}"
                            } }
                    }, "jpsub-import").start()
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(if (busy != null) busy + (workPct?.let { " ${it / 10}%" } ?: "") +
                (if (workStage.isNotEmpty() && workPct != null) " · $workStage" else "") else "共 ${meetings.size} 条会议",
                fontSize = 13.sp, color = C.text2)
            Grow()
            TextBtn("刷新") { tick++ }
        }
        if (busy != null && workPct != null) {
            Hint("$busy${if (workStage.isNotEmpty()) " · $workStage" else ""} · ${workPct!! / 10}%（处理中，请稍候）", C.muted)
        }
        Hint("每次开始字幕可自动保存一条会议记录，并录下 16 kHz 单声道 WAV；也可以导入已有录音，按当前识别/翻译/场景设置离线转写。录音保存在本机，删除会议会一并删除录音。")
        SwitchRow("保存每次字幕为会议记录", "停止字幕后写入本机会议历史（标题、时间、逐句原文和译文）。", prefs.saveMeetings) { prefs.saveMeetings = it }
        SwitchRow("同时保存录音（WAV）", "把这次采集到的系统声音存成 16 kHz 单声道 WAV，方便回听和导入。1 小时约 115 MB。", prefs.saveMeetingAudio) { prefs.saveMeetingAudio = it }
        SwitchRow("识别后自动区分说话人", "导入录音或停止字幕保存会议后，如果已安装说话人分离组件，自动标记说话人并匹配本机声纹（默认开启；未安装组件时自动跳过）。", prefs.autoDiarize) { prefs.autoDiarize = it }
        SwitchRow("识别后自动 Whisper 精修", "导入录音或停止字幕保存会议后，如果已安装 Whisper 组件，自动精修并挂到字幕上（默认开启；NVIDIA CUDA 版快很多，未安装组件时跳过）。", prefs.autoRefine) { prefs.autoRefine = it }
        SwitchRow("停止后自动生成纪要", "停止字幕并保存会议后，用「会议纪要 LLM」自动生成结构化纪要；会多一次模型请求。", prefs.autoMinutes) { prefs.autoMinutes = it }
        SwitchRow("纪要生成后自动复核", "用独立提示让 LLM 复核每条结论是否能被转写支持，不支持的会加「复核」标记；会多一次模型请求。", prefs.verifyMinutes) { prefs.verifyMinutes = it }
        err?.let { Hint(it, C.err) }
        msg?.let { Hint(it, C.ok) }

        if (meetings.isEmpty()) {
            Hint("还没有会议记录。开始一次字幕（或点「导入录音」）后，会议会保存在这里。")
            return@Group
        }
        Divider()
        Column(Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
            for (m in meetings) {
                val sel = m.id == rec?.id
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).background(
                    if (sel) C.segTrack else Color.Transparent, RoundedCornerShape(6.dp))
                    .clickable { selected = m.id }.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.title, fontSize = 14.sp, color = C.text, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                        Text("${m.startedAt} · ${TranscriptExport.duration(m.durationMs)} · ${m.lines.size} 句" +
                            (if (m.audioFile != null) " · 有录音" else "") +
                            (if (m.recutLines != null) " · 有精切" else "") +
                            (if (m.diarizedAt != null) " · 有说话人" else "") +
                            (if (m.refineAt != null) " · 有精修" else "") +
                            (if (m.minutes != null) " · 有纪要" else "") +
                            (if (m.imported) " · 导入" else ""), fontSize = 12.sp, color = C.muted)
                    }
                    if (confirmDelete == m.id) {
                        TextBtn("取消") { confirmDelete = null }
                        TextBtn("确认删除", danger = true) {
                            store.delete(m.id); confirmDelete = null
                            if (selected == m.id) selected = null
                            tick++; msg = "已删除会议"; err = null
                        }
                    } else TextBtn("删除", danger = true) { confirmDelete = m.id }
                }
            }
        }
        if (rec != null) {
            Divider()
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(rec.title, fontSize = 16.sp, color = C.text, fontWeight = FontWeight.SemiBold)
                    Text("${rec.startedAt} · ${TranscriptExport.duration(rec.durationMs)} · ${rec.sourceLang} → ${rec.targetLang} · ${rec.engine}" +
                        (rec.recutAt?.let { " · 精切 $it" } ?: "") +
                        (rec.diarizedAt?.let { " · 说话人 $it" } ?: "") +
                        (rec.refineAt?.let { " · 精修 $it" } ?: ""),
                        fontSize = 12.sp, color = C.muted)
                }
                if (rec.audioFile != null) TextBtn("播放录音") {
                    val f = store.audioFile(rec)
                    if (f == null) err = "找不到这条会议的录音文件" else runCatching { Desktop.getDesktop().open(f) }
                        .onFailure { err = "打不开录音：${it.message ?: it.javaClass.simpleName}" }
                }
                TextBtn("导出转写…") {
                    val format = prefs.exportFormat
                    val meta = TranscriptMeta(rec.title, rec.startedAt, maxOf(rec.durationMs, activeLines.lastOrNull()?.endMs ?: 0),
                        rec.sourceLang, rec.targetLang, rec.scene, rec.engine)
                    val lines = activeLines.map { TranscriptLine(it.id, it.startMs, it.endMs, it.refined ?: it.source, it.target) }
                    val body = TranscriptExport.format(format, meta, lines, TranscriptOptions(
                        includeSource = prefs.exportSource, includeTimestamps = prefs.exportTimestamps, includeMeta = prefs.exportMeta))
                    val chooser = JFileChooser().apply {
                        dialogTitle = "导出转写"
                        fileFilter = FileNameExtensionFilter("${format.label} (*.${format.extension})", format.extension)
                        selectedFile = File("${rec.title.replace(Regex("[\\\\/:*?\"<>|]"), "_")}.${format.extension}")
                    }
                    if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                        var f = chooser.selectedFile
                        if (!f.name.lowercase().endsWith(".${format.extension}")) f = File(f.parentFile, f.name + ".${format.extension}")
                        runCatching { f.writeText(body, Charsets.UTF_8) }.onSuccess { msg = "已导出：${f.path}" }
                            .onFailure { e -> err = "导出失败：${e.message}" }
                    }
                }
                Btn("生成纪要", primary = true, enabled = busy == null && activeLines.isNotEmpty()) {
                    busy = "正在生成纪要…"; err = null; msg = null
                    Thread({
                        runCatching { generateMinutesForRecord(rec, store, prefs, useRecut = recut && hasRecut) }
                            .onSuccess { java.awt.EventQueue.invokeLater {
                                busy = null; tick++; msg = "纪要已生成"
                            } }
                            .onFailure { e -> java.awt.EventQueue.invokeLater {
                                busy = null; err = "纪要生成失败：${e.message ?: e.javaClass.simpleName}"
                            } }
                    }, "jpsub-minutes").start()
                }
                if (rec.minutes != null) {
                    Spacer(Modifier.width(6.dp))
                    TextBtn("导出纪要…") {
                        val chooser = JFileChooser().apply {
                            dialogTitle = "导出会议纪要"
                            selectedFile = File("会议纪要-${rec.title.replace(Regex("[\\\\/:*?\"<>|]"), "_")}.md")
                        }
                        if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                            var f = chooser.selectedFile
                            if (!f.name.lowercase().endsWith(".md")) f = File(f.parentFile, f.name + ".md")
                            runCatching { f.writeText(rec.minutes!!, Charsets.UTF_8) }
                                .onSuccess { msg = "已导出：${f.path}" }
                                .onFailure { e -> err = "导出失败：${e.message}" }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (rec.audioFile != null) TextBtn("重新转写（精切）", enabled = busy == null) {
                    busy = "正在重新转写（精切）…"; err = null; msg = null; workPct = 0; workStage = "准备中"
                    Thread({
                        runCatching {
                            retranscribeMeeting(rec, store, prefs) { stage, pct ->
                                java.awt.EventQueue.invokeLater { workStage = stage; workPct = pct * 10 }
                            }
                        }
                            .onSuccess { r -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; workStage = ""; recut = true; tick++
                                msg = "精切转写完成：${r.recutLines?.size ?: 0} 句（已切到精切版）"
                            } }
                            .onFailure { e -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; workStage = ""
                                err = "重新转写失败：${e.message ?: e.javaClass.simpleName}"
                            } }
                    }, "jpsub-recut").start()
                }
                TextBtn("重新翻译", enabled = busy == null && activeLines.isNotEmpty()) {
                    val useRecut = recut && hasRecut
                    busy = "正在重新翻译…"; err = null; msg = null; workPct = null
                    Thread({
                        runCatching { retranslateMeeting(rec, store, prefs, useRecut = useRecut) }
                            .onSuccess { r ->
                                val n = r.linesFor(useRecut).size
                                java.awt.EventQueue.invokeLater {
                                    busy = null; tick++; msg = "重新翻译完成：$n 句"
                                }
                            }
                            .onFailure { e -> java.awt.EventQueue.invokeLater {
                                busy = null; err = "重新翻译失败：${e.message ?: e.javaClass.simpleName}"
                            } }
                    }, "jpsub-retranslate").start()
                }
                TextBtn("区分说话人", enabled = busy == null && rec.audioFile != null && diarReady && activeLines.isNotEmpty()) {
                    val useRecut = recut && hasRecut
                    busy = "正在分离说话人…"; err = null; msg = null; workPct = 0; workStage = "分析录音"
                    Thread({
                        runCatching {
                            diarizeMeeting(rec, store, useRecut, vpStore) { p, stage ->
                                java.awt.EventQueue.invokeLater { workPct = p; workStage = stageLabel(stage) }
                            }
                        }
                            .onSuccess { r -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; workStage = ""; tick++
                                val labelled = r.linesFor(useRecut).count { it.speaker != null }
                                msg = "说话人分离完成：$labelled 句有标签，${r.speakerNames.size} 位已命名"
                            } }
                            .onFailure { e -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; err = "说话人分离失败：${e.message ?: e.javaClass.simpleName}"
                            } }
                    }, "jpsub-diarize").start()
                }
                TextBtn("Whisper 精修", enabled = busy == null && rec.audioFile != null && whisperReady && activeLines.isNotEmpty()) {
                    val useRecut = recut && hasRecut
                    busy = "正在 Whisper 精修…"; err = null; msg = null; workPct = 0; workStage = ""
                    Thread({
                        runCatching { refineMeetingWithWhisper(rec, store, useRecut) { p ->
                            java.awt.EventQueue.invokeLater { workPct = p }
                        } }
                            .onSuccess { (r, changed) -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; tick++
                                msg = "Whisper 精修完成：$changed 句有改进（${r.refineEngine}）"
                            } }
                            .onFailure { e -> java.awt.EventQueue.invokeLater {
                                busy = null; workPct = null; err = "Whisper 精修失败：${e.message ?: e.javaClass.simpleName}"
                            } }
                    }, "jpsub-whisper").start()
                }
            }
            if (hasRecut) {
                Seg(listOf(false to "原版（${rec.lines.size} 句）", true to "精切（${rec.recutLines?.size ?: 0} 句）"),
                    recut && hasRecut) { recut = it }
            }
            if (rec.recutEngine != null) {
                Hint("精切版：${rec.recutEngine} · ${rec.recutAt ?: ""}", C.muted)
            }
            if (rec.audioFile != null) {
                val missing = buildList {
                    if (!diarReady) add("说话人分离 + 声纹")
                    if (!whisperReady) add("Whisper 精修")
                }
                if (missing.isNotEmpty()) Hint("未安装：${missing.joinToString("、")}。在下方「可选模型」里按需下载。", C.muted)
            }
            val speakers = activeLines.mapNotNull { it.speaker }.distinct().sorted()
            if (speakers.isNotEmpty()) {
                Text("说话人（点名字可改名；存声纹后下次自动匹配）", fontSize = 12.sp, color = C.muted,
                    modifier = Modifier.padding(top = 4.dp))
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (sp in speakers) {
                        TextBtn(rec.speakerLabel(sp)) {
                            val input = JOptionPane.showInputDialog(null, "给说话人 $sp 取个名字（留空恢复默认）", rec.speakerLabel(sp))
                                ?: return@TextBtn
                            runCatching { renameSpeaker(rec, store, sp, input) }
                                .onSuccess { r -> tick++; msg = "已改名为：${r.speakerLabel(sp)}" }
                                .onFailure { e -> err = "改名失败：${e.message ?: e.javaClass.simpleName}" }
                        }
                        TextBtn("存声纹", enabled = busy == null && rec.audioFile != null) {
                            val name = rec.speakerLabel(sp)
                            val useRecut = recut && hasRecut
                            busy = "正在登记声纹…"; err = null; msg = null; workPct = null
                            Thread({
                                runCatching { enrollSpeakerVoiceprint(rec, store, vpStore, sp, name, useRecut) }
                                    .onSuccess { p -> java.awt.EventQueue.invokeLater {
                                        busy = null; tick++
                                        msg = "已保存声纹：${p.name}（${p.templates.size} 条模板）"
                                    } }
                                    .onFailure { e -> java.awt.EventQueue.invokeLater {
                                        busy = null; err = "登记声纹失败：${e.message ?: e.javaClass.simpleName}"
                                    } }
                            }, "jpsub-voiceprint").start()
                        }
                    }
                }
                Hint("${speakers.size} 位说话人 · ${rec.diarizeEngine ?: ""} · 已标签 ${activeLines.count { it.speaker != null }}/${activeLines.size} 句", C.muted)
            }
            if (activeLines.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = 190.dp).verticalScroll(rememberScrollState())) {
                    for (l in activeLines) {
                        val speakerPrefix = l.speaker?.let { "[${rec.speakerLabel(it)}] " } ?: ""
                        val text = l.target.ifBlank { l.refined ?: l.source }
                        Text("[${TranscriptExport.clock(l.startMs)}] $speakerPrefix${text.replace('\n', ' ')}", fontSize = 13.sp,
                            color = C.text2, lineHeight = 18.sp)
                        val refined = l.refined
                        if (refined != null && refined != l.source)
                            Text("    Whisper：${refined.replace('\n', ' ')}", fontSize = 11.sp, color = C.ok, lineHeight = 15.sp)
                        if (l.target.isNotBlank() && l.source.isNotBlank() && l.source != l.target)
                            Text("    ${l.source.replace('\n', ' ')}", fontSize = 11.sp, color = C.muted, lineHeight = 15.sp)
                    }
                }
            }
            rec.minutes?.let { md ->
                Text("纪要" + (rec.minutesAt?.let { " · $it" } ?: ""), fontSize = 14.sp, color = C.text,
                    fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                Text(md, fontSize = 13.sp, color = C.text2, lineHeight = 20.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(max = 260.dp).verticalScroll(rememberScrollState()))
            }
        }
    }
}

@Composable
private fun OptionalModelsSection() {
    var busy by remember { mutableStateOf<String?>(null) }
    var label by remember { mutableStateOf("") }
    var pct by remember { mutableStateOf<Int?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var err by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    val diarReady = remember(tick) { OptionalModels.diarizationInstalled() }
    val whisperCpuReady = remember(tick) { OptionalModels.whisperCpuInstalled() }
    val whisperCudaReady = remember(tick) { OptionalModels.whisperCudaInstalled() }
    val modelRoot = remember(tick) { OptionalModels.root }
    val onSystemDrive = remember(tick, modelRoot) { OptionalModels.isOnSystemDrive(modelRoot) }
    Group("可选模型（按需下载，不随安装包）") {
        Hint("说话人分离/声纹和 Whisper 精修需要再下载运行库与模型，默认存到应用旁边的 optional-models 目录，不放进 C 盘，也不随安装包分发；可在下面更改保存位置。", C.muted)
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("保存位置：${modelRoot.path}", fontSize = 13.sp, color = C.text2)
                if (onSystemDrive) Text("当前在 C 盘：请先点「更改位置」选其他盘再下载。", fontSize = 12.sp, color = C.err)
            }
            TextBtn("更改位置…", enabled = busy == null) {
                val chooser = JFileChooser().apply {
                    dialogTitle = "选择可选模型保存文件夹（不要选 C 盘）"
                    fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                    currentDirectory = (modelRoot.parentFile ?: modelRoot).takeIf { it.isDirectory }
                }
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    val dir = chooser.selectedFile
                    if (OptionalModels.isOnSystemDrive(dir)) {
                        err = "不要放在 C 盘，请选其他盘的文件夹"; msg = null
                    } else {
                        prefs.optionalModelsDirSetting = dir.path
                        err = null; msg = "保存位置已改为：${dir.path}（已有组件请移动过去或重新下载）"; tick++
                    }
                }
            }
            if (prefs.optionalModelsDirSetting.isNotBlank()) TextBtn("恢复默认") {
                prefs.optionalModelsDirSetting = ""
                err = null; msg = "已恢复默认保存位置：${OptionalModels.root.path}"; tick++
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("说话人分离 + 声纹", fontSize = 15.sp, color = C.text, fontWeight = FontWeight.Medium)
                Text(
                    if (diarReady) "已安装：${OptionalModels.diarRoot.path}"
                    else "约 180 MB · Node + ONNX Runtime + pyannote community-1 + WeSpeaker ResNet34",
                    fontSize = 12.sp, color = C.muted,
                )
            }
            if (diarReady) Text("已安装", color = C.ok, fontSize = 13.sp)
            else Btn("下载", enabled = busy == null && !onSystemDrive) {
                busy = "正在下载说话人分离组件"; label = ""; pct = null; err = null; msg = null
                Thread({
                    runCatching {
                        OptionalModels.installDiarization { l, received, total ->
                            val p = if (total > 0) ((received * 100) / total).toInt().coerceIn(0, 100) else null
                            java.awt.EventQueue.invokeLater { label = l; pct = p }
                        }
                    }.onSuccess { java.awt.EventQueue.invokeLater {
                        busy = null; label = ""; pct = null; tick++; msg = "说话人分离 + 声纹组件已安装"
                    } }.onFailure { e -> java.awt.EventQueue.invokeLater {
                        busy = null; pct = null; err = "说话人分离组件下载失败：${e.message ?: e.javaClass.simpleName}"
                    } }
                }, "jpsub-download-diar").start()
            }
        }
        Divider()
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Whisper 精修", fontSize = 15.sp, color = C.text, fontWeight = FontWeight.Medium)
                Text(
                    when {
                        whisperCudaReady -> "已安装 CUDA 版：${OptionalModels.whisperCudaExe.path}（使用 NVIDIA GPU）"
                        whisperCpuReady -> "已安装 CPU 版：${OptionalModels.whisperExe.path}"
                        else -> "CPU 版约 600 MB；有 NVIDIA 显卡可选 CUDA 版（约 1.3 GB，1 小时录音约 1～2 分钟）"
                    },
                    fontSize = 12.sp, color = C.muted,
                )
            }
            if (whisperCudaReady) Text("CUDA 已安装", color = C.ok, fontSize = 13.sp)
            else if (whisperCpuReady) Text("CPU 已安装", color = C.ok, fontSize = 13.sp)
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!whisperCpuReady) Btn("下载 CPU 版（约 600 MB）", enabled = busy == null && !onSystemDrive) {
                busy = "正在下载 Whisper CPU 版"; label = ""; pct = null; err = null; msg = null
                Thread({
                    runCatching {
                        OptionalModels.installWhisper({ l, received, total ->
                            val p = if (total > 0) ((received * 100) / total).toInt().coerceIn(0, 100) else null
                            java.awt.EventQueue.invokeLater { label = l; pct = p }
                        }, cuda = false)
                    }.onSuccess { java.awt.EventQueue.invokeLater {
                        busy = null; label = ""; pct = null; tick++; msg = "Whisper CPU 版已安装"
                    } }.onFailure { e -> java.awt.EventQueue.invokeLater {
                        busy = null; pct = null; err = "Whisper 组件下载失败：${e.message ?: e.javaClass.simpleName}"
                    } }
                }, "jpsub-download-whisper-cpu").start()
            }
            if (!whisperCudaReady) {
                if (!whisperCpuReady) Spacer(Modifier.width(6.dp))
                Btn("下载 NVIDIA GPU 版（约 1.3 GB）", enabled = busy == null && !onSystemDrive) {
                    busy = "正在下载 Whisper CUDA 版"; label = ""; pct = null; err = null; msg = null
                    Thread({
                        runCatching {
                            OptionalModels.installWhisper({ l, received, total ->
                                val p = if (total > 0) ((received * 100) / total).toInt().coerceIn(0, 100) else null
                                java.awt.EventQueue.invokeLater { label = l; pct = p }
                            }, cuda = true)
                        }.onSuccess { java.awt.EventQueue.invokeLater {
                            busy = null; label = ""; pct = null; tick++; msg = "Whisper CUDA 版已安装（需要 NVIDIA 显卡）"
                        } }.onFailure { e -> java.awt.EventQueue.invokeLater {
                            busy = null; pct = null; err = "Whisper CUDA 组件下载失败：${e.message ?: e.javaClass.simpleName}"
                        } }
                    }, "jpsub-download-whisper-cuda").start()
                }
            }
        }
        Hint("CUDA 版使用 whisper.cpp 的 NVIDIA CUDA 12 构建，实测 RTX 3060 Ti 上 9.5 分钟录音约 12 秒（CPU 约 3 分钟）；下载包约 701 MB + 574 MB 模型，解压后约 1.3 GB。", C.muted)
        if (busy != null) Hint("$busy${if (label.isNotEmpty()) " · $label" else ""}${pct?.let { " · $it%" } ?: ""}", C.muted)
        err?.let { Hint(it, C.err) }
        msg?.let { Hint(it, C.ok) }
    }
}

@Composable
private fun VoiceprintsSection() {
    val store = remember { voiceprintStore() }
    var tick by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { while (true) { delay(3_000); tick++ } }
    val profiles = remember(tick) { store.list() }
    Group("本机声纹") {
        if (profiles.isEmpty()) {
            Hint("还没有声纹档案。在会议记录里「区分说话人」后，点说话人旁边的「存声纹」即可登记；声纹只保存在本机，不上传。", C.muted)
            return@Group
        }
        Hint("共 ${profiles.size} 个声纹档案，保存在本机（${store.file.path}），不会上传。", C.muted)
        for (p in profiles) {
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${p.name} · ${p.templates.size} 条模板", fontSize = 13.sp, color = C.text2, modifier = Modifier.weight(1f))
                if (confirm == p.id) {
                    TextBtn("取消") { confirm = null }
                    TextBtn("确认删除", danger = true) {
                        store.remove(p.id); confirm = null; tick++; msg = "已删除声纹：${p.name}"
                    }
                } else TextBtn("删除", danger = true) { confirm = p.id }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            msg?.let { Text(it, fontSize = 12.sp, color = C.ok, modifier = Modifier.weight(1f)) }
            if (confirmAll) {
                TextBtn("取消") { confirmAll = false }
                TextBtn("确认清空", danger = true) {
                    store.clear(); confirmAll = false; tick++; msg = "已清空全部声纹"
                }
            } else TextBtn("清空全部声纹", danger = true) { confirmAll = true }
        }
    }
}

@Composable
private fun LogsTab() {
    var tick by remember { mutableIntStateOf(0) } // relists after a change, and every few seconds (a session may end)
    LaunchedEffect(Unit) { while (true) { delay(3_000); tick++ } }
    tick.let { }
    MeetingsSection()
    OptionalModelsSection()
    VoiceprintsSection()
    Group("导出会议记录") {
        val paused by CaptionService.pausedState
        val sessions = MeetingTranscript.sessions()
        if (sessions.isEmpty()) {
            Hint("还没有字幕记录。每次开始字幕会记一段，停止后再开始就是新的一段（暂停再继续仍算同一段）；说完的句子会随时记在这里，结束或进行中都可以导出。")
        } else {
            var picked by remember { mutableStateOf<Long?>(null) }
            // the newest segment, unless the user picked an older one from the list
            val snap = picked?.let { id -> sessions.firstOrNull { it.id == id } } ?: sessions.last()
            if (sessions.size > 1) {
                Label("会议记录")
                val labels = sessions.mapIndexed { i, s ->
                    "第 ${i + 1} 段 · " + s.startedAt.format(SEGMENT_TIME) + " · " + s.lines.size + " 句" +
                        if (s.active) (if (paused) " · 暂停中" else " · 记录中") else ""
                }
                Dropdown(labels, sessions.indexOfFirst { it.id == snap.id }.coerceAtLeast(0)) { picked = sessions[it].id }
            }
            var title by remember(snap.id) { mutableStateOf(snap.suggestedTitle) }
            var exportMsg by remember(snap.id) { mutableStateOf<String?>(null) }
            var exported by remember(snap.id) { mutableStateOf<File?>(null) }
            val formats = TranscriptFormat.entries
            Text((if (!snap.active) "这一段已结束" else if (paused) "这一段暂停中，继续后接着记录" else "这一段还在记录") + " · " +
                snap.startedAt.format(EXPORT_TIME) + " · " + TranscriptExport.duration(snap.durationMs) + " · " + snap.lines.size + " 句",
                fontSize = 14.sp)
            Label("会议标题")
            Field(title, { title = it.take(80) }, "会议标题")
            Label("格式")
            Dropdown(formats.map { it.label }, formats.indexOf(prefs.exportFormat)) { prefs.exportFormat = formats[it] }
            SwitchRow("包含原文", "每句译文下面附上识别出的原文。", prefs.exportSource) { prefs.exportSource = it }
            Divider()
            SwitchRow("包含时间", "Markdown 和纯文本里显示每句开始的时间；SRT、VTT 和 JSON 总是带时间。",
                prefs.exportTimestamps) { prefs.exportTimestamps = it }
            Divider()
            SwitchRow("包含会议信息", "标题、日期、时长、语言、场景和引擎；SRT 不含这些。",
                prefs.exportMeta) { prefs.exportMeta = it }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Btn("导出…", primary = true, enabled = snap.lines.isNotEmpty()) {
                    val r = exportTranscript(snap, title)
                    if (r != null) {
                        exportMsg = r.fold({ "已导出：${it.path}" }, { "导出失败：${it.message ?: it.javaClass.simpleName}" })
                        exported = r.getOrNull()
                    }
                }
                exported?.let { f -> TextBtn("在文件夹中显示") { reveal(f) } }
            }
            exportMsg?.let { Hint(it, if (exported == null) C.err else C.ok) }
            if (snap.lines.isEmpty()) Hint(if (snap.active) "还没说完一句；说完的句子会随时出现在这里。" else "这一段没有可导出的句子。")
            Hint("每次开始字幕算新的一段，停止后再开始不会覆盖这一段；上面的下拉里可以选之前的某一段分别导出。\n" +
                "Markdown 适合整理会议纪要；JSON 带每句的毫秒时间，适合再做分析；SRT / VTT 可以导入剪辑和字幕软件。")
        }
    }
    Group("使用记录") {
        SwitchRow("记录每次使用", "打开后，每次开始字幕会在电脑上留一份文字记录：识别结果、翻译的提示词和译文、在线 Decisions 模型辅助的请求和回答，不含声音和 key。只有你自己发出去才会离开电脑，出问题时可以发给开发者帮助排查。从下次开始字幕起生效。",
            prefs.keepLogs) { prefs.keepLogs = it }
        tick.let { }
        val files = SessionLog.list(dataDir)
        var confirm by remember { mutableStateOf<File?>(null) }
        var confirmAll by remember { mutableStateOf(false) }
        var msg by remember { mutableStateOf<String?>(null) }
        if (files.isEmpty()) Hint(if (prefs.keepLogs) "还没有记录。" else "还没有记录。现在不记录，打开上面的开关后才会记录。")
        for (f in files) {
            Divider()
            val active = SessionLog.isActive(f)
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(f.name.removeSuffix(".part").removeSuffix(".jsonl"), fontSize = 14.sp)
                    Text(sizeText(f.length()) + when { active -> " · 正在记录，结束后可以发送"; !SessionLog.complete(f) -> " · 没有正常结束"; else -> "" },
                        fontSize = 12.sp, color = C.muted)
                }
                if (confirm == f) {
                    TextBtn("取消") { confirm = null }
                    TextBtn("删除", danger = true) { confirm = null; if (!SessionLog.delete(f)) msg = "删除失败：记录正在写入或文件被占用"; tick++ }
                } else {
                    TextBtn("删除", enabled = !active) { confirm = f }
                    TextBtn("在文件夹中显示", enabled = !active) { reveal(f) }
                }
            }
        }
        msg?.let { Hint(it, C.err) }
        if (files.isNotEmpty()) {
            Divider()
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("共 ${files.size} 个，${sizeText(files.sumOf { it.length() })}", fontSize = 13.sp, color = C.muted)
                Grow()
                if (confirmAll) {
                    TextBtn("取消") { confirmAll = false }
                    TextBtn("删除全部（正在记录的不删）", danger = true) {
                        confirmAll = false
                        val left = SessionLog.deleteAll(dataDir)
                        msg = if (left > 0) "还剩 $left 个（正在记录或无法删除）" else null; tick++
                    }
                } else TextBtn("全部清空", danger = true) { confirmAll = true }
            }
        }
    }
}


// ---- 关于 --------------------------------------------------------------------------------------------------

@Composable
private fun AboutSection() {
    Group("关于") {
        Text("SIMSUB Plus  版本 $APP_VERSION", fontSize = 15.sp, modifier = Modifier.padding(vertical = 6.dp))
        Divider()
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(if (update.value is Update.Checking) "检查中…" else "检查更新", enabled = update.value !is Update.Checking,
                modifier = Modifier.weight(1f)) { checkNow(manual = true) }
            Btn("打开下载页", modifier = Modifier.weight(1f)) { open("$REPO/releases/tag/plus-latest") }
        }
        Hint("桌面端不会自动安装新版：点「打开下载页」下载文件名带版本号的 Windows-SimulSub-Plus…-x64.zip，退出本程序后解压替换即可，设置和 key 都保留。GitHub 项目主页：$REPO")
        when (val u = update.value) {
            is Update.Found -> UpdateBox(u.release)
            is Update.Latest -> Hint(if (LOCAL_COMMIT.isEmpty()) "已经是最新版本。" else "已经是最新版本（本机构建 ${LOCAL_COMMIT.take(7)}，和线上一致）。")
            is Update.Failed -> Hint("检查失败：${u.why}", C.err)
            else -> {}
        }
        Hint("语音识别用的是 SenseVoice 模型和 Silero VAD（通过 sherpa-onnx 在电脑上运行，模型已经装在 App 里，不用额外下载）。感谢这些项目。")
    }
}

// ---- updates -----------------------------------------------------------------------------------------------

/** The latest release as update.json describes it; the desktop only needs its version, notes and commit. */
private class Release(val code: Int, val name: String, val notes: String, val commit: String)

/** DIY: 这次构建的提交号（CI 写进桌面资源），用来判断线上是不是同一个版本；从源码直接跑时为空。 */
private val LOCAL_COMMIT: String by lazy {
    runCatching {
        Thread.currentThread().contextClassLoader.getResourceAsStream("build-commit.txt")
            ?.bufferedReader()?.use { it.readText().trim() } ?: ""
    }.getOrDefault("")
}

private sealed class Update {
    object Idle : Update(); object Checking : Update(); object Latest : Update()
    class Found(val release: Release) : Update(); class Failed(val why: String) : Update()
}
private val update = mutableStateOf<Update>(Update.Idle)
/** a newer release found by the automatic check, shown as a window until the user decides */
private val offered = mutableStateOf<Release?>(null)

private val UPDATE_CLIENT = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

/** update.json from GitHub, then the download proxies (same order as the phone); null with the last error otherwise */
private fun fetchRelease(): Pair<Release?, String?> {
    var why: String? = null
    val latest = "$REPO/releases/latest/download/update.json"
    for (u in listOf(latest, "https://gh-proxy.com/$latest", "https://gh.llkk.cc/$latest")) {
        try {
            UPDATE_CLIENT.newCall(Request.Builder().url(u).build()).execute().use { r ->
                if (!r.isSuccessful) { why = "服务器返回 ${r.code}"; return@use }
                val text = r.body!!.byteStream().use { it.readNBytes(128 * 1024 + 1) }
                require(text.size <= 128 * 1024)
                val j = JSONObject(String(text))
                val code = j.get("versionCode").toString().toInt()
                val name = j.getString("versionName")
                // 本 fork 的版本名是「Plus + 构建号」（如 Plus1002），旧的 DIYxxx 和上游的点分格式都收
                require(code > 0 && name.matches(Regex("[A-Za-z]*[0-9]+(?:\\.[0-9]+){0,3}(?:-[A-Za-z0-9._-]{1,24})?")))
                return Release(code, name, j.optString("notes").take(8_000), j.optString("commit")) to null
            }
        } catch (e: Exception) { why = e.message ?: e.javaClass.simpleName }
    }
    return null to (why ?: "没有回应")
}

private fun checkNow(manual: Boolean) {
    if (update.value is Update.Checking) return
    update.value = Update.Checking
    Thread {
        val (r, why) = fetchRelease()
        java.awt.EventQueue.invokeLater {
            update.value = when {
                r == null -> if (manual) Update.Failed(why ?: "") else Update.Idle
                // DIY: 桌面端用提交号判断——线上就是自己这次构建，说明已是最新
                LOCAL_COMMIT.isNotEmpty() && r.commit.equals(LOCAL_COMMIT, ignoreCase = true) ->
                    if (manual) Update.Latest else Update.Idle
                r.code > APP_VERSION_CODE -> Update.Found(r)
                else -> if (manual) Update.Latest else Update.Idle
            }
            if (!manual && r != null && r.code > APP_VERSION_CODE) { /* DIY: 桌面端不自更新，启动时不弹窗 */ }
        }
    }.apply { isDaemon = true }.start()
}

@Composable
private fun UpdateBox(r: Release) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(C.brandSoft, RoundedCornerShape(8.dp)).padding(12.dp)) {
        Text("线上有新版本 ${r.name}", fontSize = 15.sp, fontWeight = FontWeight.Bold)
        if (r.notes.isNotBlank()) Text(r.notes, fontSize = 13.sp, lineHeight = 20.sp, color = C.text2, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("打开下载页", primary = true) { open("$REPO/releases/tag/plus-latest") }
        }
        Hint("下载页里文件名带版本号的「Windows-SimulSub-Plus…-x64.zip」是 Windows 版。先退出本程序，解压替换程序文件时保留同目录的 data 文件夹，设置和 key 都保留（数据跟着便携目录走，不写 C 盘 AppData）。")
    }
}

/** Checks once at launch when automatic checks are on; a newer release opens a small window. */
@Composable
private fun ApplicationScope.AutoUpdateCheck() {
    LaunchedEffect(Unit) { if (prefs.autoUpdate && APP_VERSION_CODE > 0) { delay(3_000); checkNow(manual = false) } }
    val r = offered.value ?: return
    val dark = when (prefs.theme) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    Window(onCloseRequest = { offered.value = null }, title = "SIMSUB Plus 有新版本", state = rememberWindowState(size = DpSize(440.dp, 360.dp))) {
        Themed(dark) {
            Column(Modifier.fillMaxSize().background(C.bg).padding(18.dp).verticalScroll(rememberScrollState())) {
                UpdateBox(r)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Grow()
                    TextBtn("跳过这个版本") { prefs.skippedUpdate = r.code; offered.value = null }
                    TextBtn("以后再说") { offered.value = null }
                }
            }
        }
    }
}
