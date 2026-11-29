package dev.minios.ocremote.ui.mini

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import dev.minios.ocremote.R

/**
 * Opens the system "Display over other apps" page for this package. The
 * permission is optional: without it the mini window falls back to PiP.
 */
fun openOverlayPermissionSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
        .onFailure {
            Toast.makeText(
                context,
                context.getString(R.string.mini_overlay_permission_failed),
                Toast.LENGTH_LONG,
            ).show()
        }
}
