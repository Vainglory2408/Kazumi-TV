package tv.kazumi

import android.content.Context
import android.view.View
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

class Sync(private val tv: MainActivity) {
    val vault = Vault(tv)
    private val collection = tv.getSharedPreferences("following", Context.MODE_PRIVATE)
    private val prefs = tv.prefs
    private val lock = Mutex()
    companion object {
        val states = listOf("追番", "想看", "看过", "在看", "搁置", "抛弃")
        val priorities = listOf("最近更新", "本机优先", "Bangumi 优先")
    }

    fun state(id: Int) = collection.getInt("type$id", 0).coerceIn(states.indices)
    fun pendingType(id: Int): Int? = if (collection.getBoolean("dirty$id", false))
        state(id).takeIf { it in 1..5 } else null
    fun mark(id: Int, type: Int) {
        collection.edit().putInt("type$id", type).putLong("time$id", System.currentTimeMillis())
            .putBoolean("dirty$id", true).apply()
    }

    private fun profile(token: String): String {
        val obj = JSONObject(Net.text(Bangumi.ACCOUNT + "/me", mapOf("Authorization" to "Bearer $token")))
        return obj.getString("username").also { require(it.isNotBlank()) }
    }

    suspend fun connectBgm(token: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = profile(token)
            vault.save("bangumi", token)
            prefs.edit().putString("username", name).putBoolean("autoBgm", false).apply()
        }
    }
    suspend fun connectDav(config: JSONObject) = withContext(Dispatchers.IO) {
        lock.withLock {
            WebDav(config).verify()
            vault.save("dav", config.toString())
            prefs.edit().putBoolean("autoDav", false).apply()
        }
    }

    private suspend fun syncBangumi() {
        val token = vault.read("bangumi")
        val name = profile(token)
        require(name == prefs.getString("username", null))
        val header = mapOf("Authorization" to "Bearer $token")
        val remote = mutableMapOf<Int, Pair<Int, Long>>()
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val url = Bangumi.ACCOUNT + "/users/${name.encoded()}/collections?subject_type=2&limit=50&offset=$offset"
            val page = JSONObject(Net.text(url, header))
            val items = page.getJSONArray("data")
            for (row in items.objects()) {
                val id = row.optInt("subject_id", row.optJSONObject("subject")?.optInt("id") ?: 0)
                val type = row.optInt("type")
                if (id < 1 || type !in 1..5) continue
                val date = row.str("updated_at").replace(Regex("""\.\d+"""), "")
                    .replace("Z", "+0000").replace(Regex("""([+-]\d\d):(\d\d)$"""), "$1$2")
                val time = runCatching { dateFormat.parse(date)?.time }.getOrNull() ?: 0L
                remote[id] = type to time
            }
            offset += items.length()
            if (items.length() < 50 || offset >= page.optInt("total", Int.MAX_VALUE)) break
            delay(200)
        }
        val priority = prefs.getInt("priority", 0)
        val pending = collection.all.filter { it.key.startsWith("dirty") && it.value == true }
            .keys.map { it.removePrefix("dirty").toInt() }
        for (id in remote.keys + pending) {
            val local = state(id)
            val updated = collection.getLong("time$id", 0)
            val dirty = collection.getBoolean("dirty$id", false)
            val other = remote[id]
            if (dirty && local in 1..5 && local != other?.first && (other == null || priority == 1 ||
                    (priority == 0 && updated >= other.second && other.second > 0))) {
                delay(250)
                Net.text(Bangumi.ACCOUNT + "/users/-/collections/$id", header, JSONObject().put("type", local).toString())
                if (collection.getLong("time$id", 0) == updated) collection.edit().remove("dirty$id").apply()
            } else if (other != null && collection.getLong("time$id", 0) == updated) {
                collection.edit().putInt("type$id", other.first).putLong("time$id", other.second)
                    .remove("dirty$id").apply()
            }
        }
    }

    suspend fun run(dav: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (dav) WebDav(JSONObject(vault.read("dav"))).sync(tv.library,
                prefs.getBoolean("syncHistory", true), prefs.getBoolean("syncFilters", true))
            else syncBangumi()
        }
        withContext(Dispatchers.Main) { (tv.current as? HistoryPage)?.refresh() }
    }

    suspend fun automatic() {
        var error: Exception? = null
        for ((key, dav) in listOf("autoDav" to true, "autoBgm" to false)) {
            if (prefs.getBoolean(key, false)) {
                try { run(dav) } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e }
            }
        }
        prefs.edit().putBoolean("syncFailed", error != null).apply()
    }
}

fun String.davDirectory(): String {
    val url = trim().trimEnd('/').webUrl()
    require('?' !in url && '#' !in url && '\\' !in url && java.net.URI(url).host != null)
    return url
}

