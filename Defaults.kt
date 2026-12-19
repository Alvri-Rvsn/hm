package com.example.overlaybutton

import android.content.Context
import kotlin.math.min

object Defaults {
    /**
     * Ubah ukuran piksel pada layar referensi (sisi pendek 1080 px, mis. 2400x1080)
     * menjadi dp di perangkat ini, supaya ukuran bawaan kotak deteksi pas di semua HP.
     */
    fun refDp(ctx: Context, refPx: Float): Int {
        val dm = ctx.resources.displayMetrics
        val shortPx = min(dm.widthPixels, dm.heightPixels).toFloat()
        return (refPx * shortPx / 1080f / dm.density).toInt().coerceAtLeast(8)
    }
}
