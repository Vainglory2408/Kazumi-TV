package tv.kazumi

import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

private val weekNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
private val seasonNames = listOf("冬季", "春季", "夏季", "秋季")

private fun Screen.posterCard(subject: Subject, caption: String, old: View?): View {
    val columns = (tv.resources.configuration.screenWidthDp / 124).coerceIn(5, 9)
    val card = old as? LinearLayout ?: column().apply {
        surfaces(10)
        pad(4)
        val height = ((tv.resources.configuration.screenWidthDp - 60) / columns * 1.26).toInt()
        put(ImageView(tv).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, MATCH, dp(height))
        put(label("", 13).apply {
            gravity = android.view.Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, MATCH, dp(38))
    }
    tv.covers.bind(card.getChildAt(0) as ImageView, subject.image)
    (card.getChildAt(1) as TextView).text = if (caption.isBlank()) subject.title
        else "${subject.title}\n$caption"
    return card
}

class SchedulePage(tv: MainActivity) : Screen(tv) {
    private val body = shell(Tab.SCHEDULE)
    private val status = label("", 13, SOFT)
    private val previous = chip("‹ 上一季") { shiftSeason(-1) }
    private val season = chip("") { chooseSeason() }
    private val next = chip("下一季 ›") { shiftSeason(1) }
    private val today = chip("今天") {
        val now = Calendar.getInstance()
        selectSeason(now.get(Calendar.YEAR), now.get(Calendar.MONTH) / 3)
        dayButtons[selected].requestFocus()
    }
    private val refresh = chip("刷新") { if (!loading) load() }
    private val columns = (tv.resources.configuration.screenWidthDp / 124).coerceIn(5, 9)
    private val grid = Tiles<Subject>(this, columns, { item, old -> posterCard(item, "", old) }) { _, subject ->
        tv.push(Detail(tv, subject))
    }
    private val dayButtons = mutableListOf<TextView>()
    private var seasonYear = Calendar.getInstance().get(Calendar.YEAR)
    private var seasonIndex = Calendar.getInstance().get(Calendar.MONTH) / 3
    private var selected = ((Calendar.getInstance().get(Calendar.DAY_OF_WEEK) + 5) % 7)
    private var calendar = emptyList<List<Subject>>()
    private var job: Job? = null
    private var loading = false
    private var failure: String? = null
    private var generation = 0

    override fun start() {
        val seasonRow = row()
        seasonRow.put(previous, dp(104), dp(38))
        seasonRow.put(season, 0, dp(38), 1f, gap = 8)
        seasonRow.put(next, dp(104), dp(38), gap = 8)
        seasonRow.put(today, dp(72), dp(38), gap = 8)
        seasonRow.put(refresh, dp(72), dp(38), gap = 8)
        linkRow(seasonRow, first = true)
        updateSeasonLabel()
        body.put(seasonRow, MATCH, dp(48))

        val days = row()
        weekNames.forEachIndexed { index, name ->
            val button = chip(name) { selectDay(index) }.apply { isSelected = index == selected }
            dayButtons.add(button)
            days.put(button, 0, dp(38), 1f, gap = 6)
            button.setOnKeyListener { _, code, event ->
                if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (index != selected) selectDay(index)
                    if (grid.count > 0) grid.requestFocus()
                    true
                } else false
            }
        }
        linkRow(days)
        dayButtons.forEach { it.nextFocusUpId = season.id }
        listOf(previous, season, next, today, refresh).forEach { button ->
            button.setOnKeyListener { _, code, event ->
                event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN &&
                    dayButtons[selected].requestFocus()
            }
        }
        initial = dayButtons[selected]
        grid.above = { dayButtons.getOrNull(selected) ?: initial }
        body.put(days, MATCH, dp(48))
        body.put(status, MATCH, dp(28))
        body.put(grid, MATCH, 0, 1f)
        load()
    }

    private fun seasonLabel(year: Int = seasonYear, index: Int = seasonIndex) =
        "${year}年${seasonNames[index]}"

    private fun updateSeasonLabel() {
        season.text = seasonLabel()
    }

    private fun currentSeason() = Calendar.getInstance().let {
        seasonYear == it.get(Calendar.YEAR) && seasonIndex == it.get(Calendar.MONTH) / 3
    }

    private fun seasonRange(): Pair<String, String> {
        val startYear = if (seasonIndex == 0) seasonYear - 1 else seasonYear
        val startMonth = if (seasonIndex == 0) 12 else seasonIndex * 3
        val endMonth = (seasonIndex + 1) * 3
        fun date(year: Int, month: Int) = "$year-${month.toString().padStart(2, '0')}-01"
        return date(startYear, startMonth) to date(seasonYear, endMonth)
    }

    private fun chooseSeason() {
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)
        val latestYear = nowYear + 2
        val options = (0 until 22).flatMap { yearOffset ->
            seasonNames.indices.map { index -> seasonLabel(latestYear - yearOffset, index) }
        }
        val chosen = (latestYear - seasonYear) * seasonNames.size + seasonIndex
        pick("放送季度", options, chosen) { index ->
            selectSeason(latestYear - index / seasonNames.size, index % seasonNames.size)
        }
    }

    private fun shiftSeason(delta: Int) {
        var year = seasonYear
        var index = seasonIndex + delta
        if (index < 0) { year--; index = seasonNames.lastIndex }
        if (index > seasonNames.lastIndex) { year++; index = 0 }
        selectSeason(year, index)
    }

    private fun selectSeason(year: Int, index: Int) {
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)
        if (year !in (nowYear - 19)..(nowYear + 2)) {
            tv.toast("已到可选季度边界")
            return
        }
        val changed = year != seasonYear || index != seasonIndex
        seasonYear = year
        seasonIndex = index
        updateSeasonLabel()
        if (changed) calendar = emptyList()
        selectDay(if (currentSeason()) (Calendar.getInstance().get(Calendar.DAY_OF_WEEK) + 5) % 7 else 0)
        if (changed || failure != null) load()
    }

    private fun selectDay(index: Int) {
        selected = index
        initial = dayButtons[index]
        dayButtons.forEachIndexed { i, button -> button.isSelected = i == selected }
        showDay()
    }

    private fun showDay() {
        val items = calendar.getOrNull(selected).orEmpty()
        grid.replace(items)
        val isToday = currentSeason() && (Calendar.getInstance().get(Calendar.DAY_OF_WEEK) + 5) % 7 == selected
        val day = weekNames[selected] + if (isToday) " · 今天" else ""
        status.text = when {
            loading -> "正在读取${seasonLabel()}放送…"
            failure != null -> "时间表读取失败 · $failure，选择刷新重试"
            calendar.all { it.isEmpty() } -> "${seasonLabel()}暂无排期"
            items.isEmpty() -> "$day · 当天暂无放送"
            else -> "$day    ·    ${items.size} 部"
        }
    }

    private fun load() {
        val token = ++generation
        job?.cancel()
        val useCurrentCalendar = currentSeason()
        val range = seasonRange()
        loading = true
        failure = null
        showDay()
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (useCurrentCalendar) Bangumi.calendar() else Bangumi.seasonCalendar(range.first, range.second)
                }
                if (token == generation) calendar = result
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (token == generation) failure = e.hint() }
            finally {
                if (token == generation) {
                    loading = false
                    showDay()
                }
            }
        }
    }

    override fun activate() {
        if (failure != null) load() else initial?.requestFocus()
    }

    override fun close() {
        generation++
        job?.cancel()
        super.close()
    }
}