class SyncPage(tv: MainActivity) : Screen(tv) {
    private val body = shell(Tab.SYNC)
    private val sync = tv.sync
    private val dav = chip("WebDAV") { webdav() }
    private val bgm = chip("Bangumi") { bangumi() }
    private val status = label("", 14, SOFT)
    private var busy = false
    override fun start() {
        body.put(label("管理同步", 23), MATCH, dp(76))
        val cards = row()
        cards.put(dav, 0, dp(86), 1f)
        cards.put(bgm, 0, dp(86), 1f, 14)
        body.put(cards, MATCH)
        linkRow(cards, first = true)
        body.put(status, MATCH, dp(48))
        val filters = row()
        filters.put(chip("弹幕服务") { configureDan { tv.toast("配置已保存") } })
        filters.put(chip("弹幕屏蔽词") { editFilters {} }, gap = 10)
        filters.put(chip("检查更新") { tv.push(UpdatePage(tv)) }, gap = 10)
        body.put(filters, MATCH, dp(52))
        linkRow(filters)
        update(if (prefs.getBoolean("syncFailed", false)) "上次自动同步未完成，请检查配置" else "选择服务管理同步")
    }

    private fun flag(name: String, default: Boolean = false) = if (prefs.getBoolean(name, default)) "开启" else "关闭"
    private fun update(message: String) {
        status.text = message
        dav.text = "WebDAV    ·    " + if (sync.vault.has("dav")) "自动同步 " + flag("autoDav") else "未连接"
        bgm.text = "Bangumi    ·    " + if (sync.vault.has("bangumi")) "自动同步 " + flag("autoBgm") else "未连接"
    }

    private fun toggle(key: String, default: Boolean = false) {
        prefs.edit().putBoolean(key, !prefs.getBoolean(key, default)).apply()
        update("设置已保存")
    }

    private fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        update("正在连接，请稍候…")
        scope.launch {
            try {
                action()
                update("操作成功")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { update("操作失败  ·  " + e.hint()) }
            finally { busy = false }
        }
    }

    private fun webdav() {
        if (busy) return
        if (!sync.vault.has("dav")) { server(); return }
        pick("WebDAV", listOf("立即同步", "自动同步    " + flag("autoDav"),
            "观看记录    " + flag("syncHistory", true), "弹幕屏蔽词    " + flag("syncFilters", true),
            "更改服务器", "断开连接")) {
            when (it) {
                0 -> perform { sync.run(true) }
                1 -> toggle("autoDav")
                2 -> toggle("syncHistory", true)
                3 -> toggle("syncFilters", true)
                4 -> server()
                5 -> disconnect("dav", "autoDav")
            }
        }
    }

    private fun server() {
        val old = runCatching { JSONObject(sync.vault.read("dav")) }.getOrNull()
        form("连接 WebDAV", listOf("服务器目录" to old?.str("url").orEmpty(),
            "用户名" to old?.str("user").orEmpty(), "密码" to ""), setOf(2), phone = PhoneAction.WEBDAV) { fields ->
            val url = runCatching { fields[0].davDirectory() }.getOrElse {
                tv.toast("需要有效的 WebDAV 目录地址")
                return@form
            }
            val config = JSONObject().put("url", url).put("user", fields[1]).put("password", fields[2])
            if (url.startsWith("http://")) confirm("HTTP 会以明文传输账号和记录，仅建议用于可信局域网。继续连接？") {
                perform { sync.connectDav(config) }
            } else perform { sync.connectDav(config) }
        }
    }

    private fun disconnect(name: String, auto: String) {
        confirm("断开连接并移除本机登录信息？") {
            prefs.edit().putBoolean(auto, false).apply()
            sync.vault.save(name, "")
            update("已断开")
        }
    }

    private fun bangumi() {
        if (busy) return
        if (!sync.vault.has("bangumi")) {
            form("连接 Bangumi", listOf("个人访问令牌" to ""), setOf(0), phone = PhoneAction.BANGUMI) {
                val token = it.single().trim()
                if (token.isBlank()) { tv.toast("请输入个人访问令牌"); return@form }
                perform { sync.connectBgm(token) }
            }
            return
        }
        val priority = prefs.getInt("priority", 0)
        pick("Bangumi  ·  " + prefs.getString("username", ""), listOf("立即同步追番状态",
            "自动同步    " + flag("autoBgm"), "追番冲突    " + Sync.priorities[priority], "退出账号")) {
            when (it) {
                0 -> perform { sync.run(false) }
                1 -> toggle("autoBgm")
                2 -> pick("状态冲突", Sync.priorities, priority) { i ->
                    prefs.edit().putInt("priority", i).apply()
                }
                3 -> disconnect("bangumi", "autoBgm")
            }
        }
    }
}
