package tv.kazumi

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection

internal const val REPOSITORY = "Vainglory2408/Kazumi-TV"
private const val MAX_APK = 128L * 1024 * 1024
private val versionPattern = Regex("""[vV]?(\d+)\.(\d+)\.(\d+)(?:-tv)?""", RegexOption.IGNORE_CASE)

private data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
    override fun compareTo(other: Version) = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
}

private fun version(value: String?): Version? {
    val parts = versionPattern.matchEntire(value.orEmpty().trim())?.groupValues ?: return null
    return Version(parts[1].toIntOrNull() ?: return null, parts[2].toIntOrNull() ?: return null,
        parts[3].toIntOrNull() ?: return null)
}

class UpdateError(message: String) : Exception(message)

data class Release(val tag: String, val preview: Boolean, val notes: String, val url: String,
                   val size: Long, val digest: String)

object Updates {
    private fun priority(asset: JSONObject): Int {
        val name = asset.str("name").lowercase()
        if (asset.str("state") != "uploaded" || !name.endsWith(".apk") ||
            asset.optLong("size") !in 1..MAX_APK || listOf("arm64", "aarch64", "x86", "v8a", "mips").any { it in name }) return 0
        val score = when {
            "armeabi-v7a" in name || "armv7" in name -> 6
            "universal" in name -> 4
            else -> 2
        }
        return if ("debug" in name) score - 1 else score
    }

    fun check(installed: String, previews: Boolean): Release? {
        val current = version(installed) ?: throw UpdateError("无法识别当前版本号")
        val entries = JSONArray(Net.text("https://api.github.com/repos/$REPOSITORY/releases?per_page=30",
            mapOf("Accept" to "application/vnd.github+json"), max = 2 * 1024 * 1024)).objects()
        val candidates = entries.filter { !it.optBoolean("draft") && (previews || !it.optBoolean("prerelease")) }
        if (candidates.isEmpty()) throw UpdateError(if (previews) "仓库暂无公开版本" else "暂无正式版，可选择包含预发布版")
        val (latest, release) = candidates.mapNotNull { item ->
            version(item.str("tag_name"))?.let { it to item }
        }.maxByOrNull { it.first } ?: throw UpdateError("没有可识别的版本标签")
        if (latest <= current) return null
        val tag = release.str("tag_name")
        val asset = release.optJSONArray("assets")?.objects()?.filter { priority(it) > 0 }
            ?.maxByOrNull(::priority) ?: throw UpdateError("$tag 缺少可用的 32 位 APK")
        val url = "https://github.com/$REPOSITORY/releases/download/$tag/" + Uri.encode(asset.str("name"))
        return Release(tag, release.optBoolean("prerelease"), release.str("body").trim().take(1600),
            url, asset.getLong("size"), asset.str("digest"))
    }

    suspend fun download(context: Context, release: Release, progress: suspend (Int) -> Unit): File {
        val folder = File(context.cacheDir, "updates")
        if (!folder.isDirectory && !folder.mkdirs()) throw UpdateError("无法创建下载目录")
        if (folder.usableSpace < release.size) throw UpdateError("存储空间不足")
        val temp = File.createTempFile("download-", ".apk", folder)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            val connection = URL(release.url).openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 10000
                connection.readTimeout = 20000
                connection.setRequestProperty("User-Agent", "Kazumi-TV (https://github.com/$REPOSITORY)")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (connection.responseCode != 200) throw Status(connection.responseCode)
                connection.inputStream.use { input ->
                    temp.outputStream().buffered().use { output ->
                        val buffer = ByteArray(32768)
                        var total = 0L
                        var last = -1
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > release.size) throw UpdateError("安装包大小与发布信息不符")
                            output.write(buffer, 0, count)
                            hash.update(buffer, 0, count)
                            val percent = (total * 100 / release.size).toInt()
                            if (percent != last) {
                                progress(percent)
                                last = percent
                            }
                        }
                        if (total != release.size) throw UpdateError("下载不完整，请重试")
                    }
                }
            } finally { connection.disconnect() }
            val digest = "sha256:" + hash.digest().joinToString("") { "%02x".format(it) }
            if (release.digest.isNotBlank() && !digest.equals(release.digest, true))
                throw UpdateError("安装包校验失败，请重新下载")
            verify(context, temp, release)
            currentCoroutineContext().ensureActive()
            val apk = File(folder, "Kazumi-TV.apk")
            if (!temp.renameTo(apk)) throw UpdateError("无法保存安装包")
            return apk
        } finally { temp.delete() }
    }

    @Suppress("DEPRECATION")
    private fun verify(context: Context, file: File, release: Release) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val current = pm.getPackageInfo(context.packageName, flags)
        val apk = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: throw UpdateError("无法读取安装包")
        if (apk.packageName != context.packageName) throw UpdateError("安装包不属于 Kazumi TV")
        if (version(apk.versionName) != version(release.tag)) throw UpdateError("安装包版本与发布标签不符")
        if (PackageInfoCompat.getLongVersionCode(apk) <= PackageInfoCompat.getLongVersionCode(current))
            throw UpdateError("安装包版本代码未递增，无法升级")
        fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28)
            info.signingInfo?.apkContentsSigners?.toSet() else info.signatures?.toSet()
        val installed = signers(current)
        if (installed.isNullOrEmpty() || installed != signers(apk))
            throw UpdateError("签名不一致，无法覆盖安装。请使用与当前版本同签名的 APK")
        if (Build.VERSION.SDK_INT >= 24 && (apk.applicationInfo?.minSdkVersion ?: 0) > Build.VERSION.SDK_INT)
            throw UpdateError("此版本需要更高版本的 Android")
        // A generic asset name (e.g. app-release.apk) does not identify its ABI.
        ZipFile(file).use { zip ->
            val abis = zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("lib/") && it.endsWith(".so") }
                .map { it.substringAfter('/').substringBefore('/') }.toSet()
            if (abis.isNotEmpty() && abis.none { it in Build.SUPPORTED_ABIS })
                throw UpdateError("此 APK 不支持当前设备的处理器架构")
        }
    }
}
