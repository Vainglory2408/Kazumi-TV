@file:Suppress("DEPRECATION")

package tv.kazumi

import android.net.Uri
import android.util.Base64
import android.util.Xml
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase
import org.apache.http.entity.StringEntity
import org.apache.http.impl.client.DefaultHttpClient
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.net.URI

class WebDav(config: JSONObject) {
    private val base = config.getString("url").trimEnd('/').webUrl()
    private val auth = "Basic " + Base64.encodeToString(
        (config.getString("user") + ":" + config.getString("password")).toByteArray(), Base64.NO_WRAP)
    private val headers = mapOf("Authorization" to auth)
    private val root = "/kazumiSync"
    private val changes = "$root/history/changes"
    private val filterDir = "$root/danmakuShield"

    // Android's URLConnection accepts only a fixed list of methods, which excludes WebDAV verbs.
    private fun dav(verb: String, path: String, destination: String? = null, depth: String = "1"): Set<String> {
        val client = DefaultHttpClient()
        try {
            client.params.setBooleanParameter("http.protocol.handle-redirects", false)
            client.params.setIntParameter("http.connection.timeout", 9000)
            client.params.setIntParameter("http.socket.timeout", 15000)
            val req = object : HttpEntityEnclosingRequestBase() {
                override fun getMethod() = verb
            }
            req.uri = URI(base + path)
            req.setHeader("Authorization", auth)
            if (verb == "PROPFIND") {
                req.setHeader("Depth", depth)
                req.setHeader("Content-Type", "application/xml; charset=utf-8")
                req.entity = StringEntity("""<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>""", "UTF-8")
            }
            if (destination != null) {
                req.setHeader("Destination", base + destination)
                req.setHeader("Overwrite", "T")
            }
            val r = client.execute(req)
            val code = r.statusLine.statusCode
            if (code !in 200..299 && !(verb == "MKCOL" && code == 405)) throw Status(code)
            if (verb != "PROPFIND") return emptySet()
            val names = mutableSetOf<String>()
            r.entity.content.use {
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                parser.setInput(it, null)
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == XmlPullParser.START_TAG && parser.name.substringAfter(':') == "href") {
                        val name = Uri.parse(parser.nextText()).lastPathSegment ?: continue
                        if (name.matches(Regex("[A-Za-z0-9_-]+[.]jsonl?"))) names.add(name)
                    }
                }
            }
            return names
        } finally { client.connectionManager.shutdown() }
    }

    fun verify() { dav("PROPFIND", "/", depth = "0") }

    private fun publish(path: String, content: String) {
        if (content.isBlank()) return
        Net.bytes("$base$path.cache", headers + ("Content-Type" to "application/octet-stream"), content, "PUT")
        dav("MOVE", "$path.cache", path)
    }

    suspend fun sync(library: Library, history: Boolean, filters: Boolean) {
        require(history || filters)
        dav("MKCOL", "$root/")
        if (history) {
            dav("MKCOL", "$root/history/")
            dav("MKCOL", "$changes/")
            if ("snapshot.json" in dav("PROPFIND", "$root/history/")) {
                library.importSnapshot(JSONObject(Net.text("$base$root/history/snapshot.json", headers, max = 16000000)))
            }
            for (log in dav("PROPFIND", "$changes/").filter { it.endsWith(".jsonl") }) {
                currentCoroutineContext().ensureActive()
                Net.text("$base$changes/$log", headers, max = 16000000).lineSequence()
                    .filter { it.isNotBlank() }.forEach { library.merge(JSONObject(it)) }
            }
            currentCoroutineContext().ensureActive()
            publish("$changes/${library.device}.jsonl", library.upload())
        }
        if (filters) {
            dav("MKCOL", "$filterDir/")
            val pattern = Regex("[0-9a-f]{32}[.]json")
            for (file in dav("PROPFIND", "$filterDir/").filter(pattern::matches)) {
                currentCoroutineContext().ensureActive()
                library.mergeFilters(JSONObject(Net.text("$base$filterDir/$file", headers)))
            }
            currentCoroutineContext().ensureActive()
            publish("$filterDir/${library.shieldId}.json", library.exportFilters())
        }
    }
}
