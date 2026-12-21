package tv.kazumi

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import org.json.JSONArray

// GridView owns one focus target. Rebinding children never removes it from the window.
class Tiles<T>(val screen: Screen, private val columns: Int,
               private val render: (T, View?) -> View, private val choose: (Int, T) -> Unit) :
    GridView(screen.tv) {
    private val items = mutableListOf<T>()
    var above: () -> View? = { screen.initial }
    var nearEnd: () -> Unit = {}
    private val cells = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(i: Int) = items[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup) = render(items[i], old)
    }

    init {
        id = View.generateViewId()
        numColumns = columns
        verticalSpacing = screen.dp(9)
        horizontalSpacing = screen.dp(10)
        selector = ColorDrawable(Color.TRANSPARENT)
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        adapter = cells
        isVerticalScrollBarEnabled = false
        setOnItemClickListener { _, _, i, _ -> items.getOrNull(i)?.let { choose(i, it) } }
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>) {}
            override fun onItemSelected(p: AdapterView<*>, v: View?, i: Int, id: Long) {
                if (i >= items.size - columns * 2) nearEnd()
            }
        }
        setOnScrollListener(object : OnScrollListener {
            override fun onScrollStateChanged(v: AbsListView?, state: Int) {}
            override fun onScroll(v: AbsListView?, start: Int, visible: Int, total: Int) {
                if (total > 0 && visible > 0 && start + visible >= total - columns) nearEnd()
            }
        })
    }

    fun replace(values: List<T>, selected: Int = 0) {
        if (values.isEmpty() && hasFocus()) above()?.requestFocus()
        items.clear()
        items.addAll(values)
        cells.notifyDataSetChanged()
        if (items.isNotEmpty()) setSelection(selected.coerceIn(items.indices))
    }

    fun append(values: List<T>) {
        if (values.isEmpty()) return
        items.addAll(values)
        cells.notifyDataSetChanged()
        post {
            if (isShown && childCount > 0 && lastVisiblePosition >= count - columns - 1) nearEnd()
        }
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        val pos = selectedItemPosition
        if (code == KeyEvent.KEYCODE_DPAD_UP && pos < columns) {
            above()?.requestFocus()
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_DOWN && pos + columns * 2 >= count) nearEnd()
        if (code == KeyEvent.KEYCODE_DPAD_DOWN && pos + columns >= count) {
            val bottom = (count - 1) / columns * columns
            if (pos < bottom) setSelection(count - 1)
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT && pos % columns == 0 ||
            code == KeyEvent.KEYCODE_DPAD_RIGHT && (pos % columns == columns - 1 || pos == count - 1)) return true
        return super.onKeyDown(code, e)
    }
}

fun Screen.tile(text: String, old: View?, secondary: Boolean = false): View {
    return (old as? TextView ?: label("", 15).apply {
        gravity = Gravity.CENTER
        maxLines = if (secondary) 2 else 1
        ellipsize = TextUtils.TruncateAt.END
        layoutParams = AbsListView.LayoutParams(MATCH, dp(if (secondary) 62 else 44))
        surfaces(12)
        pad(8, 2)
    }).apply { this.text = text }
}

class Catalog(tv: MainActivity, private val startQuery: String? = null) : Screen(tv) {
    private val search = startQuery != null
    private val body = shell(if (search) Tab.SEARCH else Tab.HOME)
    private val status = label("", 13, SOFT)
    private val columns = (tv.resources.configuration.screenWidthDp / 124).coerceIn(5, 9)
    private val grid = Tiles<Subject>(this, columns, ::poster) { _, subject -> tv.push(Detail(tv, subject)) }
    private var field: TvInput? = null
    private var go: TextView? = null
    private var query = startQuery
    private var job: Job? = null
    private var version = 0
    private var loading = false
    private var more = true
    private var failed = false
    private var offset = 0
    private var feed: Bangumi.Feed? = null
    private val ids = mutableSetOf<Int>()

    override fun start() {
        if (search) {
            val line = row()
            val input = TvInput(tv, "输入番剧名，按确定打开键盘")
            field = input
            input.setText(query)
            input.setSelection(input.length())
            val button = chip("搜索") { submit(input.text.toString()) }
            go = button
            input.submit = { submit(input.text.toString()) }
            input.leave = { button.requestFocus() }
            button.setOnKeyListener { _, key, e ->
                if (e.action == KeyEvent.ACTION_DOWN && key == KeyEvent.KEYCODE_DPAD_DOWN && grid.count > 0) {
                    grid.requestFocus()
                    true
                } else false
            }
            line.put(input, 0, dp(42), 1f)
            line.put(button, dp(84), dp(42), gap = 10)
            line.put(chip("扫码输入") { scanInput(input, search = true) }, dp(108), dp(42), gap = 8)
            line.put(chip("键盘") {
                pick("选择输入方式", listOf("遥控键盘", "系统键盘", "选择系统输入法")) {
                    when (it) {
                        0 -> input.remoteKeyboard()
                        1 -> input.systemKeyboard()
                        2 -> tv.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                            .showInputMethodPicker()
                    }
                }
            }, dp(76), dp(42), gap = 8)
            line.put(chip("记录") { recent() }, dp(84), dp(42), gap = 8)
            linkRow(line, first = true)
            body.put(line, MATCH, dp(52))
            grid.above = { go }
            initial = if (query.isNullOrEmpty()) input else button
        }
        body.put(status, MATCH, dp(28))
        body.put(grid, MATCH, 0, 1f)
        grid.nearEnd = { if (!failed && tv.current == this) load() }
        if (!search || !query.isNullOrEmpty()) load()
        else status.text = "按确定打开键盘，或选「扫码输入」用手机搜索"
    }

