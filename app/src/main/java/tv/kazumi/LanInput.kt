package tv.kazumi

import android.app.Dialog
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.StringReader
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

class PhoneField(val label: String, val type: String, val max: Int, val required: Boolean = true)

enum class PhoneAction(val title: String, val limit: Int, val fields: List<PhoneField> = emptyList()) {
    SEARCH("手机搜索", 1024),
    TEXT("扫码输入", 8192),
    COMMENTS("发送本集弹幕", 4 * 1024 * 1024),
    WEBDAV("扫码填写 WebDAV", 16384, listOf(
        PhoneField("服务器目录", "url", 2048),
        PhoneField("用户名", "text", 512, false),
        PhoneField("密码", "password", 2048, false)
    )),
    BANGUMI("扫码填写 Bangumi", 16384, listOf(PhoneField("个人访问令牌", "password", 4096)));

    // Only a fixed schema goes to the phone. Never embed the current settings.
    fun schema() = JSONArray(fields.map {
        JSONObject().put("label", it.label).put("type", it.type).put("max", it.max).put("required", it.required)
    }).toString()

    fun parse(body: String): List<String>? {
        if (body.isBlank()) return null
        if (this == COMMENTS) return listOf(body)
        if (fields.isEmpty()) return listOf(body).takeUnless { body.any(Char::isISOControl) }
        return runCatching {
            JsonReader(StringReader(body)).use { reader ->
                reader.beginArray()
                val values = fields.map { field ->
                    require(reader.peek() == JsonToken.STRING)
                    reader.nextString().also { value ->
                        require(value.length <= field.max && (!field.required || value.isNotBlank()))
                        require(value.none(Char::isISOControl))
                    }
                }
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT)
                if (this == WEBDAV) values.first().davDirectory()
                values
            }
        }.getOrNull()
    }
}

fun Screen.scanInput(input: TvInput, search: Boolean = false) {
    if (input.secret) return
    input.dismissEditor()
    receiveFromPhone(if (search) PhoneAction.SEARCH else PhoneAction.TEXT) { text ->
        if (!input.isAttachedToWindow) return@receiveFromPhone
        input.setText(text)
        input.setSelection(input.length())
        if (search) input.submit() else input.requestFocus()
    }
}

fun Screen.receiveFromPhone(action: PhoneAction, receive: (String) -> Unit) {
    require(action.fields.isEmpty())
    receiveFields(action) { receive(it.single()) }
}

fun Screen.receiveFields(action: PhoneAction, receive: (List<String>) -> Unit) {
    if (tv.scanDialog != null || tv.current !== this || !tv.foreground) return
    val dialog = Dialog(tv)
    val box = column().apply { pad(24, 14); gravity = Gravity.CENTER_HORIZONTAL }
    val title = label(action.title, 20).apply { gravity = Gravity.CENTER }
    val image = ImageView(tv)
    val size = dp((tv.resources.configuration.screenHeightDp - 170).coerceIn(135, 240))
    val note = label("正在连接局域网…", 14, SOFT).apply { gravity = Gravity.CENTER }
    val close = chip("取消") { dialog.dismiss() }
    box.put(title, MATCH, dp(32))
    box.put(image, size, size, gap = 8)
    box.put(note, MATCH, dp(52))
    box.put(close, dp(110), dp(38))
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setContentView(box)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(PANEL))
        addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        setLayout(dp(424), WRAP)
    }
    val receiver = PhoneReceiver(action)
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val timeout = launch {
            delay(120000)
            if (dialog.isShowing) { dialog.dismiss(); tv.toast("二维码已过期，请重新打开") }
        }
        try {
            val result = withContext(Dispatchers.IO) {
                val cm = tv.getSystemService(ConnectivityManager::class.java)
                val network = cm.activeNetwork
                val caps = cm.getNetworkCapabilities(network)
                val address = cm.getLinkProperties(network)?.linkAddresses
                    ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull { it.isSiteLocalAddress }
                if (address == null || caps == null || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@withContext null
                val html = tv.assets.open("phone.html").bufferedReader().use { it.readText() }
                    .replace("__TITLE__", action.title).replace("__ACTION__", action.name)
                    .replace("__MAX__", action.limit.toString()).replace("__FIELDS__", action.schema())
                receiver.listen(address, html) { link ->
                    val qr = LanQr.bitmap(link)
                    withContext(Dispatchers.Main) {
                        image.setImageDrawable(BitmapDrawable(tv.resources, qr).apply { isFilterBitmap = false })
                        image.contentDescription = action.title + "二维码"
                        note.text = if (action.fields.isEmpty()) "手机和电视连接同一局域网\n两分钟内有效，发送一次后关闭"
                            else "仅限可信家庭网络，HTTP 明文传输\n两分钟内有效，发送后请在电视确认"
                    }
                }
            }
            if (!dialog.isShowing || tv.current !== this@receiveFields || !tv.foreground) return@launch
            dialog.dismiss()
            if (result != null) receive(result) else tv.toast("请将电视接入家庭 Wi-Fi 或有线局域网")
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (dialog.isShowing) { dialog.dismiss(); tv.toast("扫码输入不可用，请检查局域网后重试") }
        } finally { timeout.cancel(); receiver.close() }
    }
    dialog.setOnDismissListener {
        if (tv.scanDialog === dialog) tv.scanDialog = null
        job.cancel()
        receiver.close()
    }
    tv.scanDialog = dialog
    dialog.show()
    close.requestFocus()
    job.start()
}

