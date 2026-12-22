package eu.kanade.tachiyomi.data.coil.avif

import android.app.ActivityManager
import android.content.Context

internal const val AVIF_MIB = 1024L * 1024L
internal const val AVIF_GIB = 1024L * AVIF_MIB

data class AvifAnimationPolicy(
    val memoryBudgetBytes: Long,
    val allowDownsampling: Boolean,
)

data class AvifAnimationDeviceProfile(
    val totalMemoryBytes: Long,
    val heapLimitBytes: Long,
    val isLowRam: Boolean,
) {
    val maxMemoryLimitMb: Int
        get() = minOf(
            512L,
            heapLimitBytes / AVIF_MIB / 2L,
            totalMemoryBytes / AVIF_MIB / 16L,
        ).coerceAtLeast(16L).toInt()

    val recommendedMemoryLimitMb: Int
        get() {
            val (divisor, capMb) = when {
                isLowRam -> 12L to 32L
                totalMemoryBytes < 6L * AVIF_GIB -> 6L to 96L
                totalMemoryBytes >= 10L * AVIF_GIB -> 2L to 256L
                else -> 4L to 256L
            }
            val rawMb = minOf(heapLimitBytes / AVIF_MIB / divisor, capMb, maxMemoryLimitMb.toLong())
            val floored = (rawMb / 16L) * 16L
            return floored.coerceAtLeast(16L).toInt()
        }

    fun resolveMemoryLimitMb(configuredMb: Int): Int {
        return if (configuredMb <= 0) {
            recommendedMemoryLimitMb
        } else {
            configuredMb.coerceIn(16, maxMemoryLimitMb)
        }
    }

    fun toPolicy(configuredMb: Int, allowDownsampling: Boolean): AvifAnimationPolicy {
        return AvifAnimationPolicy(
            memoryBudgetBytes = resolveMemoryLimitMb(configuredMb).toLong() * AVIF_MIB,
            allowDownsampling = allowDownsampling,
        )
    }

    companion object {
        fun from(context: Context): AvifAnimationDeviceProfile {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val totalMem = memInfo.totalMem.takeIf { it > 0L } ?: (4L * AVIF_GIB)
            val heapLimitMb = am?.largeMemoryClass?.takeIf { it > 0 }
                ?: am?.memoryClass?.takeIf { it > 0 }
                ?: 256
            val isLowRam = am?.isLowRamDevice == true
            return AvifAnimationDeviceProfile(
                totalMemoryBytes = totalMem,
                heapLimitBytes = heapLimitMb.toLong() * AVIF_MIB,
                isLowRam = isLowRam,
            )
        }
    }
}
