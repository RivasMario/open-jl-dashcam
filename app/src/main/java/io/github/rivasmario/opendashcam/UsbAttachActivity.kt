package io.github.rivasmario.opendashcam

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.Toast

/**
 * Receives USB_DEVICE_ATTACHED for the dashcam. Being the chosen handler means Android
 * grants this app USB permission for the camera with no extra prompt. It never steals
 * the screen unless the user turned on "Open when camera connects".
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            if (Settings(this).openOnAttach) {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            } else {
                Toast.makeText(this, R.string.app_name, Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
