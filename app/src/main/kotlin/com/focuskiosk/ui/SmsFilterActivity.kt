package com.focuskiosk.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** Legacy entrypoint — forwards cleanly to the unified Notification Control hub. */
class SmsFilterActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, NotificationControlActivity::class.java))
        finish()
    }
}
