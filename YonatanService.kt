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
    private var lastStatus = ""
    private var lastEvent = 0L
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
            handler.postDelayed({ restartRecognizer() }, 1500)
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

    private fun status(s: String) {
        lastStatus = s
        onText?.invoke(lastHeard, s)
    }

    private fun note(s: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logBuf.add("$t $s")
        while (logBuf.size > 8) logBuf.removeAt(0)
        logText = logBuf.joinToString("\n")
        onText?.invoke(lastHeard, lastStatus)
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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale.forLanguageTag("am-ET"))
            ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    listen()
                }

                override fun onError(utteranceId: String?) {
                    listen()
                }
            })
        }
        if (available) {
            listen()
            handler.postDelayed(watchdog, 15000)
        } else {
            status("በዚህ ታብሌት ላይ የድምፅ መለያ አገልግሎት (Google) የለም")
        }
    }

    private fun restartRecognizer() {
        if (!available) return
        try {
            recognizer.destroy()
        } catch (e: Exception) {
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer.setRecognitionListener(this)
        lastEvent = System.currentTimeMillis()
        listen()
    }

    private fun listen() {
        handler.post {
            if (!available) return@post
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            recognizer.startListening(i)
        }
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
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            note("ማይክ ፍቃድ የለም")
            status("ስህተት: ማይክ ፍቃድ የለም")
            return
        }
        recognizer.cancel()
        if (error == 12 || error == 13) {
            lang = "en-US"
            note("ቋንቋ ስህተት ${errName(error)} → English")
            status("ስህተት: ${errName(error)}። ወደ English ቀየርኩ")
            handler.postDelayed({ listen() }, 1500)
            return
        }
        if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            note("ስህተት ${errName(error)}")
        }
        status("ስህተት: ${errName(error)}")
        handler.postDelayed({ listen() }, 1200)
    }

    override fun onResults(results: Bundle?) {
        lastEvent = System.currentTimeMillis()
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
            else -> say(text, "አልገባኝም፣ እባክህ ድገመው")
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

    private fun say(heard: String, reply: String) {
        status(reply)
        if (ttsReady) {
            tts.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "y")
        } else {
            handler.postDelayed({ listen() }, 1500)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: Exception) {
        }
        if (available) recognizer.destroy()
        tts.shutdown()
        cpuLock?.release()
        super.onDestroy()
    }
}
