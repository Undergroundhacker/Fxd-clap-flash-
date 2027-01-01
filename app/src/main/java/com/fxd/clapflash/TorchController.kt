package com.fxd.clapflash

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Safe wrapper around the camera torch. Use from the main thread. */
class TorchController(context: Context) {
    private val manager =
        context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val cameraId: String? = findFlashCamera()

    /** Real torch state, including changes made by Quick Settings or other apps. */
    var isOn = false
        private set
    var isAvailable = cameraId != null
        private set

    val hasFlash: Boolean get() = cameraId != null

    private val callback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(id: String, enabled: Boolean) {
            if (id == cameraId) {
                isOn = enabled
                isAvailable = true
            }
        }

        override fun onTorchModeUnavailable(id: String) {
            if (id == cameraId) {
                isOn = false
                isAvailable = false
            }
        }
    }

    init {
        if (cameraId != null) {
            runCatching { manager?.registerTorchCallback(callback, Handler(Looper.getMainLooper())) }
                .onFailure { Log.w(TAG, "registerTorchCallback failed", it) }
        }
    }

    fun toggle(): Boolean = setTorch(!isOn)

    /** Returns false instead of throwing when the camera is busy or missing. */
    fun setTorch(on: Boolean): Boolean {
        val id = cameraId ?: return false
        val cameraManager = manager ?: return false
        return runCatching { cameraManager.setTorchMode(id, on) }
            .onSuccess { isOn = on }
            .onFailure { Log.w(TAG, "setTorchMode($on) failed", it) }
            .isSuccess
    }

    fun close() {
        runCatching { manager?.unregisterTorchCallback(callback) }
    }

    private fun findFlashCamera(): String? = runCatching {
        val cameraManager = manager ?: return null
        val withFlash = cameraManager.cameraIdList.filter { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }.getOrDefault(false)
        }
        withFlash.firstOrNull { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        } ?: withFlash.firstOrNull()
    }.getOrNull()

    private companion object {
        const val TAG = "FxdTorch"
    }
}
