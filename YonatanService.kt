package com.yonatan.ai

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class YonatanService : Service(), RecognitionListener, TextToSpeech.OnInitListener {

    companion object {
        var lang = "am-ET"
        var logText = ""
        var onText: ((String, String) -> Unit)? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var recognizer: SpeechRecognizer
    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private var available = true
    private var lastHeard = ""
    private var lastReply = ""
    private var lastStatus = ""
    private var lastEvent = 0L
    private var speakSeq = 0
    private var listening = false
    private var lastErrName = ""
    private val listenRunnable = Runnable { startNow() }
    private val rebuildRunnable = Runnable { restartRecognizer() }
    private var player: MediaPlayer? = null

    @Volatile
    private var speaking = false

    @Volatile
    private var thinking = false

    @Volatile
    private var ttsErr = ""

    private val history = ArrayList<Pair<String, String>>()
    private val models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-2.5-flash")
    private val ttsModels = listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")
    private val logBuf = ArrayList<String>()
    private var cpuLock: PowerManager.WakeLock? = null
    private val skip = setOf("ደውል", "ደውልልኝ", "ደውልለት", "ደውልላት", "ለ", "call", "ስልክ")

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                note("ስክሪን ጠፋ")
            } else if (intent?.action == Intent.ACTION_SCREEN_ON) {
                note("ስክሪን በራ")
            }
            handler.removeCallbacks(rebuildRunnable)
            handler.postDelayed(rebuildRunnable, 1500)
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (available && System.currentTimeMillis() - lastEvent > 30000) {
                note("ዝም አለ፣ እንደገና አስጀመርኩ")
                restartRecognizer()
            }
            handler.postDelayed(this, 15000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    private fun apiKey(): String {
        return getSharedPreferences("yonatan", Context.MODE_PRIVATE)
            .getString("gemini_key", "") ?: ""
    }

    private fun refresh() {
        onText?.invoke(lastHeard, "መልስ:\n$lastReply\n\n[$lastStatus]")
    }

    private fun status(s: String) {
        lastStatus = s
        refresh()
    }

    private fun note(s: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logBuf.add("$t $s")
        while (logBuf.size > 8) logBuf.removeAt(0)
        logText = logBuf.joinToString("\n")
        refresh()
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("yonatan", "YONATAN AI", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "yonatan")
            .setContentTitle("YONATAN AI")
            .setContentText("እየሰማሁ ነው")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }

        val pm = getSystemService(PowerManager::class.java)
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yonatan:cpu")
        cpuLock?.acquire()

        available = SpeechRecognizer.isRecognitionAvailable(this)
        tts = TextToSpeech(this, this)
        if (available) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer.setRecognitionListener(this)
        }
        lastEvent = System.currentTimeMillis()

        val f = IntentFilter()
        f.addAction(Intent.ACTION_SCREEN_OFF)
        f.addAction(Intent.ACTION_SCREEN_ON)
        registerReceiver(screenReceiver, f)
    }

    override fun onInit(st: Int) {
        var code = -9
        if (st == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale.forLanguageTag("am-ET"))
            code = r
            ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    speaking = false
                    listen(500)
                }

                override fun onError(utteranceId: String?) {
                    speaking = false
                    listen(500)
                }
            })
        }
        note(if (ttsReady) "የታብሌቱ አማርኛ ድምፅ አለ" else "የታብሌቱ አማርኛ ድምፅ የለም፣ የGemini ድምፅ እጠቀማለሁ")
        val engine = if (::tts.isInitialized) tts.defaultEngine else "?"
        note("ሞተር: $engine st=$st lang=$code")
        if (available) {
            listen()
            handler.postDelayed(watchdog, 15000)
        } else {
            status("በዚህ ታብሌት ላይ የድምፅ መለያ አገልግሎት (Google) የለም")
        }
    }

    private fun restartRecognizer() {
        if (!available) return
        listening = false
        try {
            recognizer.destroy()
        } catch (e: Exception) {
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer.setRecognitionListener(this)
        lastEvent = System.currentTimeMillis()
        listen(800)
    }

    private fun listen(delay: Long = 300) {
        handler.removeCallbacks(listenRunnable)
        handler.postDelayed(listenRunnable, delay)
    }

    private fun startNow() {
        if (!available || speaking || thinking || listening) return
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        listening = true
        recognizer.startListening(i)
    }

    private fun errName(e: Int): String {
        return when (e) {
            SpeechRecognizer.ERROR_AUDIO -> "AUDIO (ማይክ ችግር)"
            SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "PERMISSION (ፍቃድ የለም)"
            SpeechRecognizer.ERROR_NETWORK -> "NETWORK (ኢንተርኔት)"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH (ሰማሁ ግን አልገባኝም)"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
            SpeechRecognizer.ERROR_SERVER -> "SERVER"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT (ድምፅ አልሰማሁም)"
            12 -> "LANGUAGE_NOT_SUPPORTED (ቋንቋው አይደገፍም)"
            13 -> "LANGUAGE_UNAVAILABLE (ቋንቋው አልወረደም)"
            else -> "ኮድ $e"
        }
    }

    override fun onReadyForSpeech(params: Bundle?) {
        lastEvent = System.currentTimeMillis()
        status("ዝግጁ ነኝ፣ ተናገር ($lang)")
    }

    override fun onBeginningOfSpeech() {
        status("ድምፅ ሰማሁ...")
    }

    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onPartialResults(partialResults: Bundle?) {
        val t = partialResults
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
        if (!t.isNullOrBlank()) status("እየሰማሁ: $t")
    }

    override fun onError(error: Int) {
        lastEvent = System.currentTimeMillis()
        listening = false
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            note("ማይክ ፍቃድ የለም")
            status("ስህተት: ማይክ ፍቃድ የለም")
            return
        }
        val name = errName(error)
        if (name != lastErrName &&
            error != SpeechRecognizer.ERROR_NO_MATCH &&
            error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        ) {
            note("ስህተት $name")
        }
        lastErrName = name
        status("ስህተት: $name")
        if (error == SpeechRecognizer.ERROR_CLIENT ||
            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
            error == 11
        ) {
            handler.removeCallbacks(rebuildRunnable)
            handler.postDelayed(rebuildRunnable, 2500)
        } else {
            listen(1000)
        }
    }

    override fun onResults(results: Bundle?) {
        lastEvent = System.currentTimeMillis()
        listening = false
        lastErrName = ""
        if (thinking || speaking) return
        val text = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
        if (text.isNullOrBlank()) {
            listen()
        } else {
            lastHeard = text
            note("ሰማሁ: $text")
            handle(text)
        }
    }

    private fun has(t: String, vararg w: String): Boolean = w.any { t.contains(it) }

    private fun handle(text: String) {
        val t = text.trim().lowercase()
        val words = t.split(" ").toSet()
        val screen = has(t, "ስክሪን", "ስክሬን", "screen")
        val off = "off" in words || has(t, "አጥፋ", "ኦፍ", "ዝጋ")
        val on = "on" in words || has(t, "አብራ", "ኦን")
        when {
            screen && off -> screenOff(text)
            screen && on -> screenOn(text)
            has(t, "ደውል", "call") -> doCall(text, t)
            else -> chat(text)
        }
    }

    private fun postJson(model: String, key: String, body: JSONObject): Pair<Int, String> {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 40000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", key)
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        return Pair(code, resp)
    }

    private fun errMessage(resp: String): String {
        return try {
            JSONObject(resp).getJSONObject("error").getString("message")
        } catch (e: Exception) {
            resp
        }
    }

    private fun chat(text: String) {
        val key = apiKey()
        if (key.isBlank()) {
            say(text, "የGemini ቁልፍ አልገባም። በአፑ ውስጥ ቁልፉን ለጥፈህ አስቀምጥ።")
            return
        }
        thinking = true
        status("እያሰብኩ ነው...")
        note("ወደ Gemini ላክሁ")
        val msgs = ArrayList<Pair<String, String>>(history)
        msgs.add(Pair("user", text))
        Thread {
            val result = askGemini(key, msgs)
            handler.post {
                thinking = false
                if (result.first) {
                    history.add(Pair("user", text))
                    history.add(Pair("model", result.second))
                    while (history.size > 12) {
                        history.removeAt(0)
                        history.removeAt(0)
                    }
                    note("መልስ ደረሰ")
                    say(text, result.second)
                } else {
                    note(result.second.take(60))
                    say(text, result.second, "ስህተት አጋጥሟል፣ ስክሪኑን ተመልከት")
                }
            }
        }.start()
    }

    private fun askGemini(key: String, msgs: List<Pair<String, String>>): Pair<Boolean, String> {
        val sys = "You are YONATAN AI, a warm, close friend of Yonatan. " +
            "Always answer in Amharic (Ethiopic script) unless he speaks another language. " +
            "You talk by voice, so answer in one to three short, natural sentences, like a friend. " +
            "No lists, no markdown, no emojis. " +
            "If he asks you to make a call or turn the screen on or off, tell him to say a command like: " +
            "ስክሪን አጥፋ, ስክሪን አብራ, or the contact name followed by ደውል."
        val contents = JSONArray()
        for (m in msgs) {
            contents.put(
                JSONObject()
                    .put("role", m.first)
                    .put("parts", JSONArray().put(JSONObject().put("text", m.second)))
            )
        }
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys)))
            )
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 1024))
        var lastErr = "ስህተት"
        for (model in models) {
            try {
                val r = postJson(model, key, body)
                val code = r.first
                val resp = r.second
                if (code in 200..299) {
                    val parts = JSONObject(resp)
                        .getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        sb.append(parts.getJSONObject(i).optString("text", ""))
                    }
                    val t = sb.toString().trim()
                    if (t.isNotEmpty()) return Pair(true, t)
                    lastErr = "ባዶ መልስ መጣ ($model)"
                } else {
                    lastErr = "ስህተት $code: ${errMessage(resp).take(160)}"
                    if (code == 400 || code == 401 || code == 403) return Pair(false, lastErr)
                }
            } catch (e: Exception) {
                return Pair(false, "ስህተት: ${e.message}")
            }
        }
        return Pair(false, lastErr)
    }

    private fun ttsGemini(key: String, text: String): ByteArray? {
        val clean = text.replace(Regex("[*#_`]"), "")
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", clean)))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put("voiceConfig", JSONObject().put("voice", "Kore"))
                    )
            )
        ttsErr = "ድምፅ ስህተት"
        for (model in ttsModels) {
            try {
                val r = postJson(model, key, body)
                if (r.first in 200..299) {
                    val data = JSONObject(r.second)
                        .getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getJSONObject("inlineData")
                        .getString("data")
                    return ensureWav(Base64.decode(data, Base64.DEFAULT))
                } else {
                    ttsErr = if (r.first == 429) {
                        "የነጻ የድምፅ ገደብ አለቀ (429)፣ ጽሑፉን አንብብ"
                    } else {
                        "ድምፅ ስህተት ${r.first}: ${errMessage(r.second).take(120)}"
                    }
                }
            } catch (e: Exception) {
                ttsErr = "ድምፅ ስህተት: ${e.message}"
            }
        }
        return null
    }

    private fun ensureWav(b: ByteArray): ByteArray {
        if (b.size > 4 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()
        ) {
            return b
        }
        val rate = 24000
        val ch = 1
        val bits = 16
        val out = ByteArray(44 + b.size)
        fun w32(o: Int, v: Int) {
            out[o] = v.toByte()
            out[o + 1] = (v shr 8).toByte()
            out[o + 2] = (v shr 16).toByte()
            out[o + 3] = (v shr 24).toByte()
        }
        fun w16(o: Int, v: Int) {
            out[o] = v.toByte()
            out[o + 1] = (v shr 8).toByte()
        }
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        w32(4, 36 + b.size)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        w32(16, 16)
        w16(20, 1)
        w16(22, ch)
        w32(24, rate)
        w32(28, rate * ch * bits / 8)
        w16(32, ch * bits / 8)
        w16(34, bits)
        "data".toByteArray(Charsets.US_ASCII).copyInto(out, 36)
        w32(40, b.size)
        b.copyInto(out, 44)
        return out
    }

    private fun playWav(bytes: ByteArray) {
        try {
            val f = File(cacheDir, "reply.wav")
            f.writeBytes(bytes)
            player?.release()
            val mp = MediaPlayer()
            player = mp
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener {
                speaking = false
                listen(500)
            }
            mp.setOnErrorListener { _, _, _ ->
                speaking = false
                listen(500)
                true
            }
            mp.prepare()
            mp.start()
        } catch (e: Exception) {
            note("ድምፅ ማጫወት ስህተት: ${e.message}")
            speaking = false
            listen(800)
        }
    }

    private fun screenOff(heard: String) {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(this, AdminReceiver::class.java)
        if (dpm.isAdminActive(admin)) {
            say(heard, "ስክሪን ጠፍቷል")
            dpm.lockNow()
        } else {
            say(heard, "የአስተዳዳሪ ፍቃድ አልተሰጠም")
        }
    }

    private fun screenOn(heard: String) {
        note("ስክሪን አብራ ትእዛዝ ደረሰ")
        val pm = getSystemService(PowerManager::class.java)
        @Suppress("DEPRECATION")
        val wl = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "yonatan:screen"
        )
        wl.acquire(10000)
        wakeByNotification()
        say(heard, "ስክሪን በርቷል")
    }

    private fun wakeByNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("yonatan_wake", "Wake", NotificationManager.IMPORTANCE_HIGH)
            )
            val open = Intent(this, MainActivity::class.java)
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, "yonatan_wake")
                .setContentTitle("YONATAN AI")
                .setContentText("ስክሪን ይበራል")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setCategory(Notification.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .build()
            nm.notify(2, n)
            handler.postDelayed({ nm.cancel(2) }, 6000)
            note("የማብራት ማሳወቂያ ተላከ")
        } catch (e: Exception) {
            note("የማብራት ስህተት: ${e.message}")
        }
    }

    private fun findNumber(name: String): String? {
        return try {
            val c = contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                arrayOf("%$name%"),
                null
            )
            c?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        }
    }

    private fun doCall(heard: String, t: String) {
        var number: String? = null
        val digits = t.filter { it.isDigit() || it == '+' }
        if (digits.length >= 7) number = digits
        if (number == null) {
            for (w in t.split(" ")) {
                if (w.length < 2 || w in skip) continue
                number = findNumber(w)
                if (number == null && w.startsWith("ለ") && w.length > 2) {
                    number = findNumber(w.substring(1))
                }
                if (number != null) break
            }
        }
        if (number == null) {
            say(heard, "ቁጥሩን አላገኘሁም")
            return
        }
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            say(heard, "የጥሪ ፍቃድ የለም")
            return
        }
        say(heard, "እደውላለሁ")
        val tm = getSystemService(TelecomManager::class.java)
        tm.placeCall(Uri.fromParts("tel", number, null), Bundle())
    }

    private fun say(heard: String, reply: String, speech: String = reply) {
        lastReply = reply
        val canSpeak = ttsReady || apiKey().isNotBlank()
        status(if (canSpeak) "እየተናገርኩ ነው..." else "ድምፅ የለም፣ ጽሑፉን አንብብ")
        speak(speech)
    }

    private fun speak(text: String) {
        if (ttsReady) {
            speaking = true
            val id = ++speakSeq
            val r = tts.speak(text.replace(Regex("[*#_`]"), ""), TextToSpeech.QUEUE_FLUSH, null, "y")
            if (r != TextToSpeech.SUCCESS) {
                speaking = false
                listen(800)
                return
            }
            handler.postDelayed({
                if (speaking && speakSeq == id) {
                    speaking = false
                    listen()
                }
            }, 25000)
            return
        }
        val key = apiKey()
        if (key.isBlank()) {
            listen(1500)
            return
        }
        speaking = true
        val id = ++speakSeq
        Thread {
            val wav = ttsGemini(key, text)
            handler.post {
                if (!speaking || speakSeq != id) return@post
                if (wav != null) {
                    playWav(wav)
                } else {
                    note(ttsErr.take(70))
                    status(ttsErr)
                    speaking = false
                    listen(800)
                }
            }
        }.start()
        handler.postDelayed({
            if (speaking && speakSeq == id) {
                speaking = false
                listen()
            }
        }, 45000)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: Exception) {
        }
        player?.release()
        if (available) recognizer.destroy()
        tts.shutdown()
        cpuLock?.release()
        super.onDestroy()
    }
}
