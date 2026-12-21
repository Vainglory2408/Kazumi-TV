package tv.kazumi

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*

const val INK = 0xff0b0d10.toInt()
const val PANEL = 0xff1a1e26.toInt()
const val BLUE = 0xff4c8dff.toInt()
const val SOFT = 0xffa4aec2.toInt()
const val WHITE = 0xfff4f7ff.toInt()
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
fun Context.dp(n: Int) = (resources.displayMetrics.density * n + 0.5f).toInt()

fun View.pad(x: Int, y: Int = x) =
    setPadding(context.dp(x), context.dp(y), context.dp(x), context.dp(y))

fun LinearLayout.put(child: View, width: Int = WRAP, height: Int = WRAP, weight: Float = 0f, gap: Int = 0) {
    addView(child, LinearLayout.LayoutParams(width, height, weight).apply {
        if (orientation == LinearLayout.HORIZONTAL) marginStart = context.dp(gap)
        else topMargin = context.dp(gap)
    })
}

fun View.surfaces(radius: Int = 24, card: Boolean = false) {
    fun shape(fill: Int, stroke: Int) = GradientDrawable().apply {
        cornerRadius = context.dp(radius).toFloat()
        setColor(fill)
        setStroke(context.dp(2), stroke)
    }
    background = StateListDrawable().apply {
        val focused = shape(if (card) 0xff223755.toInt() else 0xff245bc3.toInt(), 0xff97c4ff.toInt())
        addState(intArrayOf(android.R.attr.state_focused), focused)
        addState(intArrayOf(android.R.attr.state_pressed), focused)
        addState(intArrayOf(android.R.attr.state_selected), shape(0xff223653.toInt(), BLUE))
        addState(intArrayOf(), shape(PANEL, Color.TRANSPARENT))
    }
}

