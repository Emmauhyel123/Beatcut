package com.oceanmedia.beatcut

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.widget.*
import org.json.*
import java.io.File
import java.net.*
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val model = "gemini-3.5-flash-lite" // free tier; change if retired
    private lateinit var log: TextView
    private lateinit var keyBox: EditText
    private lateinit var input: EditText
    private val history = JSONArray()
    private val videos = linkedMapOf<String, Uri>()
    private var audio: Uri? = null
    private var plan: JSONObject? = null
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 80, 32, 32)
            fitsSystemWindows = true
        }
        keyBox = EditText(this).apply {
            hint = "Gemini API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("key", ""))
        }
        log = TextView(this).apply { text = "Pick your files, then tell me about the edit.\n" }
        input = EditText(this).apply { hint = "e.g. 2 minutes, fast cuts" }
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { action() }
        }
        box.addView(keyBox)
        box.addView(button("Pick videos") { pick("video/*", 1) })
        box.addView(button("Pick song") { pick("audio/*", 2) })
        box.addView(ScrollView(this).apply { addView(log) }, LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(input)
        box.addView(button("Send") { send() })
        box.addView(button("Make edit") { make() })
        setContentView(box)
    }

    private fun pick(type: String, code: Int) = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, code == 1), code)

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (result != RESULT_OK || data == null) return
        val clip = data.clipData
        val uris = if (clip != null) List(clip.itemCount) { clip.getItemAt(it).uri }
                   else listOfNotNull(data.data)
        if (code == 1) {
            videos.clear()
            uris.forEach { videos[name(it)] = it }
            say("Videos: ${videos.keys.joinToString()}")
        } else uris.firstOrNull()?.let { audio = it; say("Song: ${name(it)}") }
        plan = null
    }

    private fun name(u: Uri) = contentResolver.query(u, null, null, null, null)?.use {
        if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        else null
    } ?: u.lastPathSegment.orEmpty()

    private fun say(s: String) = log.append("\n$s\n")

    private fun turn(role: String, text: String) = JSONObject()
        .put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text)))

    private fun send() {
        val msg = input.text.toString().trim()
        val key = keyBox.text.toString().trim()
        if (msg.isEmpty() || key.isEmpty()) return say("Enter your key and a message.")
        prefs.edit().putString("key", key).apply()
        input.setText("")
        say("You: $msg")
        plan = null
        history.put(turn("user", msg))
        val system = """You are a video edit assistant. Videos: ${videos.keys}. Song chosen: ${audio != null}.
You cannot see or hear the files. Ask short questions until you know the length and style.
Reply only as JSON: {"reply":string,"ready":boolean,"seconds":int,"everyNthBeat":int 1-8,
"overlayEveryNthCut":int (0 = no effects),"effect":string CapCut effect name,
"videoOrder":[file names]}"""
        val body = JSONObject()
            .put("system_instruction", turn("user", system))
            .put("contents", history)
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
            .toString()
        thread {
            val result = runCatching {
                val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    .openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 20000
                c.readTimeout = 60000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(body.toByteArray()) }
                check(c.responseCode == 200) { "AI error ${c.responseCode}" }
                val text = JSONObject(c.inputStream.bufferedReader().readText())
                    .getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                    .getJSONArray("parts").getJSONObject(0).getString("text")
                text to JSONObject(text)
            }
            runOnUiThread {
                result.onSuccess { (text, json) ->
                    history.put(turn("model", text))
                    say("AI: " + json.optString("reply"))
                    if (json.optBoolean("ready")) plan = json
                }.onFailure {
                    history.remove(history.length() - 1)
                    say(it.message ?: "Request failed")
                }
            }
        }
    }

    private fun make() {
        val p = plan ?: return say("Chat until the plan is ready.")
        val song = audio ?: return say("Pick a song.")
        if (videos.isEmpty()) return say("Pick videos.")
        val dir = externalMediaDirs.first()
        runCatching {
            contentResolver.openInputStream(song)!!.use { src ->
                File(dir, "beat.mp3").outputStream().use { src.copyTo(it) }
            }
            File(dir, "plan.json").writeText(p.toString())
            val order = p.optJSONArray("videoOrder") ?: JSONArray()
            val names = (List(order.length()) { order.getString(it) } + videos.keys)
                .distinct().filter { it in videos }
            val uris = ArrayList(names.map { videos.getValue(it) })
            val clip = ClipData.newRawUri("videos", uris[0])
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            say("Order: ${names.joinToString()}")
            startActivity(Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/*")
                .setPackage("com.lemon.lvoverseas")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .apply { clipData = clip }
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { say("Could not send to CapCut; import the videos there yourself.") }
    }
}