// A one-shot HTTP form bound only to the current LAN address while its QR dialog is visible.
private class PhoneReceiver(private val action: PhoneAction) {
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var active: Socket? = null

    fun close() {
        runCatching { listener?.close() }
        runCatching { active?.close() }
    }

    suspend fun listen(ip: Inet4Address, html: String, ready: suspend (String) -> Unit): List<String> {
        val random = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val path = "/" + Base64.encodeToString(random, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        ServerSocket(0, 3, ip).use { server ->
            listener = server
            val host = "${ip.hostAddress}:${server.localPort}"
            ready("http://$host$path")
            while (true) {
                currentCoroutineContext().ensureActive()
                server.accept().use connection@{ client ->
                    active = client
                    try {
                        currentCoroutineContext().ensureActive()
                        client.soTimeout = 2500
                        if (!client.inetAddress.isSiteLocalAddress) return@connection
                        val value = handle(client, host, path, html)
                        if (value != null) return value
                    } catch (_: SocketTimeoutException) { /* Discard idle browser connections. */ }
                    catch (_: IOException) { /* Allow another connection until the dialog closes. */ }
                    finally { active = null }
                }
            }
        }
    }

    private fun handle(client: Socket, host: String, path: String, html: String): List<String>? {
        val input = DataInputStream(BufferedInputStream(client.getInputStream()))
        val header = StringBuilder()
        while (header.length < 8192 && !header.endsWith("\r\n\r\n")) header.append(input.readUnsignedByte().toChar())
        if (!header.endsWith("\r\n\r\n")) return null
        val lines = header.toString().split("\r\n")
        val request = lines.first().split(" ")
        val fields = lines.drop(1).filter { ':' in it }.associate {
            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
        }
        fun reply(code: String, body: String): List<String>? {
            val bytes = body.toByteArray()
            val meta = "HTTP/1.1 $code\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n" +
                "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; form-action 'self'\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply { write(meta.toByteArray()); write(bytes); flush() }
            return null
        }
        if (request.getOrNull(1) != path || fields["host"] != host ||
            fields["origin"]?.let { it != "http://$host" } == true) return reply("404 Not Found", "")
        if (request[0] == "GET") return reply("200 OK", html)
        val length = fields["content-length"]?.toIntOrNull() ?: 0
        val type = if (action.fields.isEmpty()) "application/octet-stream" else "application/json"
        if (request[0] != "POST" || fields["content-type"] != type ||
            length !in 1..action.limit || fields.containsKey("transfer-encoding")) return reply("400 Bad Request", "")
        val body = ByteArray(length).also { input.readFully(it) }.toString(Charsets.UTF_8)
        val values = action.parse(body) ?: return reply("400 Bad Request", "")
        reply("200 OK", "OK")
        return values
    }
}
