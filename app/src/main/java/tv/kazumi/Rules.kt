package tv.kazumi

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

const val REPO = "https://raw.githubusercontent.com/Predidit/KazumiRules/main/"
data class Category(val name: String, val src: String)
data class Episode(val name: String, val url: String)
data class Road(val name: String, val episodes: List<Episode>)
data class Source(val rule: Rule, val choices: List<Category>)

class Rule(val config: JSONObject) {
    val name = config.getString("name").trim()
    val base = config.getString("baseURL").trim().webUrl()
    val agent = config.str("userAgent", BROWSER)
    val referer = config.str("referer", base)
    val headers = mapOf("User-Agent" to agent, "Referer" to referer)
    init {
        require(name.isNotBlank())
        listOf("search", "chapter").forEach { part ->
            if (config.str(part + "Mode") == "api") {
                config.getJSONObject(part + "ApiConfig").getJSONObject("request").getString("url").webUrl()
            } else {
                val fields = if (part == "search") listOf("searchURL", "searchList", "searchName", "searchResult")
                    else listOf("chapterRoads", "chapterResult")
                require(fields.all { config.str(it).isNotBlank() })
            }
        }
    }

    suspend fun search(tv: MainActivity, keyword: String): List<Category> = withContext(Dispatchers.IO) {
        val results = if (config.str("searchMode") == "api") {
            val c = config.getJSONObject("searchApiConfig")
            val data = api(c, mapOf("keyword" to keyword))
            path(data, c.str("listPath", "$.data[*]")).mapNotNull { node ->
                val title = value(node, c.str("namePath", "$.name"))
                val source = value(node, c.str("sourcePath", "$.url"))
                if (title.isBlank() || source.isBlank()) null else
                    Category(title, c.str("sourceTemplate").takeIf(String::isNotBlank)
                        ?.replace("@source", source.encoded()) ?: source)
            }
        } else {
            val url = config.getString("searchURL").replace("@keyword", keyword.encoded())
            val html = if (config.optBoolean("usePost")) Net.text(url.substringBefore('?'),
                headers + ("Content-Type" to "application/x-www-form-urlencoded"), url.substringAfter('?', ""))
                else Net.text(url, headers)
            xpath(tv, html, true).objects().map { Category(it.getString("name"), it.getString("url")) }
        }
        results.distinctBy { it.src.trim().trimEnd('/') }
    }

    suspend fun roads(tv: MainActivity, src: String): List<Road> = withContext(Dispatchers.IO) {
        if (config.str("chapterMode") == "api") return@withContext apiRoads(src)
        val html = Net.text(src.resolved(base), headers)
        xpath(tv, html, false).objects().mapIndexedNotNull { i, obj ->
            val items = obj.getJSONArray("items").objects().mapIndexedNotNull { n, item ->
                runCatching { Episode(item.str("name", "第${n+1}集"), item.getString("url").resolved(base)) }.getOrNull()
            }.distinctBy { it.url }
            if (items.isEmpty()) null else Road("线路 ${i+1}", items)
        }
    }

    // Evaluate selectors in an inert document, without loading remote markup as an active page.
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun xpath(tv: MainActivity, html: String, search: Boolean): JSONArray {
        require(html.length <= 3_000_000)
        val selectors = JSONArray(if (search) listOf(config.str("searchList"), config.str("searchName"),
            config.str("searchResult")) else listOf(config.str("chapterRoads"), config.str("chapterResult")))
        val script = """
            (function(html,q,search) {
              const doc = new DOMParser().parseFromString(html,'text/html');
              function select(node,p) {
                if (!p || p==='.') return [node];
                if (node!==doc && p[0]==='/') p='.'+p;
                let it=doc.evaluate(p,node,null,XPathResult.ORDERED_NODE_SNAPSHOT_TYPE,null), a=[];
                for(let i=0;i<it.snapshotLength && i<2000;i++) a.push(it.snapshotItem(i));
                return a;
              }
              function item(a,b) {
                if(!a||!b) return null;
                const url=(b.nodeType===2 ? b.value : b.getAttribute('href') || '').trim();
                const name=(a.textContent||'').trim();
                return url && (!search||name) ? {name:name,url:url}: null;
              }
              return select(doc,q[0]).map(n=>search?
                item(select(n,q[1])[0],select(n,q[2])[0]):
                {items:select(n,q[1]).map(x=>item(x,x)).filter(Boolean)}).filter(Boolean);
            })(${JSONObject.quote(html)},$selectors,$search)
        """.trimIndent()
        val raw = parserSlot.withPermit {
            withContext(Dispatchers.Main) {
                val web = WebView(tv)
                try {
                    web.settings.apply {
                        javaScriptEnabled = true
                        blockNetworkLoads = true
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    val result = CompletableDeferred<String>()
                    web.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(v: WebView, url: String) {
                            if (!result.isCompleted) v.evaluateJavascript(script) { result.complete(it ?: "null") }
                        }
                    }
                    web.loadData("<html></html>", "text/html", "UTF-8")
                    withTimeoutOrNull(10000) { result.await() } ?: error("XPath")
                } finally { web.destroy() }
            }
        }
        return JSONArray(raw)
    }

