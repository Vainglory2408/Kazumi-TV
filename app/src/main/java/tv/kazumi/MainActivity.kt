package tv.kazumi

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private lateinit var stage: FrameLayout
    private val pages = ArrayList<Screen>()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val prefs by lazy { getSharedPreferences("tv", MODE_PRIVATE) }
    val readings by lazy {
        assets.open("pinyin.txt").bufferedReader().useLines { lines ->
            lines.associate { it.substringBefore(' ') to it.substringAfter(' ') }
        }
    }
    val library by lazy { Library(this) }
    val covers by lazy { Covers(this, appScope) }
    val sync by lazy { Sync(this) }
    val current get() = pages.lastOrNull()
    private var exitTime = 0L
    var scanDialog: android.app.Dialog? = null
    var foreground = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        stage = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                remoteKey(event) || super.dispatchKeyEvent(event)
        }.apply { setBackgroundColor(INK) }
        setContentView(stage)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
        push(Catalog(this))
    }

    fun push(screen: Screen) {
        exitTime = 0L
        current?.let {
            it.lastFocus = it.view.findFocus()
            it.view.visibility = View.GONE
        }
        pages.add(screen)
        stage.addView(screen.view)
        screen.start()
        screen.restore()
    }

    fun pop() {
        if (pages.size <= 1) return
        val page = pages.removeAt(pages.lastIndex)
        page.close()
        stage.removeView(page.view)
        current?.let {
            it.view.visibility = View.VISIBLE
            it.revealed(page)
            if (pages.size == 1 && page.tabButton != null) it.lastFocus = it.tabButton
            it.restore()
        }
    }

    fun tab(index: Int) {
        while (pages.size > 1) pop()
        if (index == 0) {
            (current as Catalog).top()
            return
        }
        push(when (index) {
            1 -> SchedulePage(this)
            2 -> FollowingPage(this)
            3 -> HistoryPage(this)
            4 -> RulesPage(this)
            5 -> SyncPage(this)
            else -> Catalog(this, "")
        })
    }

    private fun goBack() {
        val page = current ?: return
        if ((currentFocus as? TvInput)?.dismissEditor() == true || page.back()) {
            exitTime = 0L
            return
        }
        if (pages.size > 1) {
            pop()
        } else {
            val now = SystemClock.elapsedRealtime()
            if (exitTime != 0L && now - exitTime < 2000) finish()
            else {
                exitTime = now
                toast("再按一次返回退出")
            }
        }
    }

    private fun remoteKey(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_ESCAPE || e.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) goBack()
            return true
        }
        // Let Android's input connection process composition, arrows and enter.
        if ((currentFocus as? TvInput)?.editing == true) return false
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode != KeyEvent.KEYCODE_BACK) {
            exitTime = 0L
        }
        return current?.key(e) == true
    }

    fun autoSync() {
        if (!prefs.getBoolean("autoDav", false) && !prefs.getBoolean("autoBgm", false)) return
        appScope.launch {
            try { sync.automatic() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { prefs.edit().putBoolean("syncFailed", true).apply() }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        current?.resume()
        autoSync()
    }

    override fun onPause() {
        foreground = false
        scanDialog?.dismiss()
        current?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        pages.asReversed().forEach { it.close() }
        pages.clear()
        appScope.cancel()
        super.onDestroy()
    }

    fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
