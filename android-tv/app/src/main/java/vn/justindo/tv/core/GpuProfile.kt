package vn.justindo.tv.core

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache

object GpuProfile {
    @Volatile
    var lowGpu: Boolean = false
        private set

    fun isLowGpu(context: Context): Boolean {
        val detected = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.deviceConfigurationInfo.reqGlEsVersion < 0x30000
        }.getOrDefault(false)
        lowGpu = detected
        return detected
    }

    fun configureCoil(context: Context, isLowGpu: Boolean) {
        val memPct = if (isLowGpu) 0.14 else 0.22
        val loader = ImageLoader.Builder(context)
            .bitmapConfig(if (isLowGpu) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888)
            .allowHardware(true)
            .crossfade(if (isLowGpu) 0 else 150)
            .memoryCache {
                MemoryCache.Builder(context)
                    .maxSizePercent(memPct)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache"))
                    .maxSizeBytes(if (isLowGpu) 40L * 1024 * 1024 else 80L * 1024 * 1024)
                    .build()
            }
            .build()
        Coil.setImageLoader(loader)
    }
}
