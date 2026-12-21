package tv.kazumi

import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

fun MainActivity.rules(): List<Rule> = JSONArray(prefs.getString("installed", "[]")).objects()
    .mapNotNull { runCatching { Rule(it) }.getOrNull() }

class RulesPage(tv: MainActivity) : Screen(tv) {
    private val body = shell(Tab.RULES)
    private val status = label("", 13, SOFT)
    private val installed = tv.rules().associateBy { it.name.lowercase() }.toMutableMap()
    private var repo = prefs.getString("repository", REPO) ?: REPO
    private val refresh = chip("刷新仓库") { load() }
    private val grid = Tiles<JSONObject>(this, 4, { item, old ->
        val local = installed[item.str("name").lowercase()]
        val state = when {
            local == null -> "可安装"
            local.config.str("version") != item.str("version") -> "可更新"
            else -> "已安装"
        }
        tile(item.str("name") + "\n" + state + "  ·  " + item.str("version"), old, true)
    }) { index, item -> options(index, item) }
    private var refreshJob: Job? = null
    private var catalog = listOf<JSONObject>()
    private var busy = false

    override fun start() {
        val actions = row()
        actions.put(refresh, dp(128), dp(38))
        actions.put(chip("仓库地址") {
            if (busy) return@chip
            form("规则仓库", listOf("填写原始文件目录或 index.json 地址，留空恢复默认" to repo)) { fields ->
                val url = fields[0].trim().ifBlank { REPO }.removeSuffix("/index.json").trimEnd('/') + "/"
                if (runCatching {
                    val uri = URI(url.webUrl())
                    require(uri.host != null && uri.host != "github.com" && uri.query == null && uri.fragment == null)
                }.isFailure) { tv.toast("地址无效，请使用 HTTP 或 HTTPS 文件目录"); return@form }
                repo = url
                refreshJob?.cancel()
                prefs.edit().putString("repository", repo).remove("catalog").apply()
                catalog = emptyList()
                display(0)
                load()
            }
        }, dp(128), dp(38), gap = 10)
        actions.put(status, 0, dp(44), 1f, 16)
        body.put(actions, MATCH, dp(60))
        linkRow(actions, first = true)
        grid.above = { refresh }
        body.put(grid, MATCH, 0, 1f)
        catalog = JSONArray(prefs.getString("catalog", "[]")).objects()
        display(0)
        load()
    }

    private fun display(i: Int) {
        val local = installed.values.map { it.config }
        grid.replace((catalog + local).distinctBy { it.str("name").lowercase() }, i)
    }

