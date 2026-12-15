package com.throwapp.anywhere

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.throwapp.systemgesture.GestureSharePrefs
import java.util.concurrent.Executors

class ThrowAnywhereModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = "ThrowAnywhere"

    private val healthExecutor = Executors.newSingleThreadExecutor()

    private val manager: ThrowAnywhereManager by lazy {
        ThrowAnywhereManager(
            context = reactContext,
            onState = { state -> emitEvent("onAnywhereStateChange", stateToMap(state)) },
            onProgress = { prog -> emitEvent("onAnywhereProgress", progressToMap(prog)) }
        )
    }

    override fun invalidate() {
        super.invalidate()
        manager.destroy()
        healthExecutor.shutdownNow()
    }

    @ReactMethod
    fun addListener(eventName: String) {}

    @ReactMethod
    fun removeListeners(count: Int) {}

    @ReactMethod
    fun getConfig(promise: Promise) {
        val ice = GestureSharePrefs.getAnywhereIceConfig(reactContext)
        promise.resolve(Arguments.createMap().apply {
            putString("serverUrl", GestureSharePrefs.getAnywhereServerUrl(reactContext))
            putString("stunUrl", ice["stunUrl"] ?: "stun:stun.l.google.com:19302")
            putString("turnUrl", ice["turnUrl"] ?: "")
            putString("turnUsername", ice["turnUsername"] ?: "")
            putString("turnCredential", ice["turnCredential"] ?: "")
        })
    }

    @ReactMethod
    fun setConfig(
        serverUrl: String,
        stunUrl: String,
        turnUrl: String,
        turnUsername: String,
        turnCredential: String,
        promise: Promise
    ) {
        GestureSharePrefs.setAnywhereServerUrl(reactContext, serverUrl)
        GestureSharePrefs.setAnywhereIceConfig(reactContext, stunUrl, turnUrl, turnUsername, turnCredential)
        promise.resolve(true)
    }

    @ReactMethod
    fun checkBackendHealth(overrideUrl: String?, promise: Promise) {
        healthExecutor.execute {
            try {
                val res = manager.checkBackendHealth(overrideUrl)
                promise.resolve(Arguments.createMap().apply {
                    putBoolean("ok", res.optBoolean("ok", false))
                    putString("status", res.optString("status", "unknown"))
                    putString("version", res.optString("version", ""))
                    putString("engine", res.optJSONObject("db")?.optString("engine", "") ?: "")
                })
            } catch (e: Exception) {
                promise.reject("HEALTH_FAILED", e.message ?: "Unable to reach backend", e)
            }
        }
    }

    @ReactMethod
    fun getState(promise: Promise) {
        promise.resolve(stateToMap(manager.getCurrentState()))
    }

    @ReactMethod
    fun createShare(filesArray: ReadableArray, promise: Promise) {
        val list = mutableListOf<AnywhereFileItem>()
        for (i in 0 until filesArray.size()) {
            val m = filesArray.getMap(i) ?: continue
            val uri = m.getString("uri") ?: continue
            val name = m.getString("name") ?: "file"
            val size = m.getDouble("size").toLong()
            val mime = m.getString("mimeType") ?: "application/octet-stream"
            if (size > 0L) {
                list.add(AnywhereFileItem(uri, name, size, mime))
            }
        }
        if (list.isEmpty()) {
            promise.reject("NO_FILES", "Select at least one valid file.")
            return
        }
        manager.createShare(list)
        promise.resolve(true)
    }

    @ReactMethod
    fun joinShare(code: String, promise: Promise) {
        manager.joinShare(code)
        promise.resolve(true)
    }

    @ReactMethod
    fun acceptIncomingTransfer(promise: Promise) {
        manager.acceptIncomingTransfer()
        promise.resolve(true)
    }

    @ReactMethod
    fun rejectIncomingTransfer(promise: Promise) {
        manager.rejectIncomingTransfer()
        promise.resolve(true)
    }

    @ReactMethod
    fun renewSession(promise: Promise) {
        manager.renewSession()
        promise.resolve(true)
    }

    @ReactMethod
    fun cancelSession(promise: Promise) {
        manager.cancelSession()
        promise.resolve(true)
    }

    @ReactMethod
    fun copyText(text: String, promise: Promise) {
        try {
            val cb = reactContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("THROW Code", text))
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    private fun stateToMap(s: AnywhereUiState): WritableMap {
        val filesArr = Arguments.createArray()
        for (f in s.files) {
            filesArr.pushMap(Arguments.createMap().apply {
                putString("uri", f.uri)
                putString("name", f.name)
                putDouble("size", f.size.toDouble())
                putString("mimeType", f.mimeType)
            })
        }
        val savedArr = Arguments.createArray()
        for (sf in s.savedFiles) {
            savedArr.pushMap(Arguments.createMap().apply {
                putString("fileName", sf.fileName)
                putDouble("fileSize", sf.fileSize.toDouble())
                putString("savedUri", sf.savedUri)
                putString("displayPath", sf.displayPath)
                putString("mimeType", sf.mimeType)
                putString("sha256", sf.sha256)
            })
        }
        return Arguments.createMap().apply {
            putString("role", s.role)
            putString("phase", s.phase)
            putString("roomId", s.roomId)
            putString("code", s.code)
            putDouble("expiresAtMs", s.expiresAtMs.toDouble())
            putString("peerName", s.peerName)
            putString("iceState", s.iceState)
            putString("statusMessage", s.statusMessage)
            putString("errorMessage", s.errorMessage)
            putArray("files", filesArr)
            putArray("savedFiles", savedArr)
            putDouble("durationMs", s.durationMs.toDouble())
        }
    }

    private fun progressToMap(p: AnywhereProgress): WritableMap {
        return Arguments.createMap().apply {
            putString("role", p.role)
            putInt("fileIndex", p.fileIndex)
            putInt("fileCount", p.fileCount)
            putString("fileName", p.fileName)
            putDouble("fileBytesTransferred", p.fileBytesTransferred.toDouble())
            putDouble("fileTotalBytes", p.fileTotalBytes.toDouble())
            putDouble("bytesTransferred", p.bytesTransferred.toDouble())
            putDouble("totalBytes", p.totalBytes.toDouble())
            putDouble("progress", p.progress)
            putDouble("speedBps", p.speedBps)
            putDouble("etaSeconds", p.etaSeconds)
        }
    }

    private fun emitEvent(name: String, params: WritableMap) {
        if (!reactContext.hasActiveReactInstance()) return
        reactContext
            .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
            .emit(name, params)
    }
}
