package com.wechip.screenshare

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import dalvik.system.PathClassLoader
import kotlin.system.exitProcess

class DisplayPowerUserService : IDisplayPowerService.Stub() {

    override fun setScreenPower(on: Boolean): Boolean {
        val mode = if (on) 2 else 0 // POWER_MODE_NORMAL = 2, POWER_MODE_OFF = 0
        if (Build.VERSION.SDK_INT >= 34 && tryDisplayControl(mode)) return true
        if (trySurfaceControlPhysical(mode)) return true
        if (trySurfaceControlInternal(mode)) return true
        if (tryDisplayManagerGlobal(on)) return true
        return false
    }

    override fun destroy() {
        exitProcess(0)
    }

    @SuppressLint("PrivateApi")
    private fun tryDisplayControl(mode: Int): Boolean {
        return try {
            val sysPath = System.getenv("SYSTEMSERVERCLASSPATH") ?: "/system/framework/services.jar"
            val loader = PathClassLoader(sysPath, ClassLoader.getSystemClassLoader())
            val dcClass = Class.forName("com.android.server.display.DisplayControl", true, loader)
            val getIds = dcClass.getMethod("getPhysicalDisplayIds")
            val ids = getIds.invoke(null) as? LongArray ?: return false
            if (ids.isEmpty()) return false
            val getToken = dcClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            val token = getToken.invoke(null, ids[0]) as? IBinder ?: return false
            invokeSetDisplayPowerMode(token, mode)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("PrivateApi")
    private fun trySurfaceControlPhysical(mode: Int): Boolean {
        return try {
            val scClass = Class.forName("android.view.SurfaceControl")
            val getIds = scClass.getMethod("getPhysicalDisplayIds")
            val ids = getIds.invoke(null) as? LongArray ?: return false
            if (ids.isEmpty()) return false
            val getToken = scClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            val token = getToken.invoke(null, ids[0]) as? IBinder ?: return false
            invokeSetDisplayPowerMode(token, mode)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("PrivateApi")
    private fun trySurfaceControlInternal(mode: Int): Boolean {
        return try {
            val scClass = Class.forName("android.view.SurfaceControl")
            val token = try {
                scClass.getMethod("getInternalDisplayToken").invoke(null) as? IBinder
            } catch (_: Throwable) {
                scClass.getMethod("getBuiltInDisplay", Int::class.javaPrimitiveType)
                    .invoke(null, 0) as? IBinder
            } ?: return false
            invokeSetDisplayPowerMode(token, mode)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("PrivateApi")
    private fun invokeSetDisplayPowerMode(token: IBinder, mode: Int): Boolean {
        val scClass = Class.forName("android.view.SurfaceControl")
        val method = scClass.getMethod(
            "setDisplayPowerMode",
            IBinder::class.java,
            Int::class.javaPrimitiveType
        )
        method.invoke(null, token, mode)
        return true
    }

    @SuppressLint("PrivateApi")
    private fun tryDisplayManagerGlobal(on: Boolean): Boolean {
        return try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val instance = dmgClass.getMethod("getInstance").invoke(null) ?: return false
            val req = dmgClass.getMethod(
                "requestDisplayPower",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType
            )
            req.invoke(instance, 0, on)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
