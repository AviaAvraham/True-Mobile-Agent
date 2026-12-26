// Kotlin - platform/ActivityResultLaunchers.kt - MainActivity-registered result launchers
package com.mobileagent.platform

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File

/**
 * Owns the ActivityResultLaunchers registered by MainActivity (must be created
 * before the activity reaches STARTED) and forwards answers to ActivityGateway.
 */
class ActivityResultLaunchers(
    private val activity: ComponentActivity,
    private val gateway: ActivityGateway,
) : ActivityLaunchers {

    private var pendingPermissionCode: Int? = null
    private var pendingCameraUri: Uri? = null

    private val pickLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            gateway.onPickResult(uri)
        }

    private val takePictureLauncher: ActivityResultLauncher<Uri> =
        activity.registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            val uri = pendingCameraUri
            pendingCameraUri = null
            gateway.onPickImageResult(if (ok) uri else null)
        }

    private val pickImageLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            gateway.onPickImageResult(uri)
        }

    private val permissionLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val code = pendingPermissionCode
            pendingPermissionCode = null
            if (code != null) gateway.onPermissionResult(code, grants)
        }

    override fun launchPickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            pickLauncher.launch(intent)
        } catch (_: Throwable) {
            gateway.onPickResult(null)
        }
    }

    override fun launchPickImage(source: String) {
        if (source == "camera") {
            try {
                val dir = File(activity.cacheDir, "camera").apply { mkdirs() }
                val target = File(dir, "photo-${System.currentTimeMillis()}.jpg")
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", target)
                pendingCameraUri = uri
                takePictureLauncher.launch(uri)
            } catch (_: Throwable) {
                pendingCameraUri = null
                gateway.onPickImageResult(null)
            }
        } else {
            try {
                pickImageLauncher.launch("image/*")
            } catch (_: Throwable) {
                gateway.onPickImageResult(null)
            }
        }
    }

    override fun launchPermissions(permissions: Array<String>, requestCode: Int) {
        pendingPermissionCode = requestCode
        try {
            permissionLauncher.launch(permissions)
        } catch (_: Throwable) {
            pendingPermissionCode = null
            gateway.onPermissionResult(requestCode, emptyMap())
        }
    }
}
