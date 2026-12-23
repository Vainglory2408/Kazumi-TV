package tv.kazumi

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.view.*
import android.webkit.*
import android.widget.*
import androidx.media3.common.*
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.roundToInt

fun clockText(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val hours = if (seconds >= 3600) "${seconds/3600}:" else ""
    return hours + String.format(Locale.US, "%02d:%02d", seconds / 60 % 60, seconds % 60)
}

private val playbackSpeeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
private fun speedLabel(speed: Float) = speed.toString().removeSuffix(".0") + "×"

private val mediaExtension = Regex("""(?i)\.(m3u8|mp4|mpd|m4v|mkv|webm|flv|mov)$""")
private fun Uri.isMedia() = (scheme == "https" || scheme == "http") &&
    mediaExtension.containsMatchIn(path.orEmpty())
private data class Stream(val url: String, val referer: String)

@SuppressLint("SetJavaScriptEnabled")
private suspend fun resolve(tv: MainActivity, page: String, rule: Rule): Stream {
    if (Uri.parse(page).isMedia()) return Stream(page, rule.referer)
    val found = CompletableDeferred<Stream>()
    val browser = WebView(tv)
    try {
        browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            userAgentString = rule.agent
            loadsImagesAutomatically = false
        }
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) =
                request.url.scheme !in listOf("https","http")

            override fun shouldInterceptRequest(v: WebView, req: WebResourceRequest): WebResourceResponse? {
                if (req.url.isMedia()) {
                    val referer = req.requestHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                    found.complete(Stream(req.url.toString(), rule.config.str("referer", referer ?: page)))
                    return WebResourceResponse("text/plain", "utf-8", null)
                }
                return null
            }

            override fun onPageFinished(v: WebView, url: String) {
                if (!found.isCompleted) v.evaluateJavascript(
                    """(function(){const el=document.querySelector('video'); if(!el)return '';
                        el.muted=true;el.play();return el.currentSrc||el.src||'';})()"""
                ) { data ->
                    val src = runCatching { org.json.JSONArray("[$data]").getString(0).webUrl() }.getOrNull()
                    if (src != null && !found.isCompleted) found.complete(Stream(src, rule.config.str("referer", page)))
                }
            }
        }
        browser.loadUrl(page, rule.headers)
        return withTimeoutOrNull(20000) { found.await() } ?: error("No playable media")
    } finally {
        found.cancel()
        browser.stopLoading()
        browser.destroy()
    }
}

