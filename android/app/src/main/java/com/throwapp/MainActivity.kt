package com.throwapp

import android.content.Intent
import android.os.Bundle
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate
import com.throwapp.systemgesture.CurrentMediaRepository

class MainActivity : ReactActivity() {

  companion object {
    @Volatile
    var pendingNotificationRoute: String? = null
  }

  override fun getMainComponentName(): String = "ThrowApp"

  override fun createReactActivityDelegate(): ReactActivityDelegate =
      DefaultReactActivityDelegate(this, mainComponentName, fabricEnabled)

  override fun onCreate(savedInstanceState: Bundle?) {
    val autoGestureOrigin = handleAutoGesturePreCheck(intent)
    super.onCreate(savedInstanceState)
    if (autoGestureOrigin) {
      @Suppress("DEPRECATION")
      overridePendingTransition(0, 0)
      moveTaskToBack(true)
    }
    captureNotificationRoute(intent)
    CurrentMediaRepository.handleIncomingShareIntent(this, intent)
  }

  override fun onNewIntent(intent: Intent) {
    val autoGestureOrigin = handleAutoGesturePreCheck(intent)
    super.onNewIntent(intent)
    setIntent(intent)
    if (autoGestureOrigin) {
      @Suppress("DEPRECATION")
      overridePendingTransition(0, 0)
      moveTaskToBack(true)
    }
    captureNotificationRoute(intent)
    CurrentMediaRepository.handleIncomingShareIntent(this, intent)
  }

  private fun handleAutoGesturePreCheck(inIntent: Intent?): Boolean {
    if (inIntent == null) return false
    val act = inIntent.action
    if (act != Intent.ACTION_SEND && act != Intent.ACTION_SEND_MULTIPLE) return false
    return CurrentMediaRepository.consumePendingAutoSendSync(inIntent)
  }

  private fun captureNotificationRoute(inIntent: Intent?) {
    val route = inIntent?.getStringExtra(ThrowTransferKeepAliveService.EXTRA_OPEN_MODE)
    if (!route.isNullOrBlank()) {
      pendingNotificationRoute = route
    }
  }
}
