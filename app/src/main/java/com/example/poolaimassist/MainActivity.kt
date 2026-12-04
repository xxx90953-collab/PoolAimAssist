package com.example.poolaimassist

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }

        status = TextView(this).apply {
            text = "Pool Aim Assist جاهز"
            textSize = 20f
            gravity = Gravity.CENTER
        }

        val overlayButton = Button(this).apply {
            text = "السماح بالظهور فوق التطبيقات"
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        val startButton = Button(this).apply {
            text = "ابدأ التصويب"
            setOnClickListener {
                if (Settings.canDrawOverlays(this@MainActivity)) {
                    val manager = getSystemService(
                        MEDIA_PROJECTION_SERVICE
                    ) as MediaProjectionManager

                    startActivityForResult(
                        manager.createScreenCaptureIntent(),
                        100
                    )
                } else {
                    status.text = "فعّل صلاحية الظهور فوق التطبيقات أولاً"
                }
            }
        }

        layout.addView(status)
        layout.addView(overlayButton)
        layout.addView(startButton)

        setContentView(layout)
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == 100 && resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, OverlayService::class.java).apply {
                putExtra("extra_result_code", resultCode)
                putExtra("extra_result_data", data)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }

            status.text = "تم إرسال طلب التشغيل"
        } else {
            status.text = "لم تتم الموافقة على تصوير الشاشة"
        }
    }
}