    // The public mirror can lag behind GitHub. Never send a custom repository to it.
    private suspend fun <T> download(file: String, read: (String, Boolean) -> T): T {
        val origin = repo
        val mirror = "https://raw.gitcode.com/gh_mirrors/ka/KazumiRules/raw/main/"
        val urls = if (origin == REPO) listOf(origin, mirror, origin) else List(3) { origin }
        for ((index, url) in urls.withIndex()) {
            if (index > 0) {
                status.text = "连接暂时不可用，正在重试（$index/2）…"
                delay(if (index == 1) 600 else 1500)
            }
            try {
                return withContext(Dispatchers.IO) {
                    read(Net.text(url + file, timeout = 4000), url != origin)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (index == urls.lastIndex || url == origin && !e.isTransientRequest()) throw e
            }
        }
        error("No repository")
    }

    private fun load() {
        if (busy || refreshJob?.isActive == true) return
        status.text = if (catalog.isEmpty()) "正在读取仓库…" else "正在刷新仓库…"
        refreshJob = scope.launch {
            try {
                val entries = download("index.json") { text, _ ->
                    JSONArray(text).objects().filter { it.str("name").isNotBlank() }.also { require(it.isNotEmpty()) }
                }
                val name = (grid.selectedItem as? JSONObject)?.str("name")
                catalog = entries
                prefs.edit().putString("catalog", JSONArray(entries).toString()).apply()
                display(entries.indexOfFirst { it.str("name") == name }.coerceAtLeast(0))
                status.text = "已安装 ${installed.size} 个，选中规则按确定管理"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status.text = e.hint() + if (catalog.isEmpty()) "，选择刷新仓库重试" else "，沿用上次的规则列表"
            }
        }
    }

    private fun options(index: Int, item: JSONObject) {
        if (busy) return
        val name = item.str("name")
        val key = name.lowercase()
        val actions = mutableListOf<String>()
        if (item in catalog) actions.add(if (key in installed) "更新规则" else "安装规则")
        if (key in installed) actions.add("卸载规则")
        pick(name, actions) { choice ->
            if (actions[choice] == "卸载规则") {
                confirm("卸载 $name？") { installed.remove(key); persist(index) }
                return@pick
            }
            refreshJob?.cancel()
            busy = true
            status.text = "正在安装 $name…"
            scope.launch {
                try {
                    val rule = download(name.encoded() + ".json") { text, mirror ->
                        Rule(JSONObject(text)).also {
                            require(it.name.equals(name, true))
                            if (mirror) require(it.config.str("version") == item.str("version"))
                        }
                    }
                    installed[key] = rule
                    persist(index)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { status.text = "安装失败  ·  " + e.hint() }
                finally { busy = false }
            }
        }
    }
    private fun persist(index: Int) {
        prefs.edit().putString("installed", JSONArray(installed.values.map { it.config }).toString()).apply()
        display(index)
        status.text = "已安装 ${installed.size} 个规则"
    }
}

// Episode numbers are one-based in history. Never silently substitute another season's episode.
private data class EpisodeIdentity(
    val scheme: String, val host: String, val port: Int, val path: String,
    val query: String, val fragment: String
)

private fun Watch.locate(roads: List<Road>, rule: Rule): Pair<Int, Int>? {
    val preferred = if (roadName.isBlank()) road else
        roads.indices.singleOrNull { roads[it].name == roadName }
            ?: road.takeIf { roads.getOrNull(it)?.name == roadName }
    if (page.isNotBlank()) {
        fun identity(raw: String) = runCatching {
            val base = java.net.URI(rule.base)
            val target = base.resolve(java.net.URI(raw)).normalize()
            require(target.scheme in listOf("http", "https") && !target.host.isNullOrBlank() &&
                target.userInfo == null)
            val scheme = if (target.host.equals(base.host, true) && target.port == base.port &&
                target.scheme in listOf("http", "https")) base.scheme.lowercase() else target.scheme.lowercase()
            EpisodeIdentity(scheme, target.host.lowercase(), target.port,
                target.rawPath.orEmpty().trimEnd('/').ifEmpty { "/" },
                target.rawQuery.orEmpty(), target.rawFragment.orEmpty())
        }.getOrNull()
        val url = identity(page)
        if (url != null) {
            val matches = roads.flatMapIndexed { r, list ->
                list.episodes.mapIndexedNotNull { i, item ->
                    if (identity(item.url) == url) r to i else null
                }
            }
            matches.singleOrNull { it.first == preferred }?.let { return it }
            if (matches.isNotEmpty()) return matches.singleOrNull()
        }
    }
    val r = preferred ?: return null
    val list = roads.getOrNull(r)?.episodes ?: return null
    val named = list.indices.filter { list[it].name.trim() == name.trim() }
    val index = named.singleOrNull() ?: (episode - 1).takeIf {
        it in list.indices && (it in named || page.isBlank() && name == "第 $episode 集")
    } ?: return null
    return r to index
}

class Sources(tv: MainActivity, private val subject: Subject, private val resumeEntry: Watch? = null) : Screen(tv) {
    private val body = panel(subject.title)
    private val sources = mutableListOf<Source>()
    private var source: Source? = null
    private var category: Category? = null
    private var seasons = listOf<Road>()
    private var road = 0
    private var chapterJob: Job? = null
    private var searchJob: Job? = null
    private var generation = 0
    private var playOnLoad = resumeEntry != null
    private var resumeNotice = ""
    private val status = label("", 14, SOFT)
    private val provider = chip("选择来源  ▾") { chooseSource() }
    private val group = chip("选择分类  ▾") { chooseGroup() }
    private val season = chip("选择分季  ▾") { chooseRoad() }
    private val episodes = Tiles<Episode>(this, 6, { item, old -> tile(item.name, old) }) { i, _ -> open(i) }

    override fun start() {
        val filters = row()
        filters.put(provider, 0, dp(42), 1f)
        filters.put(group, 0, dp(42), 1.5f, 10)
        filters.put(season, 0, dp(42), 1f, 10)
        filters.put(chip("重试") { search() }, dp(80), dp(42), gap = 10)
        body.put(filters, MATCH, dp(60))
        linkRow(filters)
        body.put(status, MATCH, dp(34))
        episodes.above = { season }
        body.put(episodes, MATCH, 0, 1f)
        initial = provider
        search()
    }

    private fun search() {
        searchJob?.cancel()
        searchJob = null
        chapterJob?.cancel()
        generation++
        sources.clear()
        source = null
        category = null
        resetEpisodes()
        provider.text = "选择来源  ▾"
        group.text = "选择分类  ▾"
        val rules = tv.rules()
        if (rules.isEmpty()) {
            status.text = "尚未安装规则，按确定前往规则仓库"
            return
        }
        status.text = "正在查询播放来源…"
        val resumeRule = rules.firstOrNull { it.name.equals(resumeEntry?.rule, ignoreCase = true) }
        val preferred = resumeEntry?.takeIf { playOnLoad && resumeRule != null && it.src.isNotBlank() }
        if (preferred != null) {
            val saved = Source(requireNotNull(resumeRule), listOf(Category(
                preferred.categoryName.ifBlank { subject.title }, preferred.src)))
            sources.add(saved)
            select(saved, saved.choices.first(), preferred)
            discover()
            return
        }
        resumeNotice = when {
            !playOnLoad || resumeEntry == null -> ""
            resumeRule == null -> "未安装原规则「${resumeEntry.rule}」，请选择来源。"
            else -> "历史缺少原分类，请手动选集。"
        }
        status.text = resumeNotice + "正在查询播放来源…"
        discover()
    }

    private fun discover() {
        if (searchJob != null) return
        val rules = tv.rules()
        searchJob = scope.launch {
            val limit = Semaphore(3)
            var failures = 0
            rules.map { rule ->
                launch {
                    val entries = try {
                        limit.withPermit {
                            val first = rule.search(tv, subject.title)
                            if (first.isEmpty() && subject.original.isNotBlank() && subject.original != subject.title)
                                rule.search(tv, subject.original) else first
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failures++; emptyList() }
                    if (entries.isEmpty()) return@launch
                    val i = sources.indexOfFirst { it.rule.name == rule.name }
                    if (i < 0) {
                        val choice = Source(rule, entries)
                        sources.add(choice)
                        if (source == null) select(choice, entries.first())
                    } else {
                        val prev = sources[i]
                        val choice = Source(rule, (entries + prev.choices).distinctBy { it.src })
                        sources[i] = choice
                        if (source == prev) {
                            source = choice
                            category = choice.choices.firstOrNull { it.src == category?.src } ?: category
                            group.text = "${category?.name}  ▾"
                        }
                    }
                }
            }.joinAll()
            if (sources.isEmpty()) status.text = resumeNotice + if (failures == rules.size)
                "来源请求失败，请检查网络、系统 WebView 或规则" else "没有匹配的片源，请在规则页安装其他规则"
        }
    }

    private fun chooseSource() {
        if (tv.rules().isEmpty()) { tv.push(RulesPage(tv)); return }
        val items = sources.toList()
        pick("播放来源", items.map { it.rule.name }, items.indexOf(source)) {
            playOnLoad = false
            select(items[it], items[it].choices.first())
        }
    }

    private fun chooseGroup() {
        val s = source ?: return
        pick("分类", s.choices.map { it.name }, s.choices.indexOf(category)) {
            playOnLoad = false
            select(s, s.choices[it])
        }
    }

    private fun chooseRoad() {
        if (seasons.isEmpty()) return
        pick("分季 / 线路", seasons.map { "${it.name}  ·  ${it.episodes.size} 集" }, road) {
            display(it, 0)
        }
    }

    private fun resetEpisodes() {
        seasons = emptyList()
        season.text = "选择分季  ▾"
        episodes.replace(emptyList())
    }

    private fun select(s: Source, item: Category, saved: Watch? = null) {
        if (saved == null) resumeNotice = ""
        source = s
        category = item
        provider.text = "${s.rule.name}  ▾"
        group.text = "${item.name}  ▾"
        resetEpisodes()
        val direct = saved?.takeIf { it.localPage && runCatching { it.page.webUrl() }.isSuccess }
        status.text = resumeNotice + if (saved == null) "正在获取分集…" else "正在恢复 ${s.rule.name}  ·  ${saved.name}…"
        val request = ++generation
        chapterJob?.cancel()
        val player = direct?.let {
            playOnLoad = false
            Playback(tv, subject, s.rule, item, null, it.road, it.episode - 1, it).also { page -> tv.push(page) }
        }
        chapterJob = scope.launch {
            try {
                val result = s.rule.roads(tv, item.src)
                if (request != generation) return@launch
                seasons = result
                if (result.isEmpty()) { status.text = "该分类没有分集，请更换来源或分类"; return@launch }
                val match = saved?.locate(result, s.rule)
                val index = match?.first ?: saved?.road?.takeIf { it in result.indices } ?: 0
                display(index, match?.second ?: 0)
                if (saved == null) return@launch
                if (match == null) {
                    status.text = "原线路或「${saved.name}」已变更，请手动选集"
                } else if (player != null) {
                    player.attachRoad(result[index], index, match.second)
                } else if (playOnLoad && tv.current == this@Sources && tv.foreground && !modal) {
                    playOnLoad = false
                    open(match.second, saved)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = "无法获取分集  ·  " + e.hint() + "，请重试或更换分类" }
            finally {
                if (saved != null && request == generation && isActive && tv.current == this@Sources) discover()
            }
        }
    }

    private fun display(index: Int, selected: Int) {
        road = index
        val set = seasons[index]
        season.text = "${set.name}  ▾"
        status.text = resumeNotice + "共 ${set.episodes.size} 集"
        episodes.replace(set.episodes, selected)
    }

    private fun open(index: Int, saved: Watch? = null) {
        val s = source ?: return
        val c = category ?: return
        val list = seasons.getOrNull(road) ?: return
        if (index !in list.episodes.indices) return
        playOnLoad = false
        tv.push(Playback(tv, subject, s.rule, c, list, road, index, saved))
    }

    override fun revealed(page: Screen) {
        if (page is RulesPage) search()
        if (page is Playback) {
            if (page.index in 0 until episodes.count) {
                episodes.setSelection(page.index)
                lastFocus = episodes
            } else lastFocus = provider
            discover()
        }
    }

    override fun key(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || episodes.hasFocus()) return false
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && episodes.count > 0) {
            episodes.requestFocus()
            return true
        }
        return false
    }
}
