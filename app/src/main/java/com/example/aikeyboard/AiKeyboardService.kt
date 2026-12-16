package com.example.aikeyboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.sqrt

class AiKeyboardService : InputMethodService() {

    private enum class Mode { UK, EN, SYM, EMOJI }
    private enum class Voice { IDLE, RECORDING, BUSY }

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val recorder = Recorder()
    private val engine = WhisperEngine()
    private lateinit var sounds: KeySounds

    @Volatile private var dictUk: Dict? = null
    @Volatile private var dictEn: Dict? = null
    @Volatile private var tail = ""

    private lateinit var shell: FrameLayout
    private lateinit var root: LinearLayout
    private var bubble: TextView? = null
    private var statusView: TextView? = null
    private var stripBox: LinearLayout? = null
    private var sugViews: List<TextView> = emptyList()

    private var mode = Mode.UK
    private var letterMode = Mode.UK
    private var shift = false
    private var caps = false
    private var lastShiftTap = 0L
    private var voice = Voice.IDLE
    private var pending = 0
    private var statusText = ""
    private var emojiCat = 0
    private var suggestions: List<String> = emptyList()
    private var undo: Triple<String, String, String>? = null
    private var vocabCache = Vocabulary("")
    private val learned = HashSet<String>()

    // проміжне розпізнавання (текст з'являється ще під час фрази)
    private var partialBusy = false
    private var partialsOn = true
    private var segSeq = 0
    private var lastPartialLen = 0
    private var composingActive = false

    // онлайн-розпізнавання (Gemini Live, коли є інтернет і ключ)
    @Volatile private var gemini: GeminiLive? = null
    private var geminiGen = 0
    private var onlineActive = false
    private var onlineErrors = 0
    private val finishOnlineTask = Runnable { endOnline() }

    // видалення: жести
    private var lastBackUp = 0L
    private var backDownAt = 0L
    private var holdTask: Runnable? = null
    private var repeatTask: Runnable? = null

    // стиль і відгук
    private var pal = Themes.palette("auto", false)
    private var tf: Typeface = Typeface.DEFAULT
    private var keyH = 48
    private var gap = 3
    private var radius = 8
    private var fontSp = 20
    private var soundOn = true
    private var soundVol = 0.5f
    private var hapticOn = true
    private var previewOn = true

    // ---------- життєвий цикл ----------

    override fun onCreate() {
        super.onCreate()
        sounds = KeySounds(this)
        runCatching { sounds.init() }
        Thread {
            runCatching { dictUk = Dict.load(this, "uk_words.txt", UK_ALPHA) }
            runCatching { dictEn = Dict.load(this, "en_words.txt", EN_ALPHA) }
            ui.post { pushUserWords(); updateSuggestions() }
        }.start()
    }