    private fun render(s: String, vars: Map<String, String>, encode: Boolean = false) =
        Regex("@([A-Za-z_][A-Za-z0-9_]*)").replace(s) { match ->
            val raw = vars[match.groupValues[1]] ?: return@replace match.value
            if (encode) raw.encoded() else raw
        }

    private fun params(url: String, query: JSONObject?, vars: Map<String, String>): String {
        val u = Uri.parse(render(url, vars, true)).buildUpon()
        query?.fields()?.forEach { (k,v) -> u.appendQueryParameter(k, render(v, vars)) }
        return u.build().toString()
    }

    private fun api(c: JSONObject, vars: Map<String, String>): Any {
        val req = c.getJSONObject("request")
        val url = params(req.getString("url"), req.optJSONObject("query"), vars)
        val h = headers.toMutableMap()
        req.optJSONObject("headers")?.fields()?.forEach { (k, v) -> h[k] = render(v, vars) }
        val post = req.str("method", "GET").uppercase(Locale.ROOT)
        require(post == "POST" || post == "GET")
        fun fill(x: Any): Any = when (x) {
            is String -> render(x, vars)
            is JSONObject -> JSONObject().also { copy -> x.keys().forEach { copy.put(it, fill(x.get(it))) } }
            is JSONArray -> JSONArray((0 until x.length()).map { fill(x.get(it)) })
            else -> x
        }
        val body = if (post != "POST") null else when (req.str("bodyType")) {
            "json" -> fill(req.get("body")).toString()
            "form" -> {
                h["Content-Type"] = "application/x-www-form-urlencoded"
                req.getJSONObject("body").fields().entries.joinToString("&") {
                    it.key.encoded() + "=" + render(it.value, vars).encoded()
                }
            }
            else -> ""
        }
        return JSONTokener(Net.text(url, h, body)).nextValue()
    }

    private fun path(root: Any, expr: String): List<Any> {
        require(expr.startsWith('$'))
        var values = listOf(root)
        var pos = 1
        while (pos < expr.length) {
            val token = pathToken.find(expr, pos)?.takeIf { it.range.first == pos } ?: error("JSONPath")
            val field = token.groupValues.drop(1).first { it.isNotEmpty() }.trim('\'','"')
            values = values.flatMap { v ->
                when {
                    v is JSONArray && field == "*" -> (0 until v.length()).mapNotNull { v.opt(it) }
                    v is JSONArray -> listOfNotNull(v.opt(field.toInt()))
                    v is JSONObject -> listOfNotNull(v.opt(field))
                    else -> emptyList()
                }
            }.filter { it !== JSONObject.NULL }
            pos = token.range.last + 1
        }
        return values
    }
    private fun value(root: Any, expr: String) = if (expr.isBlank()) ""
        else path(root, expr).firstOrNull()?.toString()?.trim().orEmpty()

    private fun apiRoads(src: String): List<Road> {
        val c = config.getJSONObject("chapterApiConfig")
        val vars = mutableMapOf("source" to src)
        val data = api(c, vars)
        c.optJSONObject("variables")?.fields()?.forEach { (k, p) -> vars[k] = value(data, p) }
        val page = c.optJSONObject("episodePage")
        fun ep(road: Int, index: Int, name: String, raw: String): Episode? {
            if (raw.isBlank() && page == null) return null
            val url = if (page == null) raw else params(page.getString("url"), page.optJSONObject("query"),
                vars + mapOf("episodeUrl" to raw, "roadIndex" to "$road", "roadNumber" to "${road+1}",
                    "episodeIndex" to "$index", "episodeNumber" to "${index+1}"))
            return runCatching { Episode(name.ifBlank { "第${index+1}集" }, url.resolved(base)) }.getOrNull()
        }
        val roads = if (c.str("format") == "delimited") {
            val sep = c.str("roadSeparator", "$$$")
            val names = value(data, c.str("roadNamesPath")).split(sep)
            value(data, c.getString("roadEpisodesPath")).split(sep).mapIndexed { i, road ->
                Road(names.getOrNull(i).orEmpty().ifBlank { "线路 ${i+1}" },
                    road.split(c.str("episodeSeparator", "#")).mapIndexedNotNull { n, s ->
                        val parts = s.split(c.str("fieldSeparator", "$"), limit = 2)
                        if (s.isBlank()) null else ep(i, n, if (parts.size == 2) parts[0] else "", parts.last())
                    })
            }
        } else path(data, c.str("roadsPath", "$.data.roads[*]")).mapIndexed { i, road ->
            Road(value(road, c.str("roadNamePath", "$.name")).ifBlank { "线路 ${i+1}" },
                path(road, c.str("episodesPath", "$.episodes[*]")).mapIndexedNotNull { n, item ->
                    ep(i, n, value(item, c.str("episodeNamePath", "$.name")),
                        value(item, c.str("episodeUrlPath", "$.url")))
                })
        }
        return roads.filter { it.episodes.isNotEmpty() }
    }

    companion object {
        private val parserSlot = Semaphore(1)
        private val pathToken = Regex("""\.([A-Za-z0-9_$-]+)|\[([^\]]+)]""")
    }
}
