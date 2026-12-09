package com.ilham.floatingbrowser

import android.content.Context

/** Mencari logo asli milik project. Tidak ada logo pengganti: bila tidak ada, mengembalikan 0. */
object Branding {
    private val NAMES = arrayOf("logo", "ilham_logo")

    fun logoRes(context: Context): Int {
        for (name in NAMES) {
            val id = context.resources.getIdentifier(name, "drawable", context.packageName)
            if (id != 0) return id
        }
        return 0
    }
}