    override fun onCreateInputView(): View {
        shell = FrameLayout(this)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shell.addView(root, FrameLayout.LayoutParams(-1, -2))
        bubble = TextView(this).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            elevation = dp(8).toFloat()
        }
        shell.addView(bubble, FrameLayout.LayoutParams(dp(56), dp(64)))
        render()
        return shell
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        vocabCache = Vocabulary(Prefs.vocab(this))
        learned.clear()
        learned.addAll(Prefs.prefs(this).getStringSet("learned", emptySet()) ?: emptySet())
        pushUserWords()
        undo = null
        if (!caps) shift = autoCapOn() && needCap()
        if (::root.isInitialized) render()   // застосувати змінені налаштування
        // Завантажуємо модель наперед, щоб перше диктування не чекало
        val model = Prefs.modelFile(this)
        if (model.exists()) worker.execute { runCatching { engine.ensureLoaded(model) } }
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd
        )
        if (::root.isInitialized) updateSuggestions()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        hideBubble()
        if (gemini != null) {
            recorder.stop()
            currentInputConnection?.finishComposingText()
            composingActive = false
            destroyOnline()
            voice = Voice.IDLE
            statusText = ""
            render()
        }
        if (voice == Voice.RECORDING) {
            ui.removeCallbacks(partialTick)
            recorder.stop()
            currentInputConnection?.finishComposingText()
            composingActive = false
            voice = if (pending > 0) Voice.BUSY else Voice.IDLE
            statusText = ""
            render()
        }
    }

    override fun onDestroy() {
        ui.removeCallbacks(partialTick)
        destroyOnline()
        recorder.stop()
        sounds.release()
        worker.execute { engine.release() }
        worker.shutdown()
        super.onDestroy()
    }

    private fun pushUserWords() {
        val w = vocabCache.allWords() + learned
        dictUk?.setUserWords(w)
        dictEn?.setUserWords(w)
    }

    // ---------- стиль і малювання ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun loadStyle() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        pal = Themes.palette(Prefs.str(this, "theme", "auto"), dark)
        tf = Typeface.create(
            Prefs.str(this, "font", "sans-serif"),
            if (Prefs.bool(this, "bold", false)) Typeface.BOLD else Typeface.NORMAL
        )
        keyH = Prefs.int(this, "keyH", 48)
        gap = Prefs.int(this, "gap", 3)
        radius = Prefs.int(this, "radius", 8)
        fontSp = Prefs.int(this, "fontSp", 20)
        soundOn = Prefs.bool(this, "sound", true)
        soundVol = Prefs.int(this, "soundVol", 50) / 100f
        hapticOn = Prefs.bool(this, "haptic", true)
        previewOn = Prefs.bool(this, "preview", true)
        partialsOn = Prefs.bool(this, "partials", true)
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun m(x: Int, y: Int) = (x + (y - x) * t).toInt()
        return Color.rgb(
            m(Color.red(a), Color.red(b)),
            m(Color.green(a), Color.green(b)),
            m(Color.blue(a), Color.blue(b))
        )
    }

    private fun pressVisual(v: View, on: Boolean) {
        val fill = (v.tag as? Int) ?: return
        v.background = rounded(if (on) blend(fill, pal.accent, 0.35f) else fill)
    }

    private fun feedback(v: View?, kind: Int) {
        if (soundOn) sounds.play(kind, soundVol)
        if (hapticOn) v?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun showBubble(anchor: View, label: String) {
        val b = bubble ?: return
        val w = maxOf(anchor.width + dp(10), dp(52))
        val h = dp(keyH) + dp(16)
        b.text = label
        b.typeface = tf
        b.textSize = fontSp * 1.5f
        b.setTextColor(pal.text)
        b.background = GradientDrawable().apply {
            setColor(pal.key)
            cornerRadius = dp(radius + 4).toFloat()
            setStroke(dp(2), pal.accent)
        }
        val lp = b.layoutParams as FrameLayout.LayoutParams
        lp.width = w
        lp.height = h
        b.layoutParams = lp
        val a = IntArray(2)
        val s = IntArray(2)
        anchor.getLocationInWindow(a)
        shell.getLocationInWindow(s)
        val maxX = (shell.width - w).coerceAtLeast(0)
        val x = (a[0] - s[0] + anchor.width / 2 - w / 2).coerceIn(0, maxX)
        val y = maxOf(0, a[1] - s[1] - h + dp(6))
        b.translationX = x.toFloat()
        b.translationY = y.toFloat()
        b.visibility = View.VISIBLE
        b.bringToFront()
    }

    private fun hideBubble() { bubble?.visibility = View.GONE }

    private fun render() {
        loadStyle()
        root.removeAllViews()
        root.setBackgroundColor(pal.bg)
        root.setPadding(dp(3), dp(2), dp(3), dp(4))
        root.addView(topBar())
        if (Prefs.bool(this, "numrow", true) && (mode == Mode.UK || mode == Mode.EN)) {
            root.addView(numberRow())
        }
        when (mode) {
            Mode.UK -> letters(UK_ROWS, true)
            Mode.EN -> letters(EN_ROWS, true)
            Mode.SYM -> letters(SYM_ROWS, false)
            Mode.EMOJI -> emoji()
        }
        root.addView(bottomRow())
        updateSuggestions()
    }

    private fun key(
        label: String,
        weight: Float = 1f,
        special: Boolean = false,
        bg: Int? = null,
        heightFactor: Float = 1f,
        kind: Int = 2,
        preview: Boolean = false,
        touch: View.OnTouchListener? = null,
        onTap: () -> Unit
    ): TextView = TextView(this).apply {
        val fill = bg ?: if (special) pal.special else pal.key
        text = label
        gravity = Gravity.CENTER
        typeface = tf
        textSize = fontSp.toFloat()
        setTextColor(if (bg != null) Color.WHITE else pal.text)
        background = rounded(fill)
        tag = fill
        layoutParams = LinearLayout.LayoutParams(0, dp((keyH * heightFactor).toInt()), weight).apply {
            setMargins(dp(gap), dp(gap), dp(gap), dp(gap))
        }
        if (touch != null) {
            setOnTouchListener(touch)
        } else {
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pressVisual(v, true)
                        feedback(v, kind)
                        if (preview && previewOn) showBubble(v, label)
                    }
                    MotionEvent.ACTION_UP -> {
                        pressVisual(v, false)
                        hideBubble()
                        val m = dp(gap + 2)
                        if (e.x >= -m && e.x <= v.width + m && e.y >= -m && e.y <= v.height + m) onTap()
                    }
                    MotionEvent.ACTION_CANCEL -> { pressVisual(v, false); hideBubble() }
                }
                true
            }
        }
    }

    private fun row(views: List<View>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }

    // верхня панель: підказки слів зліва, мікрофон у правому куті
    private fun topBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, dp(44))
        }
        val frame = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(0, -1, 1f) }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        sugViews = List(3) { i ->
            TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 16f
                typeface = tf
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(pal.text)
                layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
                setOnClickListener { feedback(it, 2); onSuggestionTap(i) }
            }
        }
        sugViews.forEach { strip.addView(it) }
        stripBox = strip
        statusView = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(pal.text)
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
        }
        frame.addView(strip)
        frame.addView(statusView)
        bar.addView(frame)

        val mic = key(
            when (voice) { Voice.RECORDING -> "⏹"; Voice.BUSY -> "…"; else -> "🎤" },
            bg = when (voice) { Voice.RECORDING -> RED; Voice.BUSY -> GRAY; else -> pal.accent }
        ) { onMic() }
        mic.layoutParams = LinearLayout.LayoutParams(dp(60), dp(40)).apply {
            setMargins(dp(4), dp(2), dp(2), dp(2))
        }
        bar.addView(mic)
        return bar
    }

    private fun refreshStrip() {
        val busy = voice != Voice.IDLE || statusText.isNotEmpty()
        statusView?.text = statusText
        statusView?.visibility = if (busy) View.VISIBLE else View.GONE
        stripBox?.visibility = if (busy) View.GONE else View.VISIBLE
        for (i in 0 until 3) sugViews.getOrNull(i)?.text = suggestions.getOrNull(i) ?: ""
    }

    private fun backKey(weight: Float = 1.4f) =
        key("⌫", weight, true, kind = 1, touch = backspaceTouch()) { }

    private fun numberRow() = row("1234567890".map { c ->
        key(c.toString(), heightFactor = 0.85f, kind = 0, preview = true) { typeKeyChar(c.toString()) }
    })

    private fun letters(rows: List<String>, withShift: Boolean) {
        rows.forEachIndexed { i, r ->
            val views = mutableListOf<View>()
            if (i == 2 && withShift) {
                views += key(
                    if (caps) "⇪" else "⇧", 1.4f, true,
                    bg = if (shift || caps) pal.accent else null
                ) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastShiftTap < 400) { caps = true; shift = true }
                    else if (caps) { caps = false; shift = false }
                    else shift = !shift
                    lastShiftTap = now
                    render()
                }
            }
            r.forEach { ch ->
                val c = ch.toString()
                val shown = if (withShift && (shift || caps)) c.uppercase() else c
                views += key(shown, kind = 0, preview = true) { typeKeyChar(shown) }
            }
            if (i == 2) views += backKey()
            root.addView(row(views))
        }
    }

    private fun emoji() {
        val icons = EMOJI.keys.toList()
        val tabs = mutableListOf<View>()
        icons.forEachIndexed { i, icon ->
            tabs += key(icon, bg = if (i == emojiCat) pal.accent else null) { emojiCat = i; render() }
        }
        tabs += backKey()
        root.addView(row(tabs))

        val cols = 8
        val cell = (resources.displayMetrics.widthPixels - dp(6)) / cols
        val grid = GridLayout(this).apply { columnCount = cols }
        EMOJI[icons[emojiCat]]!!.forEach { e ->
            grid.addView(TextView(this).apply {
                text = e
                textSize = fontSp * 1.2f
                gravity = Gravity.CENTER
                layoutParams = GridLayout.LayoutParams().apply { width = cell; height = dp(keyH) }
                setOnClickListener { feedback(it, 2); commit(e); afterKey() }
            })
        }
        val sv = ScrollView(this).apply { addView(grid) }
        root.addView(sv, LinearLayout.LayoutParams(-1, dp(keyH * 4)))
    }

    private fun bottomRow(): LinearLayout {
        val inLetters = mode == Mode.UK || mode == Mode.EN
        val v = mutableListOf<View>()
        v += key(if (inLetters) "123" else "ABC", 1.2f, true) {
            mode = if (inLetters) Mode.SYM else letterMode
            render()
        }
        v += key("😀", 1f, true) {
            mode = if (mode == Mode.EMOJI) letterMode else Mode.EMOJI
            render()
        }
        v += key("🌐", 1f, true) {
            letterMode = if (letterMode == Mode.UK) Mode.EN else Mode.UK
            mode = letterMode
            render()
        }
        v += key(",", 0.8f, kind = 0, preview = true) { typeKeyChar(",") }
        v += key(if (letterMode == Mode.UK) "Українська" else "English", 3.5f) { typeKeyChar(" ") }
            .also { it.textSize = fontSp * 0.7f }
        v += key(".", 0.8f, kind = 0, preview = true) { typeKeyChar(".") }
        if (mode == Mode.UK) v += key("'", 0.8f, kind = 0, preview = true) { typeKeyChar("'") }
        v += key("↵", 1.2f, true) { enter() }
        return row(v)
    }

    // ---------- введення тексту ----------

    private fun raw(s: String) { currentInputConnection?.commitText(s, 1) }

    private fun commit(s: String) { undo = null; composingActive = false; raw(s) }

    private fun typeKeyChar(c: String) {
        if (c[0].isLetterOrDigit() || c == "'") typeChar(c) else typeDelimiter(c)
    }

    private fun typeChar(c: String) {
        undo = null
        raw(c)
        afterKey()
    }

    private fun typeDelimiter(d: String) {
        val fix = autocorrect()
        raw(d)
        undo = fix?.let { Triple(it.first, it.second, d) }
        afterKey()
    }

    /** Один дотик: видалити символ (або скасувати автовиправлення). */
    private fun backspace() {
        val ic = currentInputConnection ?: return
        val u = undo
        if (u != null) {
            undo = null
            ic.deleteSurroundingText(u.second.length + u.third.length, 0)
            ic.commitText(u.first, 1)
            learn(u.first)
            afterKey()
            return
        }
        if (!ic.getSelectedText(0).isNullOrEmpty()) ic.commitText("", 1)
        else sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        afterKey()
    }

    /** Утримання: видалення по одному слову. */
    private fun deleteWord() {
        val ic = currentInputConnection ?: return
        undo = null
        if (!ic.getSelectedText(0).isNullOrEmpty()) { ic.commitText("", 1); afterKey(); return }
        val before = ic.getTextBeforeCursor(120, 0)?.toString() ?: return
        if (before.isEmpty()) return
        var i = before.length
        while (i > 0 && before[i - 1].isWhitespace()) i--
        if (i > 0) {
            if (before[i - 1].isLetterOrDigit() || before[i - 1] == '\'') {
                while (i > 0 && (before[i - 1].isLetterOrDigit() || before[i - 1] == '\'')) i--
            } else {
                i -= if (i >= 2 && before[i - 1].isLowSurrogate()) 2 else 1
            }
        }
        ic.deleteSurroundingText(before.length - i, 0)
        afterKey()
    }

    /** Подвійний дотик і утримання: видалити весь текст у полі. */
    private fun clearAll() {
        val ic = currentInputConnection ?: return
        undo = null
        val b = ic.getTextBeforeCursor(100000, 0)?.length ?: 0
        val a = ic.getTextAfterCursor(100000, 0)?.length ?: 0
        ic.deleteSurroundingText(b, a)
        afterKey()
    }

    private fun backspaceTouch() = View.OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressVisual(v, true)
                feedback(v, 1)
                val now = SystemClock.uptimeMillis()
                val dbl = now - lastBackUp < 350
                backDownAt = now
                backspace()
                val hold = Runnable {
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (dbl) {
                        clearAll()
                    } else {
                        val r = object : Runnable {
                            override fun run() {
                                deleteWord()
                                if (soundOn) sounds.play(1, soundVol)
                                ui.postDelayed(this, 170)
                            }
                        }
                        repeatTask = r
                        r.run()
                    }
                }
                holdTask = hold
                ui.postDelayed(hold, 450)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressVisual(v, false)
                holdTask?.let { ui.removeCallbacks(it) }
                holdTask = null
                repeatTask?.let { ui.removeCallbacks(it) }
                repeatTask = null
                val now = SystemClock.uptimeMillis()
                lastBackUp = if (e.actionMasked == MotionEvent.ACTION_UP && now - backDownAt < 450) now else 0L
            }
        }
        true
    }

    private fun enter() {
        autocorrect()
        undo = null
        val ei = currentInputEditorInfo
        val action = (ei?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noEnterAction = ei != null && (ei.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (noEnterAction || action == EditorInfo.IME_ACTION_NONE ||
            action == EditorInfo.IME_ACTION_UNSPECIFIED
        ) sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        else currentInputConnection?.performEditorAction(action)
        afterKey()
    }

    // ---------- велика літера, підказки, автовиправлення ----------

    private fun autoCapOn() = Prefs.bool(this, "autocap", true) && (mode == Mode.UK || mode == Mode.EN)

    private fun needCap(): Boolean {
        val before = currentInputConnection?.getTextBeforeCursor(3, 0)?.toString() ?: return false
        return before.isEmpty() || before.endsWith("\n") || SENT_END.containsMatchIn(before)
    }

    private fun afterKey() {
        val before = shift
        if (!caps) shift = autoCapOn() && needCap()
        if (shift != before) render() else updateSuggestions()
    }

    private fun dict(): Dict? = when (mode) { Mode.UK -> dictUk; Mode.EN -> dictEn; else -> null }

    private fun norm(s: String) = s.replace('’', '\'').replace('ʼ', '\'')

    private fun currentWordRaw(): String {
        val before = currentInputConnection?.getTextBeforeCursor(40, 0)?.toString() ?: return ""
        var i = before.length
        while (i > 0 && (before[i - 1].isLetter() || before[i - 1] == '\'' ||
                    before[i - 1] == '’' || before[i - 1] == 'ʼ')) i--
        return before.substring(i)
    }

    private fun updateSuggestions() {
        if (!::root.isInitialized) return
        suggestions = emptyList()
        val d = dict()
        if (Prefs.bool(this, "suggest", true) && d != null) {
            val rawWord = currentWordRaw()
            val w = rawWord.trimStart('\'', '’', 'ʼ')
            if (w.isNotEmpty()) {
                val lower = norm(w).lowercase()
                val cap = w.first().isUpperCase()
                fun fit(s: String) = if (cap) s.replaceFirstChar { it.uppercase() } else s
                val list = ArrayList<String>()
                list += rawWord
                if (!d.known(lower) && lower.length >= 2) {
                    d.corrections(lower, 2).forEach { list += fit(it) }
                }
                if (list.size < 3) d.complete(lower, 3).forEach { list += fit(it) }
                suggestions = list.distinct().take(3)
            }
        }
        refreshStrip()
    }

    private fun onSuggestionTap(i: Int) {
        val s = suggestions.getOrNull(i) ?: return
        val ic = currentInputConnection ?: return
        val rawWord = currentWordRaw()
        ic.deleteSurroundingText(rawWord.length, 0)
        ic.commitText("$s ", 1)
        undo = null
        afterKey()
    }

    private fun autocorrect(): Pair<String, String>? {
        if (!Prefs.bool(this, "autocorrect", true)) return null
        val d = dict() ?: return null
        val rawWord = currentWordRaw()
        // не чіпаємо короткі слова, слова з великої літери (імена) і слова з апострофом на початку
        if (rawWord.length < 3 || rawWord != rawWord.lowercase() || rawWord[0] == '\'') return null
        val w = norm(rawWord)
        if (d.known(w)) return null
        val best = d.corrections(w, 1).firstOrNull() ?: return null
        val ic = currentInputConnection ?: return null
        ic.deleteSurroundingText(rawWord.length, 0)
        ic.commitText(best, 1)
        return rawWord to best
    }

    private fun learn(word: String) {
        val w = norm(word).lowercase()
        if (w.length < 2) return
        learned.add(w)
        Prefs.prefs(this).edit().putStringSet("learned", HashSet(learned)).apply()
        pushUserWords()
    }

    // ---------- голосовий ввід ----------

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun onMic() {
        when (voice) {
            Voice.BUSY -> {}
            Voice.RECORDING -> finishRecording()
            Voice.IDLE -> startRecording()
        }
    }

    private fun startRecording() {
        if (useOnline()) startOnline() else startOffline()
    }

    private fun startOffline() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Надайте доступ до мікрофона в застосунку «ШІ Клавіатура»")
            openApp(); return
        }
        if (!Prefs.modelFile(this).exists()) {
            toast("Спершу завантажте модель розпізнавання")
            openApp(); return
        }
        vocabCache = Vocabulary(Prefs.vocab(this))
        tail = ""
        segSeq = 0
        lastPartialLen = 0
        partialBusy = false
        composingActive = false
        recorder.buffering = true
        recorder.onPcm = null
        recorder.live = Prefs.bool(this, "live", true)
        recorder.onChunk = { seg ->
            ui.post { segSeq++; lastPartialLen = 0; submit(seg) }
        }
        recorder.onLimit = { ui.post { if (voice == Voice.RECORDING) finishRecording() } }
        if (!recorder.start()) {
            statusText = "Не вдалося запустити мікрофон"
            refreshStrip(); return
        }
        voice = Voice.RECORDING
        statusText = "Говоріть… (офлайн) натисніть ⏹, коли закінчите"
        render()
        if (recorder.live && partialsOn) ui.postDelayed(partialTick, 900)
    }

    private fun finishRecording() {
        if (onlineActive) {
            // зупиняємо мікрофон і просимо Gemini віддати останній текст
            onlineActive = false
            recorder.stop()
            gemini?.endStream()
            voice = Voice.BUSY
            statusText = "Завершую…"
            render()
            ui.postDelayed(finishOnlineTask, 2500)
            return
        }
        ui.removeCallbacks(partialTick)
        val rest = recorder.stop()
        voice = Voice.IDLE
        statusText = ""
        if (rest.size >= 6400) {
            submit(rest)   // submit сам покаже «Розпізнаю…» і замінить проміжний текст остаточним
        } else {
            if (composingActive && pending == 0) {
                currentInputConnection?.finishComposingText()
                composingActive = false
            }
            if (pending > 0) { voice = Voice.BUSY; statusText = "Розпізнаю…" }
            render()
        }
    }

    /** Проміжне розпізнавання: показуємо чернетку фрази, поки людина ще говорить. */
    private val partialTick = object : Runnable {
        override fun run() {
            if (voice != Voice.RECORDING) return
            if (!partialBusy && pending == 0) {
                val snap = recorder.snapshot()
                if (snap.size >= 12000 && snap.size - lastPartialLen >= 6000) submitPartial(snap)
            }
            ui.postDelayed(this, 600)
        }
    }

    private fun submitPartial(audio: FloatArray) {
        partialBusy = true
        lastPartialLen = audio.size
        val seq = segSeq
        val model = Prefs.modelFile(this)
        val lang = Prefs.language(this)
        val speed = Prefs.speed(this).let { if (it == "accurate") "balanced" else it }
        val vocab = vocabCache
        worker.execute {
            val result = runCatching {
                if (rms(audio) < 0.004f) ""
                else {
                    engine.ensureLoaded(model)
                    val prompt = (vocab.prompt(lang) + " " + tail.takeLast(150)).trim()
                    vocab.apply(engine.transcribe(audio, lang, prompt, speed))
                }
            }
            ui.post {
                partialBusy = false
                val t = result.getOrNull()
                if (t != null && t.isNotBlank() && !isPhantom(t) &&
                    voice == Voice.RECORDING && seq == segSeq && pending == 0
                ) {
                    currentInputConnection?.setComposingText(t, 1)
                    composingActive = true
                }
            }
        }
    }

    /** Остаточне розпізнавання фрази. Фрази обробляються по черзі, текст вставляється по порядку. */
    private fun submit(audio: FloatArray) {
        if (audio.size < 6400) return
        pending++
        if (voice == Voice.IDLE) { voice = Voice.BUSY; statusText = "Розпізнаю…"; render() }
        val model = Prefs.modelFile(this)
        val lang = Prefs.language(this)
        val speed = Prefs.speed(this)
        val vocab = vocabCache

        worker.execute {
            val result = runCatching {
                if (rms(audio) < 0.004f) ""
                else {
                    engine.ensureLoaded(model)
                    // попередній текст як контекст підвищує точність і узгодженість
                    val prompt = (vocab.prompt(lang) + " " + tail.takeLast(150)).trim()
                    val t = vocab.apply(engine.transcribe(audio, lang, prompt, speed))
                    if (isPhantom(t)) "" else { tail = (tail + " " + t).takeLast(300); t }
                }
            }
            ui.post {
                pending--
                result.onSuccess { t ->
                    if (t.isNotBlank()) { commit("$t "); afterKey() }
                    else if (composingActive) { raw(""); composingActive = false }
                }.onFailure {
                    statusText = "Помилка: ${it.message}"
                    if (composingActive) { currentInputConnection?.finishComposingText(); composingActive = false }
                }
                if (pending == 0 && voice == Voice.BUSY) {
                    voice = Voice.IDLE
                    if (result.isSuccess) statusText = ""
                    render()
                } else refreshStrip()
            }
        }
    }

    // ---------- онлайн-розпізнавання (Gemini Live) ----------

    private fun isOnline(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun geminiKey() = Prefs.str(this, "geminiKey", "").trim()

    private fun useOnline(): Boolean =
        Prefs.str(this, "engine", "auto") == "auto" && geminiKey().isNotEmpty() && isOnline()

    private fun toBytes(buf: ShortArray, n: Int): ByteArray {
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = buf[i].toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun startOnline() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Надайте доступ до мікрофона в застосунку «ШІ Клавіатура»")
            openApp(); return
        }
        vocabCache = Vocabulary(Prefs.vocab(this))
        composingActive = false
        onlineErrors = 0
        onlineActive = true
        connectGemini()
        recorder.live = false
        recorder.buffering = false
        recorder.onChunk = null
        recorder.onLimit = null
        recorder.onPcm = { buf, n -> gemini?.sendAudio(toBytes(buf, n)) }
        if (!recorder.start()) {
            destroyOnline()
            flash("Не вдалося запустити мікрофон")
            return
        }
        voice = Voice.RECORDING
        statusText = "Говоріть… (Gemini) натисніть ⏹, коли закінчите"
        render()
    }

    private fun connectGemini() {
        val gen = ++geminiGen
        gemini?.close()
        val tag = when (Prefs.language(this)) { "uk" -> "uk-UA"; "en" -> "en-US"; else -> "" }
        val g = GeminiLive(geminiKey(), tag, vocabCache.terms(), object : GeminiLive.Listener {
            override fun onReady() { ui.post { if (gen == geminiGen) onlineErrors = 0 } }
            override fun onInterim(text: String) { ui.post { if (gen == geminiGen) geminiInterim(text) } }
            override fun onFinal(text: String) { ui.post { if (gen == geminiGen) geminiFinal(text) } }
            override fun onError(msg: String, network: Boolean) {
                ui.post { if (gen == geminiGen) geminiError(msg, network) }
            }
            override fun onClosed() { ui.post { if (gen == geminiGen) geminiClosed() } }
        })
        gemini = g
        g.connect()
    }

    /** Чернетка поточної фрази: показуємо як «підкреслений» текст, який уточнюється. */
    private fun geminiInterim(t: String) {
        if (t.isBlank()) return
        currentInputConnection?.setComposingText(vocabCache.apply(t.trim()), 1)
        composingActive = true
    }

    /** Остаточний текст фрази замінює чернетку. */
    private fun geminiFinal(text: String) {
        val t = text.trim()
        if (t.isNotEmpty()) {
            commit(vocabCache.apply(t) + " ")
            afterKey()
        } else if (composingActive) {
            raw("")
            composingActive = false
        }
        if (!onlineActive) {
            ui.removeCallbacks(finishOnlineTask)
            ui.postDelayed(finishOnlineTask, 600)
        }
    }

    private fun geminiError(msg: String, network: Boolean) {
        if (!onlineActive) { endOnline(); return }
        if (network) switchToOffline() else failOnline(msg)
    }

    /** Сесія Gemini обмежена за часом, тож за потреби тихо перепідключаємось. */
    private fun geminiClosed() {
        if (!onlineActive) { endOnline(); return }
        if (++onlineErrors > 3) { failOnline("З'єднання з Gemini перервано"); return }
        ui.postDelayed({ if (onlineActive) connectGemini() }, 500)
    }

    /** Зв'язок зник: продовжуємо диктувати офлайн моделлю Whisper. */
    private fun switchToOffline() {
        if (composingActive) {
            currentInputConnection?.finishComposingText()
            composingActive = false
        }
        recorder.stop()
        destroyOnline()
        if (Prefs.modelFile(this).exists()) {
            startOffline()
            statusText = "Немає зв'язку, працюю офлайн. Говоріть… натисніть ⏹, коли закінчите"
            refreshStrip()
        } else {
            voice = Voice.IDLE
            flash("Немає інтернету, а офлайн-модель не завантажена")
            render()
        }
    }

    private fun destroyOnline() {
        onlineActive = false
        ui.removeCallbacks(finishOnlineTask)
        geminiGen++
        gemini?.close()
        gemini = null
        recorder.onPcm = null
    }

    private fun endOnline() {
        if (composingActive) {
            currentInputConnection?.finishComposingText()
            composingActive = false
        }
        recorder.stop()
        destroyOnline()
        voice = Voice.IDLE
        statusText = ""
        render()
    }

    private fun failOnline(msg: String) {
        if (composingActive) {
            currentInputConnection?.finishComposingText()
            composingActive = false
        }
        recorder.stop()
        destroyOnline()
        voice = Voice.IDLE
        flash(msg)
        render()
    }

    private fun flash(msg: String) {
        statusText = msg
        refreshStrip()
        ui.postDelayed({
            if (voice == Voice.IDLE && statusText == msg) { statusText = ""; refreshStrip() }
        }, 4000)
    }

    /** Whisper на тиші вигадує типові фрази з субтитрів; відсіюємо їх. */
    private fun isPhantom(t: String): Boolean {
        val l = t.lowercase()
        return l.length < 60 && PHANTOMS.any { l.contains(it) }
    }

    private fun rms(a: FloatArray): Float {
        var s = 0.0
        for (x in a) s += x * x
        return sqrt(s / a.size).toFloat()
    }

    companion object {
        private val UK_ROWS = listOf("йцукенгшщзхї", "фівапролджє", "ячсмитьбюґ")
        private val EN_ROWS = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        private val SYM_ROWS = listOf("1234567890", "@#₴%&-+()/", "!\"':;?*=_")
        private const val UK_ALPHA = "абвгґдеєжзиіїйклмнопрстуфхцчшщьюя'"
        private const val EN_ALPHA = "abcdefghijklmnopqrstuvwxyz'"
        private val SENT_END = Regex("[.!?…]\\s$")
        private val PHANTOMS = listOf(
            "дякую за перегляд", "дякуємо за перегляд", "субтитри", "продовження слідує",
            "thanks for watching", "subtitles by"
        )
        private val RED = 0xFFD32F2F.toInt()
        private val GRAY = 0xFF8A8D94.toInt()
    }
}