class FollowingPage(tv: MainActivity) : Screen(tv) {
    private val body = shell(Tab.FOLLOWING)
    private val status = label("", 13, SOFT)
    private val refresh = chip("刷新") { refreshList() }
    private val filters = listOf("全部" to 0, "想看" to 1, "看过" to 2, "在看" to 3, "搁置" to 4, "抛弃" to 5)
    private val filterButtons = mutableListOf<TextView>()
    private val columns = (tv.resources.configuration.screenWidthDp / 124).coerceIn(5, 9)
    private val grid = Tiles<CollectionItem>(this, columns, { item, old ->
        posterCard(item.subject, Sync.states[displayType(item)], old)
    }) { _, item -> tv.push(Detail(tv, item.subject)) }
    private val entries = mutableListOf<CollectionItem>()
    private val ids = mutableSetOf<Int>()
    private var selectedType = 0
    private var offset = 0
    private var more = true
    private var loading = false
    private var failed = false
    private var generation = 0
    private var job: Job? = null

    override fun start() {
        val header = row()
        header.put(status, 0, dp(42), 1f)
        header.put(refresh, dp(88), dp(38))
        body.put(header, MATCH, dp(52))
        linkRow(header, first = true)

        val tabs = row()
        filters.forEachIndexed { index, (name, type) ->
            val button = chip(name) { selectType(type) }.apply { isSelected = index == selectedType }
            filterButtons.add(button)
            tabs.put(button, 0, dp(38), 1f, gap = if (index == 0) 0 else 8)
        }
        linkRow(tabs)
        initial = if (tv.sync.vault.has("bangumi")) filterButtons.first() else refresh
        filterButtons.forEach { button ->
            button.nextFocusUpId = refresh.id
            button.setOnKeyListener { _, code, event ->
                if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (grid.count > 0) grid.requestFocus()
                    true
                } else false
            }
        }
        grid.above = { filterButtons.getOrNull(selectedType) ?: initial }
        grid.nearEnd = { if (!failed && more && tv.current == this) load() }
        body.put(tabs, MATCH, dp(48))
        body.put(grid, MATCH, 0, 1f)
        refreshList()
    }

    private fun displayType(item: CollectionItem) = tv.sync.pendingType(item.subject.id) ?: item.type

    private fun selectType(type: Int) {
        selectedType = type.coerceIn(0, filters.lastIndex)
        filterButtons.forEachIndexed { index, button -> button.isSelected = filters[index].second == selectedType }
        renderLoaded()
        if (grid.count == 0 && more && !loading && tv.sync.vault.has("bangumi")) load()
    }

    private fun renderLoaded() {
        val visible = entries.filter { selectedType == 0 || displayType(it) == selectedType }
        grid.replace(visible)
        updateStatus()
    }

    private fun updateStatus() {
        status.text = when {
            !tv.sync.vault.has("bangumi") -> "连接 Bangumi 后显示账号收藏"
            loading && grid.count == 0 -> "正在读取收藏…"
            failed -> "收藏读取失败，选择刷新重试"
            grid.count == 0 && more -> "正在查找此分类…"
            grid.count == 0 -> "这个分类还没有收藏"
            more -> "${grid.count} 部    ·    下移到列表末尾继续加载"
            else -> "${grid.count} 部    ·    已加载全部收藏"
        }
    }

    private fun refreshList() {
        job?.cancel()
        generation++
        offset = 0
        more = true
        loading = false
        failed = false
        entries.clear()
        ids.clear()
        grid.replace(emptyList())
        if (!tv.sync.vault.has("bangumi")) {
            refresh.text = "连接"
            refresh.setOnClickListener { tv.tab(Tab.SYNC) }
            updateStatus()
            return
        }
        refresh.text = "刷新"
        refresh.setOnClickListener { refreshList() }
        load()
    }

    private fun load() {
        if (loading || !more || !tv.sync.vault.has("bangumi")) return
        loading = true
        failed = false
        val token = generation
        val from = offset
        val username = prefs.getString("username", "").orEmpty()
        val accessToken = try { tv.sync.vault.read("bangumi") } catch (_: Exception) {
            loading = false
            failed = true
            updateStatus()
            return
        }
        updateStatus()
        var continueForFilter = false
        job = scope.launch {
            try {
                val page = withContext(Dispatchers.IO) { Bangumi.collections(username, accessToken, from) }
                if (token != generation) return@launch
                page.items.forEach { if (ids.add(it.subject.id)) entries.add(it) }
                offset += page.count
                more = page.more && page.count > 0
                renderLoaded()
                continueForFilter = grid.count == 0 && more
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally {
                if (token == generation) {
                    loading = false
                    updateStatus()
                    if (continueForFilter && more) load()
                }
            }
        }
    }

    override fun revealed(page: Screen) {
        if (page is Detail) {
            renderLoaded()
            if (grid.count == 0) {
                lastFocus = filterButtons.getOrNull(selectedType)
                if (more && !loading) load()
            }
        }
    }

    override fun activate() {
        if (failed) refreshList() else initial?.requestFocus()
    }

    override fun close() {
        job?.cancel()
        super.close()
    }
}
