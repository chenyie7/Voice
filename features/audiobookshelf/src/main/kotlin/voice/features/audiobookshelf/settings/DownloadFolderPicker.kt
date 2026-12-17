package voice.features.audiobookshelf.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import voice.core.strings.R as StringsR

@Composable
internal fun rememberCustomDownloadFolderPicker(onPicked: (String) -> Unit): () -> Unit {
  val context = LocalContext.current
  val folderPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      val folder = uri?.let { treeUriToFolder(context, it) }
      if (folder != null) {
        onPicked(folder.absolutePath)
      } else if (uri != null) {
        Toast.makeText(
            context,
            context.getString(StringsR.string.audiobookshelf_settings_storage_failed),
            Toast.LENGTH_SHORT,
          )
          .show()
      }
    }
  val permissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
      if (hasAllFilesAccess()) {
        folderPicker.launch(null)
      } else {
        Toast.makeText(
            context,
            context.getString(StringsR.string.audiobookshelf_settings_storage_permission_denied),
            Toast.LENGTH_SHORT,
          )
          .show()
      }
    }
  return {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      if (hasAllFilesAccess()) {
        folderPicker.launch(null)
      } else {
        openAllFilesAccessSettings(context) { intent -> permissionLauncher.launch(intent) }
      }
    }
  }
}

private fun hasAllFilesAccess(): Boolean =
  Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

private fun openAllFilesAccessSettings(
  context: Context,
  launch: (Intent) -> Unit,
) {
  val appSettings =
    Intent(
      Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
      Uri.parse("package:${context.packageName}"),
    )
  try {
    launch(appSettings)
  } catch (_: ActivityNotFoundException) {
    try {
      launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    } catch (_: ActivityNotFoundException) {}
  }
}
