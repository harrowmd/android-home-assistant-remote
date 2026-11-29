package com.manytwo.haremote

import android.view.View
import android.view.WindowInsets

/**
 * Android 15+ draws apps edge to edge (behind the status and navigation bars). Keep [v]'s
 * content clear of the bars and of the on-screen keyboard, on top of its own padding.
 */
fun keepClearOfBars(v: View) {
    val l = v.paddingLeft; val t = v.paddingTop; val r = v.paddingRight; val b = v.paddingBottom
    v.setOnApplyWindowInsetsListener { view, insets ->
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(l + bars.left, t + bars.top, r + bars.right, b + maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        } else {
            // Android 10 is not edge to edge: the system already keeps us clear.
            insets
        }
    }
    v.requestApplyInsets()
}