class Playback(tv: MainActivity, private val subject: Subject, private val rule: Rule,
               private val category: Category, private var road: Road?, private var roadIndex: Int,
               startIndex: Int, private val history: Watch? = null) : Screen(tv), Player.Listener {
    var index = startIndex
        private set
    private val surface = SurfaceView(tv)
    private val controls = column().apply { setBackgroundColor(0xe011151d.toInt()); pad(26, 14) }
    private val heading = label("", 16)
    private val progress = ProgressBar(tv, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
    private val time = label("", 13, SOFT)
    private val info = label("", 17).apply { gravity = Gravity.CENTER }
    private val toggle = chip("暂停") { toggle() }
    private var speed = prefs.getFloat("playback.speed", 1f).takeIf { it in playbackSpeeds } ?: 1f
    private val speedButton = chip("倍速 ${speedLabel(speed)}") { chooseSpeed() }
    private val commentButton = chip("弹幕") { comments.options() }
    private val comments = Danmaku(this, subject, { player?.currentPosition ?: 0L }, { player?.isPlaying == true })
    private var player: ExoPlayer? = null
    private var loadJob: Job? = null
    private var hideJob: Job? = null
    private var ready = false
    private var failed = false
    private var shouldPlay = true
    private var closed = false
    private val visible get() = controls.visibility == View.VISIBLE
    private val episode get() = road?.episodes?.get(index) ?: requireNotNull(history).let { Episode(it.name, it.page) }
    private var resumeMs = history?.position

    // The original page can start before the rule finishes refreshing its episode list.
    fun attachRoad(list: Road, number: Int, selected: Int) {
        if (closed || road != null) return
        val original = episode
        road = list
        roadIndex = number
        index = selected
        heading.text = "${subject.title}   ·   ${episode.name}"
        if (!ready && original.url != episode.url) play(index)
    }

    override fun start() {
        view.setBackgroundColor(Color.BLACK)
        view.isFocusableInTouchMode = true
        view.addView(surface, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        view.addView(comments.layer)
        view.addView(info, FrameLayout.LayoutParams(MATCH, dp(62), Gravity.CENTER))
        val titleBar = row()
        titleBar.put(heading.apply { isSingleLine = true }, 0, dp(30), 1f)
        titleBar.put(time, WRAP, dp(30))
        controls.put(titleBar, MATCH)
        controls.put(progress, MATCH, dp(18))
        val bar = row()
        val buttons = listOf(chip("上一集") { step(-1) }, chip("−10 秒") { seek(-10000) },
            toggle, chip("+10 秒") { seek(10000) }, chip("下一集") { step(1) },
            chip("选集") {
                val list = road ?: return@chip listUnavailable()
                pick("选集", list.episodes.map { it.name }, index) { if (it != index) play(it) }
            },
            speedButton, commentButton, chip("收起") { hide() })
        buttons.forEachIndexed { i, button ->
            button.pad(4, 0)
            button.nextFocusLeftId = buttons.getOrNull(i-1)?.id ?: button.id
            button.nextFocusRightId = buttons.getOrNull(i+1)?.id ?: button.id
            button.nextFocusUpId = button.id
            button.nextFocusDownId = button.id
            bar.put(button, 0, dp(39), if (button === speedButton) 1.3f else 1f, if (i > 0) 6 else 0)
        }
        controls.put(bar, MATCH, dp(46))
        view.addView(controls, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        initial = toggle
        surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
        play(index)
        scope.launch {
            var ticks = 0
            while (isActive) {
                refresh()
                if (++ticks % 20 == 0 && player?.isPlaying == true) save()
                delay(500)
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun play(next: Int) {
        save()
        if (next != index) resumeMs = null
        loadJob?.cancel()
        release()
        index = next
        failed = false
        shouldPlay = true
        heading.text = "${subject.title}   ·   ${episode.name}"
        info.text = "正在解析播放地址…"
        progress.progress = 0
        time.text = ""
        toggle.text = "播放"
        comments.load(index, episode.name)
        show()
        val current = episode
        loadJob = scope.launch {
            try {
                val stream = resolve(tv, current.url, rule)
                ensureActive()
                val http = DefaultHttpDataSource.Factory().setUserAgent(rule.agent)
                    .setDefaultRequestProperties(mapOf("Referer" to stream.referer))
                val buffer = DefaultLoadControl.Builder()
                    .setBufferDurationsMs(10000, 30000, 1200, 2500)
                    .setTargetBufferBytes(18 * 1024 * 1024).build()
                val exo = ExoPlayer.Builder(tv)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(http))
                    .setLoadControl(buffer).build()
                player = exo
                exo.addListener(this@Playback)
                exo.setAudioAttributes(AudioAttributes.DEFAULT, true)
                exo.setHandleAudioBecomingNoisy(true)
                exo.setVideoSurfaceView(surface)
                exo.setPlaybackSpeed(speed)
                val start = resumeMs ?: library.position(subject.id, rule.name, category.src, roadIndex, index + 1)
                exo.setMediaItem(MediaItem.fromUri(Uri.parse(stream.url)), start)
                exo.playWhenReady = shouldPlay && tv.foreground
                exo.prepare()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure("无法解析视频，请重试或返回更换来源") }
        }
    }

    private fun chooseSpeed() {
        pick("播放倍速", playbackSpeeds.map(::speedLabel), playbackSpeeds.indexOf(speed)) { selected ->
            speed = playbackSpeeds[selected]
            player?.setPlaybackSpeed(speed)
            speedButton.text = "倍速 ${speedLabel(speed)}"
            prefs.edit().putFloat("playback.speed", speed).apply()
        }
    }

    private fun listUnavailable() = tv.toast("分集列表暂不可用，可返回来源页重试")

    private fun step(delta: Int) {
        val list = road ?: return listUnavailable()
        if (index + delta in list.episodes.indices) play(index + delta)
        else tv.toast(if (delta < 0) "已经是第一集" else "已经是最后一集")
    }

    private fun seek(delta: Long) {
        val p = player ?: return
        if (!p.isCurrentMediaItemSeekable) return
        val end = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + delta).coerceIn(0, end))
        refresh()
        comments.layer.reset()
        if (!visible) {
            info.text = clockText(p.currentPosition) + " / " + clockText(p.duration)
            view.removeCallbacks(clearInfo)
            view.postDelayed(clearInfo, 900)
        }
    }

    private val clearInfo = Runnable { if (player?.playbackState == Player.STATE_READY && !failed) info.text = "" }

    private fun toggle() {
        if (failed) { play(index); return }
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0)
            p.play()
            return
        }
        if (p.playWhenReady) p.pause() else p.play()
    }

    private fun show() {
        val wasHidden = !visible
        controls.visibility = View.VISIBLE
        if (wasHidden || !controls.hasFocus()) toggle.requestFocus()
        refresh()
        scheduleHide()
    }

    private fun scheduleHide() {
        hideJob?.cancel()
        if (!visible || modal || failed || player?.isPlaying != true) return
        hideJob = scope.launch { delay(2500); if (!modal && player?.isPlaying == true) hide() }
    }

    private fun hide() {
        hideJob?.cancel()
        controls.visibility = View.GONE
        view.requestFocus()
    }

    override fun modalClosed() { scheduleHide() }

    private fun refresh() {
        if (!visible) return
        val p = player ?: return
        if (p.duration > 0) progress.progress = (p.currentPosition * 1000 / p.duration).toInt()
        time.text = clockText(p.currentPosition) + "  /  " + clockText(p.duration)
        commentButton.text = when {
            !comments.enabled -> "弹幕 关"
            comments.needsAuth -> "弹幕设置"
            else -> "弹幕 开"
        }
    }

    private fun failure(text: String) {
        failed = true
        ready = false
        info.text = text
        toggle.text = "重试"
        view.keepScreenOn = false
        show()
    }

    override fun onPlayerError(error: PlaybackException) {
        save()
        failure("播放失败  ·  ${error.errorCode}，按重试或返回更换来源")
    }

    override fun onPlaybackStateChanged(state: Int) {
        when (state) {
            Player.STATE_IDLE -> view.keepScreenOn = false
            Player.STATE_BUFFERING -> info.text = "正在缓冲…"
            Player.STATE_READY -> {
                info.text = ""
                ready = true
                resumeMs = null
                save()
            }
            Player.STATE_ENDED -> {
                save(completed = true)
                ready = false
                if (index < (road?.episodes?.lastIndex ?: index) && tv.foreground && !modal && tv.scanDialog == null) {
                    val completed = index
                    view.post { if (!closed && index == completed && tv.foreground && !modal && tv.scanDialog == null) step(1) }
                } else { toggle.text = "重播"; show() }
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        view.keepScreenOn = isPlaying
        comments.layer.invalidate()
        if (!failed) toggle.text = when {
            player?.playbackState == Player.STATE_ENDED -> "重播"
            isPlaying -> "暂停"
            else -> "播放"
        }
        if (!isPlaying) save()
        scheduleHide()
    }

    override fun onVideoSizeChanged(size: VideoSize) { fit() }
    private fun fit() {
        val size = player?.videoSize ?: return
        if (size.width == 0 || size.height == 0 || view.width == 0 || view.height == 0) return
        val ratio = size.width * size.pixelWidthHeightRatio / size.height
        val w = minOf(view.width, (view.height * ratio).roundToInt())
        val h = minOf(view.height, (view.width / ratio).roundToInt())
        if (surface.width != w || surface.height != h)
            surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    override fun key(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down && visible) scheduleHide()
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (down && event.repeatCount == 0) toggle()
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (down) player?.play()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (down) player?.pause()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (down && event.repeatCount == 0) step(-1)
            KeyEvent.KEYCODE_MEDIA_NEXT -> if (down && event.repeatCount == 0) step(1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (down) seek(-10000)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (down) seek(10000)
            KeyEvent.KEYCODE_MENU -> if (down && event.repeatCount == 0) { if (visible) hide() else show() }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (visible) return false
                if (down) seek(if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 10000 else -10000)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BUTTON_A -> {
                if (visible) return false
                if (down && event.repeatCount == 0) show()
            }
            else -> return false
        }
        return true
    }

    override fun back(): Boolean {
        if (!visible) return false
        hide()
        return true
    }

    private fun save(completed: Boolean = false) {
        val p = player ?: return
        if (!ready) return
        library.record(subject, rule.name, category, roadIndex, road?.name ?: history?.roadName.orEmpty(), index + 1, episode,
            if (completed) 0 else p.currentPosition.coerceAtLeast(0L))
    }

    override fun pause() {
        player?.let { shouldPlay = it.playWhenReady; it.pause() }
        save()
        view.keepScreenOn = false
    }

    override fun resume() { if (shouldPlay && !failed) player?.play() }

    private fun release() {
        ready = false
        player?.let { it.removeListener(this); it.release() }
        player = null
        view.keepScreenOn = false
        view.removeCallbacks(clearInfo)
    }

    override fun close() {
        closed = true
        save()
        release()
        super.close()
        if (!tv.isFinishing && !tv.isDestroyed) tv.autoSync()
    }
}
