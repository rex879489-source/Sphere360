package com.pano360.viewer

import android.content.Context
import android.view.ViewGroup

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
