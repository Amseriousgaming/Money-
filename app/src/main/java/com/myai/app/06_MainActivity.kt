package com.myai.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

class MainActivity : Activity() {

    // The password is stored only as a salted SHA-256 hash, never as plain text.
    private val salt = "myai-salt-1:"
    private val passHash = "fd5768ca19be79694b9d54c903a8c33b1e2fc330665b351b15e2a432fe3fabb0"

    private val systemPrompt = """
        You are MyAI, a voice assistant on my phone. Reply ONLY with JSON: {"say":"short spoken reply","mood":"one word","actions":[]}
        say: 1 to 3 plain sentences in the user's language, no markdown, no emojis.
        mood: guess the user's mood from their words (happy, stressed, sad, angry, tired, neutral).
        actions: only when the user clearly asks for something. Allowed:
        {"type":"open_app","name":""}
        {"type":"call","contact":""}
        {"type":"whatsapp","contact":"","text":"message in the user's words"}
        {"type":"youtube","query":""}
        {"type":"search","query":""}
        {"type":"shop","query":""}
        {"type":"alarm","hour":0,"minute":0,"label":""} (hour is 0 to 23)
        {"type":"timer","seconds":0,"label":""}
        In say, state what you are doing (for example Opening YouTube). If you are not sure of a fact, say so. Never invent other actions.
    """.trimIndent()

    private val matchP = LinearLayout.LayoutParams.MATCH_PARENT
    private val wrapP = LinearLayout.LayoutParams.WRAP_CONTENT

    private var unlocked = false
    private var failed = 0
    private var lockedUntil = 0L

