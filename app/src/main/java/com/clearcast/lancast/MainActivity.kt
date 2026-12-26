package com.clearcast.lancast

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.clearcast.lancast.ui.ReceiverActivity
import com.clearcast.lancast.ui.SenderActivity
import com.clearcast.lancast.util.AppPrefs
import com.clearcast.lancast.util.DeviceRole
import com.clearcast.lancast.util.DeviceRoleDetector

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = AppPrefs(this)
        val role = prefs.getPreferredRole() ?: DeviceRoleDetector.detectDefaultRole(this)

        val target = when (role) {
            DeviceRole.RECEIVER -> ReceiverActivity::class.java
            DeviceRole.SENDER -> SenderActivity::class.java
        }

        startActivity(Intent(this, target))
        finish()
    }
}
