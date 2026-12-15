package com.throwapp.systemgesture

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import com.throwapp.MainActivity

/**
 * Translucent share target for ACTION_SEND and ACTION_SEND_MULTIPLE.
 *
 * When a share originates from an Air Gesture (marked with CurrentMediaRepository.EXTRA_AUTO_GESTURE_CODE),
 * this invisible activity retains temporary URI permissions long enough for CurrentMediaRepository to stage
 * all selected files, triggers the native Kotlin overlay directly, and closes without opening MainActivity.
 *
 * When a human shares manually from another app ("not auto gesture"), it forwards cleanly to MainActivity.
 */
class ThrowShareBridgeActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var finished = false
    private val safetyTimeout = Runnable { finishCleanly() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        processIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processIncomingIntent(intent)
    }

    private fun processIncomingIntent(inIntent: Intent?) {
        val action = inIntent?.action
        if (inIntent == null || (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE)) {
            finishCleanly()
            return
        }

        val isAutoGesture = CurrentMediaRepository.consumePendingAutoSendSync(inIntent)
        if (!isAutoGesture) {
            // Manual human Share -> THROW: forward to MainActivity cleanly
            val fwd = Intent(inIntent).apply {
                component = ComponentName(this@ThrowShareBridgeActivity, MainActivity::class.java)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            try {
                startActivity(fwd)
            } catch (_: Exception) {}
            finishCleanly()
            return
        }

        // Gesture-triggered automated multi/single share: keep Activity invisible until URIs are staged
        handler.postDelayed(safetyTimeout, 3500L)
        CurrentMediaRepository.handleIncomingShareIntent(this, inIntent) {
            handler.post { finishCleanly() }
        }
    }

    private fun finishCleanly() {
        if (finished) return
        finished = true
        handler.removeCallbacks(safetyTimeout)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
