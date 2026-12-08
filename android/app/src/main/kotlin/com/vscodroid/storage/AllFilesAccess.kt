package com.vscodroid.storage

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Android's "All files access" for this app: whether the person has given it,
 * and the way to ask.
 *
 * Without it a path on shared storage shows the folders and none of the files
 * another app saved, so a folder there is opened through the system picker and
 * worked on as a copy. With it the folder opens in place, by its path, and the
 * editor server and the terminal read and write the files themselves.
 *
 * From Android 11 it is the special access `MANAGE_EXTERNAL_STORAGE`, which only
 * a switch in the system settings gives. Android 10 has no such access: there
 * the app asks for the storage permission and declares
 * `requestLegacyExternalStorage`, which that release honours, and the two
 * together open shared storage by path.
 */
internal object AllFilesAccess {

    const val REQUEST_STORAGE_PERMISSION = 7707

    /**
     * Whether shared storage is open to this app by path, on a release [sdkInt].
     * [manager] answers for Android 11 and later, [legacy] for Android 10.
     */
    fun granted(sdkInt: Int, manager: () -> Boolean, legacy: () -> Boolean): Boolean =
        if (sdkInt >= Build.VERSION_CODES.R) manager() else legacy()

    fun isGranted(context: Context): Boolean = granted(
        Build.VERSION.SDK_INT,
        manager = { isManager() },
        // Both halves: the permission without the legacy view shows only what this app saved.
        legacy = {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED && Environment.isExternalStorageLegacy()
        },
    )

    /**
     * The top of shared storage for this user when [isGranted], as the system
     * spells it (`/storage/emulated/0` for the first user), and an empty string
     * when not.
     */
    fun rootIfGranted(context: Context): String =
        if (isGranted(context)) sharedStorageRoot() else ""

    // The platform's own name for the directory; the scoped replacements are
    // this app's folders inside it, which is not what is asked for here.
    @Suppress("DEPRECATION")
    private fun sharedStorageRoot(): String = Environment.getExternalStorageDirectory().absolutePath

    private fun isManager(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /**
     * Shows Android's own surface for giving the access: this app's switch in the
     * settings, or on Android 10 the permission question. Changes nothing itself.
     */
    fun request(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ActivityCompat.requestPermissions(
                activity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_STORAGE_PERMISSION,
            )
            return
        }
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.fromParts("package", activity.packageName, null),
                )
            )
        } catch (_: ActivityNotFoundException) {
            // A device without the per-app screen still has the list of all apps.
            activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}
