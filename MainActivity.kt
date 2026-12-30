package com.yonatan.ai

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var tv: TextView
    private lateinit var btn: Button
    private var askedPerm = false
    private var askedAdmin = false
    private var askedBattery = false

    private fun label(): String {
        return if (YonatanService.lang == "am-ET") {
            "ቋንቋ: አማርኛ (ለመቀየር ንካ)"
        } else {
            "Language: English (tap to change)"
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER
        box.setPadding(40, 40, 40, 40)

        tv = TextView(this)
        tv.textSize = 22f
        tv.gravity = Gravity.CENTER
        tv.text = "YONATAN AI"

        btn = Button(this)
        btn.textSize = 20f
        btn.text = label()
        btn.setOnClickListener {
            YonatanService.lang = if (YonatanService.lang == "am-ET") "en-US" else "am-ET"
            btn.text = label()
        }

        box.addView(tv)
        box.addView(btn)
        setContentView(box)

        YonatanService.onText = { heard, status ->
            runOnUiThread {
                tv.text = "ሰማሁ:\n$heard\n\n$status\n\n— ታሪክ —\n${YonatanService.logText}"
                btn.text = label()
            }
        }
        step()
    }

    private fun needed(): List<String> {
        val l = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) {
            l.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return l
    }

    private fun step() {
        val missing = needed().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty() && !askedPerm) {
            askedPerm = true
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            tv.text = "የማይክሮፎን ፍቃድ ያስፈልጋል። አፑን እንደገና ክፈት።"
            return
        }
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(this, AdminReceiver::class.java)
        if (!dpm.isAdminActive(admin) && !askedAdmin) {
            askedAdmin = true
            val i = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            startActivityForResult(i, 2)
            return
        }
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !askedBattery) {
            askedBattery = true
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = Uri.parse("package:$packageName")
            startActivityForResult(i, 3)
            return
        }
        tv.text = "YONATAN AI እየጀመረ ነው..."
        startForegroundService(Intent(this, YonatanService::class.java))
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        step()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        step()
    }
}