class TvInput(context: Context, hintText: String, val secret: Boolean = false,
              val preferPinyin: Boolean = false) : EditText(context) {
    private val prefs get() = (context as MainActivity).prefs
    private var remote: RemoteKeyboard? = null
    private val keyboard get() = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    var editing = false
        private set
    var submit: () -> Unit = {}
    var leave: () -> Unit = {}
    private var attempt = 0

    init {
        id = View.generateViewId()
        hint = hintText
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_TEXT_VARIATION_NORMAL
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        setTextColor(WHITE)
        setHintTextColor(SOFT)
        textSize = 16f
        setSelectAllOnFocus(false)
        isFocusableInTouchMode = true
        showSoftInputOnFocus = false
        surfaces()
        pad(18, 0)
        setOnClickListener { edit() }
        setOnEditorActionListener { _, action, e ->
            when {
                action == EditorInfo.IME_ACTION_NEXT -> { dismissEditor(); leave(); true }
                action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE ||
                    action == EditorInfo.IME_ACTION_GO ||
                    (e?.keyCode == KeyEvent.KEYCODE_ENTER && e.action == KeyEvent.ACTION_DOWN) -> {
                    dismissEditor()
                    submit()
                    true
                }
                else -> false
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            setOnApplyWindowInsetsListener { _, insets ->
                val visible = insets.isVisible(WindowInsets.Type.ime())
                if (imeWasVisible && !visible && isFocused) editing = false
                imeWasVisible = visible
                insets
            }
        }
    }

    private var imeWasVisible = false

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && isFocused && editing) edit()
    }

    override fun onFocusChanged(gain: Boolean, direction: Int, rect: Rect?) {
        super.onFocusChanged(gain, direction, rect)
        if (!gain) dismissEditor()
    }

    fun edit() {
        if (remote != null || !isFocused && !requestFocus()) return
        editing = true
        val token = ++attempt
        post {
            if (!isFocused || !hasWindowFocus() || token != attempt) return@post
            if (prefs.getBoolean("remoteKeys", false)) { remoteKeyboard(); return@post }
            if (Build.VERSION.SDK_INT >= 30) windowInsetsController?.show(WindowInsets.Type.ime())
            if (!keyboard.showSoftInput(this, 0)) postDelayed({
                if (isFocused && token == attempt && !keyboard.showSoftInput(this, 0)) {
                    remoteKeyboard()
                }
            }, 180)
        }
    }

    fun remoteKeyboard() {
        if (remote != null || !isAttachedToWindow) return
        prefs.edit().putBoolean("remoteKeys", true).apply()
        if (!isFocused && !requestFocus()) return
        dismissEditor()
        RemoteKeyboard(this).also { remote = it; it.show() }
    }

    fun remoteClosed(dlg: RemoteKeyboard) {
        if (remote === dlg) remote = null
    }

    fun systemKeyboard() {
        prefs.edit().putBoolean("remoteKeys", false).apply()
        remote = null
        edit()
    }

    override fun onDetachedFromWindow() {
        remote?.close()
        remote = null
        super.onDetachedFromWindow()
    }

    fun dismissEditor(): Boolean {
        ++attempt
        val active = editing
        editing = false
        if (active) keyboard.hideSoftInputFromWindow(windowToken, 0)
        return active
    }

    override fun onKeyPreIme(code: Int, e: KeyEvent): Boolean {
        // IME owns the first Back, including candidate lists on TV keyboards.
        if (code == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP && editing) {
            val token = attempt
            post { if (token == attempt && isFocused && !imeWasVisible) editing = false }
        }
        return super.onKeyPreIme(code, e)
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        // This callback is after the IME. A TV IME that navigates its own keys consumes D-pad first.
        if (editing && code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER) {
            if (e.repeatCount == 0) remoteKeyboard()
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_MENU -> {
                if (e.repeatCount == 0) keyboard.showInputMethodPicker()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (e.repeatCount == 0) edit()
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) {
                    if (editing) { dismissEditor(); submit() } else edit()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> { dismissEditor(); leave(); return true }
            KeyEvent.KEYCODE_DPAD_UP -> {
                val target = focusSearch(FOCUS_UP)
                if (target != null) {
                    dismissEditor()
                    target.requestFocus()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (!editing) {
                dismissEditor()
                if (focusSearch(FOCUS_RIGHT)?.requestFocus() != true) leave()
                return true
            }
        }
        return super.onKeyDown(code, e)
    }
}

abstract class Screen(val tv: MainActivity) {
    val view = FrameLayout(tv).apply { setBackgroundColor(INK) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val prefs get() = tv.prefs
    val library get() = tv.library
    var lastFocus: View? = null
    var initial: View? = null
    var tabButton: View? = null
        private set
    private var tabEntry: View? = null
    private var dialog: AlertDialog? = null
    fun dp(n: Int) = tv.dp(n)
    fun row() = LinearLayout(tv).apply { gravity = Gravity.CENTER_VERTICAL }
    fun column() = LinearLayout(tv).apply { orientation = LinearLayout.VERTICAL }
    fun label(value: String, size: Int = 15, color: Int = WHITE) = TextView(tv).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
    }

    fun chip(value: String, action: () -> Unit) = label(value).apply {
        id = View.generateViewId()
        gravity = Gravity.CENTER
        isFocusable = true
        isFocusableInTouchMode = true
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        surfaces()
        pad(16, 0)
        minHeight = dp(38)
        setOnClickListener { action() }
    }

    fun panel(title: String): LinearLayout {
        val container = column().apply { pad(34, 24) }
        view.addView(container)
        container.put(label(title, 23), MATCH, dp(44))
        return container
    }

    fun shell(selected: Int): LinearLayout {
        val body = column().apply { pad(30, 16) }
        view.addView(body)
        val bar = row()
        bar.put(label("Kazumi", 24).apply { setTextColor(0xff95bcff.toInt()) }, 0, dp(46), 1f)
        listOf("首页", "时间表", "追番", "历史", "规则", "同步", "搜索").forEachIndexed { index, name ->
            val item = chip(name) { if (tv.current == this && index == selected) activate() else tv.tab(index) }
            item.isSelected = index == selected
            if (item.isSelected) { initial = item; tabButton = item }
            item.setOnKeyListener { _, code, e ->
                if (e.action != KeyEvent.ACTION_DOWN) false else when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> index == 0
                    KeyEvent.KEYCODE_DPAD_RIGHT -> index == 6
                    KeyEvent.KEYCODE_DPAD_UP -> true
                    KeyEvent.KEYCODE_DPAD_DOWN -> tabEntry?.requestFocus() == true
                    else -> false
                }
            }
            bar.put(item, dp(78), dp(38), gap = 6)
        }
        body.put(bar, MATCH, dp(50))
        return body
    }

    fun linkRow(row: LinearLayout, first: Boolean = false) {
        val actions = (0 until row.childCount).map(row::getChildAt).filter { it.isFocusable }
        if (first) tabEntry = actions.firstOrNull()
        actions.forEachIndexed { i, child ->
            child.nextFocusLeftId = actions.getOrNull(i-1)?.id ?: child.id
            child.nextFocusRightId = actions.getOrNull(i+1)?.id ?: child.id
            if (first) child.nextFocusUpId = tabButton?.id ?: child.id
        }
    }

    fun pick(title: String, items: List<String>, selected: Int = -1, chosen: (Int) -> Unit) {
        if (items.isEmpty()) return
        val dlg = AlertDialog.Builder(tv).setTitle(title)
            .setSingleChoiceItems(items.toTypedArray(), selected) { d, i ->
                d.dismiss()
                chosen(i)
            }.create()
        show(dlg)
        dlg.listView.apply {
            selector = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xff245bc3.toInt())
                setStroke(dp(2), 0xff97c4ff.toInt())
            }
            isFocusableInTouchMode = true
            // A dialog opened from an EditText can initially be in touch mode.
            // Select after its first layout so the first OK activates the highlighted row.
            post {
                if (dlg.isShowing) {
                    requestFocusFromTouch()
                    setSelection(selected.coerceIn(items.indices))
                }
            }
        }
    }

    fun show(dlg: AlertDialog) {
        dialog?.dismiss()
        dialog = dlg
        val before = view.findFocus()
        dlg.setOnDismissListener {
            if (dialog === dlg) {
                dialog = null
                if (tv.current == this && view.findFocus() == null) before?.requestFocus()
                modalClosed()
            }
        }
        dlg.show()
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(PANEL))
    }

    val modal get() = dialog?.isShowing == true

    fun form(title: String, fields: List<Pair<String, String>>, secret: Set<Int> = emptySet(),
             pinyin: Set<Int> = emptySet(), phone: PhoneAction? = null, save: (List<String>) -> Unit) {
        val box = column().apply { pad(18, 10) }
        val inputs = fields.mapIndexed { i, (hint, value) ->
            TvInput(tv, hint, i in secret, i in pinyin).also {
                it.setText(value)
                it.setSelection(it.length())
                it.imeOptions = (if (i == fields.lastIndex) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT) or
                    EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                box.put(label(hint, 12, SOFT), MATCH, dp(24))
                val line = row()
                line.put(it, 0, dp(40), 1f)
                if (phone == null && !it.secret) {
                    val input = it
                    line.put(chip("扫码输入") { scanInput(input) }, dp(108), dp(40), gap = 8)
                }
                linkRow(line)
                box.put(line, MATCH, dp(40))
            }
        }
        val dlg = AlertDialog.Builder(tv).setTitle(title)
            .setView(ScrollView(tv).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> save(inputs.map { it.text.toString() }) }
            .create()
        val scan = phone?.let { action ->
            require(action.fields.size == inputs.size && inputs.indices.all {
                inputs[it].secret == (action.fields[it].type == "password")
            })
            chip(if (inputs.size == 1) "扫码输入令牌" else "扫码填写地址、账号和密码") {
                inputs.forEach { it.dismissEditor() }
                receiveFields(action) { values ->
                    if (!dlg.isShowing) return@receiveFields
                    inputs.forEachIndexed { index, input ->
                        input.setText(values[index])
                        input.setSelection(input.length())
                    }
                    dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
                    tv.toast("已填写，请核对后按确定连接")
                }
            }.also { button ->
                box.addView(button, 0, LinearLayout.LayoutParams(MATCH, dp(40)))
                button.nextFocusDownId = inputs.first().id
                inputs.first().nextFocusUpId = button.id
            }
        }
        show(dlg)
        dlg.window?.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        inputs.forEachIndexed { i, input ->
            input.leave = { (inputs.getOrNull(i + 1) ?: dlg.getButton(AlertDialog.BUTTON_POSITIVE)).requestFocus() }
            input.submit = input.leave
        }
        (scan ?: inputs.first()).requestFocus()
    }

    fun confirm(title: String, action: () -> Unit) {
        val dlg = AlertDialog.Builder(tv).setTitle(title)
            .setNegativeButton("取消", null).setPositiveButton("确定") { _, _ -> action() }.create()
        show(dlg)
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
    }

    open fun restore() {
        if (lastFocus?.isShown != true || lastFocus?.requestFocus() != true) initial?.requestFocus()
    }
    open fun activate() {}
    abstract fun start()
    open fun revealed(page: Screen) {}
    open fun pause() {}
    open fun resume() {}
    open fun modalClosed() {}
    open fun key(event: KeyEvent): Boolean = false
    open fun back(): Boolean = false
    open fun close() {
        scope.cancel()
        dialog?.dismiss()
    }
}