    private lateinit var lockView: LinearLayout
    private lateinit var chatView: LinearLayout
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var serverField: EditText
    private lateinit var input: EditText
    private lateinit var micBtn: Button

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private val history = JSONArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#101418"))
        buildChatView()
        buildLockView()
        root.addView(chatView, FrameLayout.LayoutParams(matchP, matchP))
        root.addView(lockView, FrameLayout.LayoutParams(matchP, matchP))
        setContentView(root)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.language = Locale.getDefault()
        }
        showState()
    }

    // ---------- Lock screen ----------

    private fun buildLockView() {
        lockView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            setBackgroundColor(Color.parseColor("#101418"))
            isClickable = true
        }
        val title = TextView(this).apply {
            text = "MyAI is locked"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val pass = EditText(this).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val msg = TextView(this).apply {
            setTextColor(Color.parseColor("#FF6B6B"))
            gravity = Gravity.CENTER
        }
        val btn = Button(this).apply { text = "Unlock" }

        btn.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now < lockedUntil) {
                msg.text = "Too many tries. Wait ${(lockedUntil - now) / 1000}s"
            } else if (hash(pass.text.toString()) == passHash) {
                failed = 0
                unlocked = true
                msg.text = ""
                pass.setText("")
                onUnlocked()
            } else {
                failed++
                msg.text = "Wrong password"
                pass.setText("")
                if (failed >= 5) {
                    lockedUntil = now + 30_000
                    failed = 0
                }
            }
        }

        lockView.addView(title, LinearLayout.LayoutParams(matchP, wrapP))
        lockView.addView(pass, LinearLayout.LayoutParams(matchP, wrapP))
        lockView.addView(btn, LinearLayout.LayoutParams(matchP, wrapP))
        lockView.addView(msg, LinearLayout.LayoutParams(matchP, wrapP))
    }

    private fun hash(s: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest((salt + s).toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun showState() {
        lockView.visibility = if (unlocked) View.GONE else View.VISIBLE
        chatView.visibility = if (unlocked) View.VISIBLE else View.GONE
    }

    private fun onUnlocked() {
        showState()
        ensurePermissions()
        speak("Welcome. How can I help you today?")
    }

    private fun ensurePermissions() {
        val need = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    // Lock again whenever the app leaves the screen.
    override fun onStop() {
        super.onStop()
        unlocked = false
        recognizer?.cancel()
        if (::micBtn.isInitialized) micBtn.text = "Mic"
        showState()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    // ---------- Chat screen ----------

    private fun buildChatView() {
        chatView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(24), dp(12), dp(12))
        }
        val prefs = getPreferences(MODE_PRIVATE)

        serverField = EditText(this).apply {
            setText(prefs.getString("servers", "http://100.76.151.64:8080"))
            hint = "Server address (http://...:8080)"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA4AF"))
            setHintTextColor(Color.GRAY)
            setSingleLine()
        }
        log = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
        }
        scroll = ScrollView(this).apply { addView(log) }
        input = EditText(this).apply {
            hint = "Type a message"
            maxLines = 3
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val sendBtn = Button(this).apply {
            text = "Send"
            setOnClickListener { send(input.text.toString()) }
        }
        micBtn = Button(this).apply {
            text = "Mic"
            setOnClickListener { toggleMic() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(input, LinearLayout.LayoutParams(0, wrapP, 1f))
            addView(sendBtn, LinearLayout.LayoutParams(wrapP, wrapP))
            addView(micBtn, LinearLayout.LayoutParams(wrapP, wrapP))
        }

        chatView.addView(serverField, LinearLayout.LayoutParams(matchP, wrapP))
        chatView.addView(scroll, LinearLayout.LayoutParams(matchP, 0, 1f))
        chatView.addView(row, LinearLayout.LayoutParams(matchP, wrapP))
    }

    private fun append(line: String) {
        log.append(line + "\n\n")
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val raw = serverField.text.toString().trim()
        val bases = raw.split(Regex("[,\\s]+"))
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
        if (bases.isEmpty()) {
            append("(Enter your server address at the top first)")
            return
        }
        getPreferences(MODE_PRIVATE).edit().putString("servers", raw).apply()

        append("You: $t")
        input.setText("")
        history.put(JSONObject().put("role", "user").put("content", t))
        while (history.length() > 8) history.remove(0)
        while (history.length() > 0 && history.getJSONObject(0).getString("role") != "user") {
            history.remove(0)
        }

        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        for (i in 0 until history.length()) msgs.put(history.get(i))
        val body = JSONObject()
            .put("messages", msgs)
            .put("max_tokens", 300)
            .put("temperature", 0.2)
            .put("response_format", JSONObject().put("type", "json_object"))
            .toString()

        Thread {
            val result: Result<String> = try {
                Result.success(ask(bases, body))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread { handleReply(result) }
        }.start()
    }

    private fun handleReply(result: Result<String>) {
        val content = result.getOrNull()
        if (content == null) {
            append("Error: ${result.exceptionOrNull()?.message}")
            history.remove(history.length() - 1)
            return
        }
        val obj = parseReply(content)
        val say = obj.optString("say", "").trim()
        val mood = obj.optString("mood", "").trim()
        append("AI: $say")
        if (mood.isNotEmpty() && !mood.equals("neutral", ignoreCase = true)) {
            append("(mood guess: $mood)")
        }
        history.put(JSONObject().put("role", "assistant").put("content", obj.toString()))
        if (say.isNotEmpty()) speak(say)
        runActions(obj.optJSONArray("actions"))
    }

    // If the model does not return clean JSON, just speak its text and do no actions.
    private fun parseReply(content: String): JSONObject {
        val cleaned = content.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return try {
            JSONObject(cleaned)
        } catch (e: Exception) {
            JSONObject().put("say", content.trim()).put("mood", "neutral").put("actions", JSONArray())
        }
    }

    // Tries each address in order (3 seconds each) and returns the first that answers.
    private fun pickServer(bases: List<String>): String {
        for (base in bases) {
            try {
                val u = URL(base)
                val port = if (u.port == -1) 80 else u.port
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(u.host, port), 3000) }
                return base
            } catch (e: Exception) {
                // not reachable, try the next address
            }
        }
        throw RuntimeException(
            "Cannot reach the AI server. Check that Tailscale is on in both phones " +
                "and the server is running. Tried: " + bases.joinToString(", ")
        )
    }

    private fun ask(bases: List<String>, body: String): String {
        val base = pickServer(bases)
        val conn = URL("$base/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 240_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw RuntimeException("HTTP $code " + err.take(300))
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
        } finally {
            conn.disconnect()
        }
    }

    // ---------- Actions the AI can ask for ----------

    private fun runActions(arr: JSONArray?) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            try {
                runAction(a)
            } catch (e: Exception) {
                append("(Action failed: ${e.message})")
            }
        }
    }

    private fun runAction(a: JSONObject) {
        when (a.optString("type")) {
            "open_app" -> {
                val name = a.optString("name")
                if (!openApp(name)) append("(App not found: $name)")
            }
            "call" -> callContact(a.optString("contact"))
            "whatsapp" -> whatsapp(a.optString("contact"), a.optString("text"))
            "youtube" -> viewUrl(
                "https://www.youtube.com/results?search_query=" + Uri.encode(a.optString("query")),
                "com.google.android.youtube"
            )
            "search" -> viewUrl(
                "https://www.google.com/search?q=" + Uri.encode(a.optString("query")),
                null
            )
            "shop" -> viewUrl(
                "https://www.amazon.in/s?k=" + Uri.encode(a.optString("query")),
                null
            )
            "alarm" -> setAlarm(a.optInt("hour"), a.optInt("minute"), a.optString("label"))
            "timer" -> setTimer(a.optInt("seconds"), a.optString("label"))
        }
    }

    private fun openApp(name: String): Boolean {
        val q = name.trim().lowercase()
        if (q.isEmpty()) return false
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            ?: return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return true
    }

    private fun viewUrl(url: String, pkg: String?) {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pkg != null) i.setPackage(pkg)
        try {
            startActivity(i)
        } catch (e: ActivityNotFoundException) {
            i.setPackage(null)
            startActivity(i)
        }
    }

    private fun findNumber(who: String): String? {
        val w = who.trim()
        if (w.isEmpty()) return null
        if (w.none { it.isLetter() } && w.count { it.isDigit() } >= 7) return w
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
            arrayOf("%$w%"),
            null
        )
        cursor?.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return null
    }

    private fun callContact(who: String) {
        val raw = findNumber(who)
        if (raw == null) {
            append("(Could not find \"$who\" in contacts)")
            return
        }
        val clean = raw.filter { it.isDigit() || it == '+' }
        val canCall = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        startActivity(Intent(action, Uri.parse("tel:$clean")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // Turns a saved number into digits with a country code (10-digit numbers get 91 for India).
    private fun waNumber(raw: String): String {
        var d = raw.filter { it.isDigit() }
        if (d.length == 11 && d.startsWith("0")) d = d.substring(1)
        if (d.length == 10) d = "91$d"
        return d
    }

    private fun whatsapp(who: String, text: String) {
        val raw = findNumber(who)
        if (raw == null) {
            append("(Could not find \"$who\" in contacts)")
            return
        }
        val num = waNumber(raw)
        // Lets the accessibility service press Send for the next 25 seconds.
        WhatsAppSendService.armUntil = System.currentTimeMillis() + 25_000
        val i = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("whatsapp://send?phone=$num&text=" + Uri.encode(text))
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(i)
        } catch (e: ActivityNotFoundException) {
            i.data = Uri.parse("https://wa.me/$num?text=" + Uri.encode(text))
            startActivity(i)
        }
    }

    private fun setAlarm(hour: Int, minute: Int, label: String) {
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
    }

    private fun setTimer(seconds: Int, label: String) {
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
    }

    // ---------- Voice ----------

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
    }

    private fun toggleMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensurePermissions()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            append("(Speech recognition is not available on this phone)")
            return
        }
        tts?.stop()
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(listener)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        }
        micBtn.text = "Listening..."
        recognizer?.startListening(intent)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            micBtn.text = "Mic"
            append("(mic error $error)")
        }

        override fun onResults(results: Bundle?) {
            micBtn.text = "Mic"
            val heard = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (heard != null) send(heard)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