    private fun recent() {
        val list = JSONArray(prefs.getString("queries", "[]")).strings()
        if (list.isEmpty()) { tv.toast("还没有搜索记录"); return }
        pick("最近搜索", list + "清空记录") {
            if (it == list.size) prefs.edit().remove("queries").apply() else submit(list[it])
        }
    }

    override fun activate() {
        if (search) field?.requestFocus() else if (failed || grid.count == 0) load() else top()
    }

    private fun submit(value: String) {
        val text = value.trim()
        if (text.isEmpty()) { field?.requestFocus(); return }
        val history = JSONArray(prefs.getString("queries", "[]")).strings()
        prefs.edit().putString("queries", JSONArray((listOf(text) + history).distinct().take(10)).toString()).apply()
        go?.requestFocus()
        field?.setText(text)
        field?.setSelection(text.length)
        version++
        job?.cancel()
        query = text
        offset = 0
        feed = null
        more = true
        loading = false
        ids.clear()
        grid.replace(emptyList())
        load()
    }

    private fun load() {
        if (loading || !more || search && query.isNullOrBlank()) return
        val token = version
        val current = query
        val from = offset
        val provider = feed
        val limit = if (search) 20 else 24
        failed = false
        loading = true
        status.text = if (offset == 0) "正在加载…" else "正在加载下一页…"
        job = scope.launch {
            try {
                val page = withContext(Dispatchers.IO) { Bangumi.page(current, from, limit, provider) }
                if (version != token) return@launch
                val fresh = page.items.filter { ids.add(it.id) }
                feed = page.feed
                offset += page.count
                more = page.more && fresh.isNotEmpty()
                grid.append(fresh)
                status.text = when {
                    grid.count == 0 -> "没有找到匹配的番剧"
                    search -> "搜索结果  ·  ${grid.count} 部"
                    else -> "热门推荐  ·  ${grid.count} 部" + if (more) "" else "  ·  已到底"
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                failed = true
                status.text = e.hint() + if (from > 0) "，在最后一行按下重试" else "，选择${if (search) "搜索" else "首页"}重试"
            } finally { if (version == token) loading = false }
        }
    }

    private fun poster(item: Subject, old: View?): View {
        val card = old as? LinearLayout ?: column().apply {
            surfaces(10)
            pad(4)
            val height = ((tv.resources.configuration.screenWidthDp - 60) / columns * 1.26).toInt()
            put(ImageView(tv).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, MATCH, dp(height))
            put(label("", 13).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, MATCH, dp(28))
        }
        tv.covers.bind(card.getChildAt(0) as ImageView, item.image)
        (card.getChildAt(1) as TextView).text = item.title
        return card
    }

    fun top() {
        grid.setSelection(0)
        initial?.requestFocus()
    }

    override fun key(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (failed && grid.hasFocus() && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
            grid.selectedItemPosition + columns >= grid.count) {
            load()
            return true
        }
        if (!search && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !grid.hasFocus() && grid.count > 0) {
            grid.requestFocus()
            return true
        }
        return false
    }

    override fun back(): Boolean {
        if (!search && (grid.hasFocus() || grid.firstVisiblePosition > 0 || initial?.isFocused != true)) {
            top()
            return true
        }
        return false
    }
}

private class TagFlow @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {
    private val gap = context.dp(7)
    private val heightSpec = MeasureSpec.makeMeasureSpec(context.dp(35), MeasureSpec.EXACTLY)

    override fun onMeasure(widthSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val childWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST)
        for (i in 0 until childCount) getChildAt(i).measure(childWidth, heightSpec)
        setMeasuredDimension(width, arrange(width, false))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        arrange(r - l, true)
    }

    private fun arrange(width: Int, layout: Boolean): Int {
        var x = 0
        var y = 0
        var bottom = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (x > 0 && x + child.measuredWidth > width) {
                x = 0
                y = bottom + gap
            }
            bottom = y + child.measuredHeight
            if (layout) child.layout(x, y, x + child.measuredWidth, bottom)
            x += child.measuredWidth + gap
        }
        return bottom
    }

    fun move(code: Int, above: View): Boolean {
        val from = focusedChild ?: return false
        val i = indexOfChild(from)
        val target = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> getChildAt(i - 1)?.takeIf { it.top == from.top }
            KeyEvent.KEYCODE_DPAD_RIGHT -> getChildAt(i + 1)?.takeIf { it.top == from.top }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val up = code == KeyEvent.KEYCODE_DPAD_UP
                val children = (0 until childCount).map(::getChildAt)
                val row = if (up) children.lastOrNull { it.top < from.top } else children.firstOrNull { it.top > from.top }
                if (row == null) { if (up) above.requestFocus(); return true }
                children.filter { it.top == row.top }.minByOrNull {
                    kotlin.math.abs(it.left + it.right - from.left - from.right)
                }
            }
            else -> return false
        }
        target?.requestFocus()
        return true
    }
}

