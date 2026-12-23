package com.oceanmedia.beatcut

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.*
import android.util.Log
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.Toast
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.*

class CapCutService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var button: Button? = null
    private lateinit var cfg: JSONObject
    private val dir get() = externalMediaDirs.first()

    // Edit files/config.json after a CapCut update. No rebuild needed.
    // A selector is "id:substring", "text:label" or "desc:label".
    private val defaults = """{
      "package":"com.lemon.lvoverseas",
      "pxPerSec":200, "everyNthBeat":2, "overlayEveryNthCut":4,
      "split":["text:Split","desc:Split"],
      "timecode":["id:time","id:duration"],
      "overlaySteps":[["text:Effects"],["text:Video effects"],["text:Shake"],["desc:Confirm","id:confirm"]]
    }"""

    override fun onServiceConnected() {
        val wm = getSystemService(WindowManager::class.java)
        button = Button(this).apply {
            text = "Beat cut"
            setOnClickListener { toggle() }
        }
        val lp = WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; y = 150 }
        wm.addView(button, lp)
    }

    private fun toggle() {
        if (job?.isActive == true) { job?.cancel(); return }
        job = scope.launch {
            button?.text = "Stop"
            try {
                run()
                toast("Done. Review the cuts.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BeatCut", "Aborted", e)
                dumpTree(e.message)
                toast("Stopped: ${e.message}")
            } finally {
                button?.text = "Beat cut"
            }
        }
    }

    /** Start with the playhead at 0:00 and the same audio starting at 0:00. */
    private suspend fun run() {
        val file = File(dir, "config.json")
        if (!file.exists()) file.writeText(defaults)
        cfg = JSONObject(file.readText())
        // Apply the choices made in the chat
        val planFile = File(dir, "plan.json")
        val plan = if (planFile.exists()) JSONObject(planFile.readText()) else JSONObject()
        for (k in listOf("everyNthBeat", "overlayEveryNthCut"))
            if (plan.has(k)) cfg.put(k, plan.getInt(k))
        if (plan.optString("effect").isNotBlank())
            cfg.getJSONArray("overlaySteps").put(2, JSONArray().put("text:" + plan.getString("effect")))
        val maxMs = plan.optLong("seconds", 3600) * 1000
        root() // fail early if CapCut isn't in front

        val beats = withContext(Dispatchers.Default) {
            BeatDetector.detect(File(dir, "beat.mp3").path)
        }.filter { it <= maxMs }.filterIndexed { i, _ -> i % cfg.getInt("everyNthBeat").coerceAtLeast(1) == 0 }
        check(beats.isNotEmpty()) { "No beats found" }

        val pps = cfg.getDouble("pxPerSec")
        var scrolled = 0.0 // timeline position under the playhead, in px
        beats.forEachIndexed { n, ms ->
            val target = ms / 1000.0 * pps
            scrollBy((target - scrolled).toFloat())
            scrolled = target
            verifyPosition(ms)
            razorCut()
            val every = cfg.getInt("overlayEveryNthCut")
            if (every > 0 && (n + 1) % every == 0) applyOverlay()
        }
    }

    private suspend fun scrollBy(distance: Float) {
        val m = resources.displayMetrics
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var left = distance
        while (left >= 1f) {
            root()
            val step = min(left, m.widthPixels * 0.6f)
            val x = m.widthPixels * 0.85f
            val y = m.heightPixels * cfg.optDouble("timelineY", 0.72).toFloat()
            val end = x - step - slop // the first "slop" px don't scroll
            val drag = StrokeDescription(
                Path().apply { moveTo(x, y); lineTo(end, y) }, 0, 400, true)
            gesture(drag)
            // Hold still before lifting so the timeline doesn't fling.
            gesture(drag.continueStroke(
                Path().apply { moveTo(end, y); lineTo(end + 1, y) }, 0, 250, false))
            left -= step
            delay(250)
        }
    }

    /** Coarse drift guard: aborts if CapCut's timecode disagrees by over 1.5 s. */
    private fun verifyPosition(expectedMs: Long) {
        val regex = Regex("""(\d+):(\d{2})""")
        val node = find(cfg.getJSONArray("timecode").strings()) ?: return
        val (min, sec) = regex.find(node.text ?: return)?.destructured ?: return
        val shown = (min.toLong() * 60 + sec.toLong()) * 1000
        check(abs(shown - expectedMs) <= 1500) {
            "Drift: at ${shown}ms, expected ${expectedMs}ms. Adjust pxPerSec."
        }
    }

    private suspend fun razorCut() {
        val split = cfg.getJSONArray("split").strings()
        if (find(split) == null) { // no clip selected: tap it at the centre playhead
            val m = resources.displayMetrics
            tap(m.widthPixels / 2f,
                m.heightPixels * cfg.optDouble("timelineY", 0.72).toFloat())
        }
        tapNode(split)
    }

    private suspend fun applyOverlay() {
        val steps = cfg.getJSONArray("overlaySteps")
        // Deselect the clip so the main toolbar returns.
        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(500)
        for (i in 0 until steps.length()) tapNode(steps.getJSONArray(i).strings())
    }

    // ---- Node parsing and gestures ----

    private fun root(): AccessibilityNodeInfo {
        val r = rootInActiveWindow ?: error("No active window")
        check(r.packageName == cfg.getString("package")) { "CapCut is not in front" }
        return r
    }

    /** Breadth-first search; selectors are tried in priority order. */
    private fun find(selectors: List<String>): AccessibilityNodeInfo? {
        val nodes = mutableListOf(root())
        var i = 0
        while (i < nodes.size) {
            val n = nodes[i++]
            for (c in 0 until n.childCount) n.getChild(c)?.let(nodes::add)
        }
        for (s in selectors) {
            val (kind, value) = s.split(":", limit = 2)
            nodes.firstOrNull {
                it.isVisibleToUser && when (kind) {
                    "id" -> it.viewIdResourceName?.substringAfter("/")?.contains(value, true) == true
                    "text" -> it.text?.toString().equals(value, true)
                    else -> it.contentDescription?.toString().equals(value, true)
                }
            }?.let { return it }
        }
        return null
    }

    /** Waits with backoff, then taps the node's centre. */
    private suspend fun tapNode(selectors: List<String>) {
        var wait = 200L
        repeat(5) {
            find(selectors)?.let { node ->
                val r = Rect().also(node::getBoundsInScreen)
                if (!r.isEmpty) { tap(r.exactCenterX(), r.exactCenterY()); return }
            }
            delay(wait)
            wait *= 2
        }
        error("UI element not found: $selectors")
    }

    private suspend fun tap(x: Float, y: Float) {
        root()
        gesture(StrokeDescription(Path().apply { moveTo(x, y) }, 0, 60))
        delay(350)
    }

    private suspend fun gesture(stroke: StrokeDescription) {
        val ok = suspendCancellableCoroutine<Boolean> { c ->
            val sent = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) { c.resume(true) }
                    override fun onCancelled(g: GestureDescription?) { c.resume(false) }
                }, null)
            if (!sent) c.resume(false)
        }
        check(ok) { "Gesture cancelled" }
    }

    /** Saves the visible UI so you can find new ids and labels after an update. */
    private fun dumpTree(reason: String?) {
        val out = StringBuilder("$reason\n")
        runCatching {
            val v = packageManager.getPackageInfo(cfg.getString("package"), 0).versionName
            out.appendLine("CapCut $v")
        }
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            val r = Rect().also(n::getBoundsInScreen)
            out.appendLine("${" ".repeat(depth)}${n.className} id=${n.viewIdResourceName} " +
                "text=${n.text} desc=${n.contentDescription} $r")
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        rootInActiveWindow?.let { walk(it, 0) }
        File(dir, "ui_dump.txt").writeText(out.toString())
    }

    private fun JSONArray.strings() = List(length()) { getString(it) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { job?.cancel() }
    override fun onDestroy() {
        scope.cancel()
        button?.let { getSystemService(WindowManager::class.java).removeView(it) }
        super.onDestroy()
    }
}
