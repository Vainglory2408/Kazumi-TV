package tv.kazumi

import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView

// System IMEs run in another window. This keyboard is only used when the IME returns
// remote keys unhandled, or when the viewer explicitly chooses remote input.
class RemoteKeyboard(private val input: TvInput) {
    private val tv = input.context as MainActivity
    private val screen = requireNotNull(tv.current)
    private val dlg = Dialog(tv)
    private val preview = screen.label("", 18)
    private val candidateRow = screen.row()
    private val candidates = ArrayList<TextView>()
    private val letterKeys = ArrayList<TextView>()
    private val rows = ArrayList<List<TextView>>()
    private val isSearch = input.imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEARCH
    private var mode = when {
        input.secret -> 1
        isSearch -> tv.prefs.getInt("remoteLanguage", 0)
        input.preferPinyin -> 0
        else -> 1
    }
    private var symbols = false
    private var moreSymbols = false
    private var pending = ""
    private var page = 0
    private var words = ""
    private val language = key("") { changeLanguage() }
    private val numbers = key("123") {
        commit()
        symbols = !symbols
        moreSymbols = false
        update()
    }

    fun show() {
        val box = screen.column().apply { pad(18, 10) }
        preview.isSingleLine = true
        preview.ellipsize = TextUtils.TruncateAt.START
        box.put(preview, MATCH, tv.dp(36))
        repeat(8) { i ->
            val button = key("") {
                words.getOrNull(page * 8 + i)?.let {
                    insert(it.toString())
                    pending = ""
                    update()
                    letterKeys[0].requestFocus()
                }
            }
            candidates.add(button)
        }
        candidates.add(key("上页") { if (page > 0) { page--; showPage() } })
        candidates.add(key("下页") { if (page * 8 + 8 < words.length) { page++; showPage() } })
        makeRow(box, candidates, candidateRow)
        repeat(3) { r ->
            val line = (0..9).map { c ->
                val pos = r * 10 + c
                val button = key("") { press(pos) }
                letterKeys.add(button)
                button
            }
            makeRow(box, line)
        }
        val action = when (input.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> "搜索"
            EditorInfo.IME_ACTION_NEXT -> "下一项"
            else -> "完成"
        }
        makeRow(box, listOf(language, numbers, key("空格") {
            if (pending.isEmpty()) insert(" ") else commit()
            update()
        }, key("系统键盘") {
            commit()
            dlg.dismiss()
            input.systemKeyboard()
        }, key(action) {
            commit()
            dlg.dismiss()
            input.post { input.submit() }
        }))
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(box)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(INK))
            addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            setGravity(Gravity.BOTTOM)
            setLayout(tv.dp(tv.resources.configuration.screenWidthDp.coerceAtMost(800)), WRAP)
        }
        dlg.setOnKeyListener { _, code, event ->
            val current = dlg.currentFocus
            val r = rows.indexOfFirst { it.contains(current) }
            if (r < 0) return@setOnKeyListener false
            val c = rows[r].indexOf(current)
            val first = if (candidateRow.visibility == View.VISIBLE) 0 else 1
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val step = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    val buttons = rows[r]
                    var next = c
                    do { next = (next + step + buttons.size) % buttons.size }
                    while (!buttons[next].isEnabled && next != c)
                    buttons[next].requestFocus()
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    val next = if (code == KeyEvent.KEYCODE_DPAD_UP) {
                        if (r == first) rows.lastIndex else r - 1
                    } else if (r == rows.lastIndex) first else r + 1
                    val target = if (next == 0) 0 else c * rows[next].size / rows[r].size
                    rows[next][target].requestFocus()
                }
                KeyEvent.KEYCODE_DEL -> press(19)
                KeyEvent.KEYCODE_MENU -> { commit(); dlg.dismiss(); input.systemKeyboard() }
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> dlg.cancel()
                else -> return@setOnKeyListener false
            }
            true
        }
        dlg.setOnDismissListener { input.remoteClosed(this) }
        update()
        dlg.show()
        letterKeys.first().requestFocus()
    }

    fun close() = dlg.dismiss()

    private fun key(text: String, press: () -> Unit) = screen.chip(text, press).apply {
        pad(2, 0)
        minHeight = 0
        textSize = 16f
        surfaces(9)
    }

    private fun makeRow(parent: LinearLayout, keys: List<TextView>, row: LinearLayout = screen.row()) {
        rows.add(keys)
        keys.forEach { row.put(it, 0, MATCH, 1f, 4) }
        parent.put(row, MATCH, tv.dp(39), gap = 5)
    }

    private fun insert(value: String) {
        val text = input.text ?: return
        val start = input.selectionStart.coerceIn(0, text.length)
        val end = input.selectionEnd.coerceIn(0, text.length)
        text.replace(minOf(start, end), maxOf(start, end), value)
        input.setSelection((minOf(start, end) + value.length).coerceAtMost(text.length))
    }

    private fun commit() {
        if (pending.isNotEmpty()) { insert(pending); pending = "" }
    }

    private fun press(pos: Int) {
        when (pos) {
            19 -> if (pending.isNotEmpty()) pending = pending.dropLast(1) else {
                val end = input.selectionEnd
                if (input.selectionStart != end) insert("")
                else if (end > 0) {
                    val prev = Character.offsetByCodePoints(input.text!!, end, -1)
                    input.text?.delete(prev, end)
                    input.setSelection(prev)
                }
            }
            29 -> { pending = ""; input.setText("") }
            else -> {
                val v = letterKeys[pos].text.toString()
                if (!symbols && mode == 0 && v.length == 1 && v[0].isLetter()) {
                    if (pending.length < 7) pending += v.lowercase()
                } else { commit(); insert(v) }
            }
        }
        update()
    }

    private fun changeLanguage() {
        commit()
        if (symbols) moreSymbols = !moreSymbols
        else {
            // Keep passwords and tokens out of the pinyin composition preview.
            mode = if (input.secret) 3 - mode else (mode + 1) % 3
            if (isSearch) tv.prefs.edit().putInt("remoteLanguage", mode).apply()
        }
        update()
    }

    private fun update() {
        val letters = when {
            symbols && moreSymbols -> "~^&*()[]{}<>|=+%$;:'\"\\\u0060,_!? "
            symbols -> "1234567890:/.-_@?&=+#%!,;*()"
            mode == 1 -> "qwertyuiopasdfghjklzxcvbnm.-"
            else -> "QWERTYUIOPASDFGHJKLZXCVBNM.-"
        }
        var i = 0
        letterKeys.forEachIndexed { n, b ->
            b.text = when (n) {
                19 -> "删除"
                29 -> "清空"
                else -> letters.getOrNull(i++)?.toString() ?: " "
            }
        }
        language.text = if (symbols) "换页" else listOf("拼音", "英文", "大写")[mode]
        numbers.text = if (symbols) "字母" else "123"
        val text = if (input.secret) "•".repeat(input.length()) else input.text.toString()
        val hint = if (isSearch && mode == 0 && !symbols) "按拼音逐字输入，向上选择候选字" else input.hint.toString()
        preview.text = text.ifBlank { if (pending.isEmpty()) hint else "" } +
            if (pending.isEmpty()) "" else "   [ $pending ]"
        words = if (pending.isEmpty()) "" else tv.readings[pending].orEmpty()
        page = 0
        showPage()
    }

    private fun showPage() {
        val wasSelecting = candidateRow.hasFocus()
        candidateRow.visibility = if (words.isEmpty()) View.GONE else View.VISIBLE
        repeat(8) { i ->
            val character = words.getOrNull(page * 8 + i)
            candidates[i].text = character?.toString().orEmpty()
            candidates[i].isEnabled = character != null
        }
        candidates[8].isEnabled = page > 0
        candidates[9].isEnabled = page * 8 + 8 < words.length
        for (i in 8..9) candidates[i].alpha = if (candidates[i].isEnabled) 1f else 0.45f
        if (wasSelecting) (if (words.isEmpty()) letterKeys[0] else candidates[0]).requestFocus()
    }
}