class Detail(tv: MainActivity, private var subject: Subject) : Screen(tv) {
    private val summary = label("", 15, 0xffd0d8e5.toInt())
    private val tags = TagFlow(tv)
    private val meta = label("", 14, 0xffbdcce1.toInt())
    private val watch = chip("立即观看") { tv.push(Sources(tv, subject)) }
    private val follow = chip("追番") { changeStatus() }
    private val poster = ImageView(tv).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val backdrop = ImageView(tv).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val scroll = ScrollView(tv)
    private var aboveTags: View = watch
    private var lastTag: View? = null
    private var shownTags = emptyList<String>()

    private fun bindPoster() {
        tv.covers.bind(poster, subject.image) { bitmap ->
            scope.launch { backdrop.setImageBitmap(bitmap.posterBackdrop()) }
        }
    }

    override fun start() {
        view.addView(backdrop, MATCH, MATCH)
        view.addView(View(tv).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x65060910, 0xb00a0d15.toInt(), 0xe00a0d15.toInt()))
        }, MATCH, MATCH)
        val line = row().apply { pad(36, 22) }
        view.addView(line)
        bindPoster()
        line.put(poster, dp((tv.resources.configuration.screenWidthDp / 4).coerceIn(162, 236)), MATCH)
        val content = column().apply { gravity = Gravity.CENTER_VERTICAL }
        scroll.apply {
            isFocusable = false
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            isSmoothScrollingEnabled = false
            addView(content)
        }
        line.put(scroll, 0, MATCH, 1f, 30)
        content.put(label(subject.title, 26).apply { maxLines = 2 }, MATCH)
        content.put(meta, MATCH, dp(36))
        content.put(summary.apply {
            maxLines = if (tv.resources.configuration.screenHeightDp < 460) 4 else 6
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(3).toFloat(), 1f)
        }, MATCH)
        val actions = row()
        actions.put(watch, dp(136), dp(42))
        actions.put(follow, dp(108), dp(42), gap = 10)
        linkRow(actions)
        content.put(actions, MATCH, dp(48), gap = 14)
        content.put(tags, MATCH, WRAP, gap = 10)
        initial = watch
        refresh()
        scope.launch {
            try {
                val item = withContext(Dispatchers.IO) { Bangumi.detail(subject.id) }
                subject = item.copy(image = item.image.ifBlank { subject.image },
                    summary = item.summary.ifBlank { subject.summary }, tags = item.tags.ifEmpty { subject.tags })
                if (poster.drawable == null) bindPoster()
                refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (subject.summary.isBlank()) summary.text = "简介暂时不可用" }
        }
    }

    private fun refresh() {
        summary.text = subject.summary.ifBlank { "暂无简介" }
        meta.text = listOf(subject.date, subject.score.takeIf { it.isNotBlank() && it != "0" }
            ?.let { "评分 $it" }.orEmpty()).filter(String::isNotBlank).joinToString("    ·    ")
        follow.text = Sync.states[tv.sync.state(subject.id)]
        if (shownTags == subject.tags) return
        val focused = tags.hasFocus()
        val previous = (lastTag as? TextView)?.text?.toString()
        shownTags = subject.tags
        lastTag = null
        tags.removeAllViews()
        subject.tags.forEach { tag ->
            val button = chip(tag) { tv.push(Catalog(tv, "tag:\"$tag\"")) }.apply {
                textSize = 14f
                pad(13, 0)
                setOnFocusChangeListener { v, gain -> if (gain) lastTag = v }
            }
            tags.addView(button)
            if (tag == previous) lastTag = button
        }
        if (previous != null) {
            val target = lastTag ?: tags.getChildAt(0) ?: watch
            if (focused) target.requestFocus()
            if (lastFocus != null && lastFocus !== watch && lastFocus !== follow) lastFocus = target
        }
    }

    override fun key(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val code = event.keyCode
        if (tags.hasFocus()) return tags.move(code, aboveTags)
        if (code == KeyEvent.KEYCODE_DPAD_UP) { scroll.scrollTo(0, 0); return true }
        if (code != KeyEvent.KEYCODE_DPAD_DOWN) return false
        aboveTags = if (follow.isFocused) follow else watch
        (lastTag ?: tags.getChildAt(0))?.requestFocus()
        return true
    }

    private fun changeStatus() {
        pick("追番状态", Sync.states.drop(1), tv.sync.state(subject.id) - 1) {
            tv.sync.mark(subject.id, it + 1)
            follow.text = Sync.states[it + 1]
            tv.autoSync()
        }
    }
}
