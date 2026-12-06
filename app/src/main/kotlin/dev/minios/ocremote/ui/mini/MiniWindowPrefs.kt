package dev.minios.ocremote.ui.mini

import android.content.Context

/** Small preferences that only affect the mini-window implementation. */
internal object MiniWindowPrefs {
    private const val PREFS = "mini_window_prefs"
    private const val KEY_AUTO_RESTORE_OVERLAY = "auto_restore_overlay"

    fun autoRestoreOverlay(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_RESTORE_OVERLAY, true)

    fun setAutoRestoreOverlay(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_RESTORE_OVERLAY, enabled)
            .apply()
    }
}
