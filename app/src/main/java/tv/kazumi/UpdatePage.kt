package tv.kazumi

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.ProgressBar
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class UpdatePage(tv: MainActivity) : Screen(tv) {
    @Suppress("DEPRECATION")
    private val installed = tv.packageManager.getPackageInfo(tv.packageName, 0).versionName.orEmpty()
    private val status = label("", 18)
    private val notes = label("", 14, SOFT).apply {
        maxLines = 6
        ellipsize = TextUtils.TruncateAt.END
    }
    private val progress = ProgressBar(tv, null, android.R.attr.progressBarStyleHorizontal)
    private val action = chip("检查更新") { proceed() }
    private val channel = chip("包含预发布版 · 关") {
        previews = !previews
        channelLabel()
        check()
    }
    private var previews = false
    private var job: Job? = null
    private var release: Release? = null
    private var ready: File? = null
    private var waitingForPermission = false

    override fun start() {
        val body = panel("应用内升级")
        body.put(label("当前版本  $installed     ·     GitHub   $REPOSITORY", 14, SOFT), MATCH, dp(36))
        body.put(status, MATCH, dp(56))
        body.put(progress, MATCH, dp(14))
        body.put(notes, MATCH, 0, 1f)
        val buttons = row()
        buttons.put(action, dp(164), dp(42))
        buttons.put(channel, dp(196), dp(42), gap = 12)
        buttons.put(chip("返回") { tv.pop() }, dp(96), dp(42), gap = 12)
        linkRow(buttons)
        body.put(buttons, MATCH, dp(54))
        initial = action
        check()
    }

    private fun channelLabel() {
        channel.text = "包含预发布版 · " + if (previews) "开" else "关"
        channel.isSelected = previews
    }

    private fun idle(message: String) {
        status.text = message
        progress.visibility = View.INVISIBLE
        action.text = when {
            ready != null -> "安装更新"
            release != null -> "下载更新"
            else -> "重新检查"
        }
    }

    private fun proceed() {
        val file = ready
        val update = release
        when {
            job?.isActive == true -> {
                job?.cancel()
                idle(if (update == null) "已取消检查" else "已取消下载")
            }
            file != null -> install(file)
            update != null -> download(update)
            else -> check()
        }
    }

    private fun check() {
        job?.cancel()
        release = null
        ready = null
        notes.text = ""
        status.text = "正在检查 GitHub Releases…"
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        action.text = "取消检查"
        val includePreviews = previews
        job = scope.launch {
            try {
                val update = withContext(Dispatchers.IO) { Updates.check(installed, includePreviews) }
                release = update
                if (update == null) {
                    idle("已是最新版本")
                } else {
                    val size = String.format(Locale.US, "%.1f MiB", update.size / 1048576.0)
                    val kind = if (update.preview) "预发布版" else "正式版"
                    notes.text = update.notes.ifBlank { "该版本没有填写更新说明" }
                    idle("发现新版本  ${update.tag}    ·    $kind    ·    $size")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                idle(if (e is UpdateError) e.message.orEmpty() else "检查失败 · ${e.hint()}，请稍后重试")
            }
        }
    }

    private fun download(update: Release) {
        status.text = "正在下载 ${update.tag}…"
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.progress = 0
        action.text = "取消下载"
        job = scope.launch {
            try {
                ready = withContext(Dispatchers.IO) {
                    Updates.download(tv.applicationContext, update) { percent ->
                        withContext(Dispatchers.Main) {
                            progress.progress = percent
                            status.text = if (percent == 100) "正在校验安装包…" else "正在下载 ${update.tag}    $percent%"
                        }
                    }
                }
                idle("校验通过，选择「安装更新」后请在系统界面确认")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                idle(if (e is UpdateError) e.message.orEmpty() else "下载失败 · ${e.hint()}，请重试")
            }
        }
    }

    private fun install(file: File) {
        if (!file.isFile) {
            ready = null
            idle("安装包已被清理，请重新下载")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 26 && !tv.packageManager.canRequestPackageInstalls()) {
                waitingForPermission = true
                tv.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${tv.packageName}")))
                return
            }
            val uri = FileProvider.getUriForFile(tv, "${tv.packageName}.updates", file)
            tv.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            idle("请在系统安装器中确认，取消后可再次安装")
        } catch (_: Exception) {
            idle(if (waitingForPermission) "请在系统设置中允许 Kazumi TV 安装未知应用"
                else "无法启动安装器，请检查设备的安装权限")
            waitingForPermission = false
        }
    }

    override fun resume() {
        if (!waitingForPermission) return
        waitingForPermission = false
        if (Build.VERSION.SDK_INT >= 26 && tv.packageManager.canRequestPackageInstalls()) {
            ready?.let { install(it) }
        } else idle("尚未允许安装，选择「安装更新」可重新授权")
        action.requestFocus()
    }
}
