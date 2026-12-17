package voice.features.audiobookshelf.settings

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.io.File

@Suppress("DEPRECATION")
internal fun treeUriToFolder(
  context: Context,
  uri: Uri,
): File? {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
  val documentId =
    try {
      DocumentsContract.getTreeDocumentId(uri)
    } catch (_: IllegalArgumentException) {
      return null
    }
  val separator = documentId.indexOf(':')
  if (separator < 0) return null
  val volumeId = documentId.substring(0, separator)
  val relativePath = documentId.substring(separator + 1)
  val root =
    if (volumeId.equals("primary", ignoreCase = true)) {
      Environment.getExternalStorageDirectory()
    } else {
      val storageManager = context.getSystemService(StorageManager::class.java) ?: return null
      storageManager.storageVolumes
        .firstOrNull { it.uuid?.equals(volumeId, ignoreCase = true) == true }
        ?.directory ?: return null
    } ?: return null
  val folder = if (relativePath.isEmpty()) root else File(root, relativePath)
  return folder.takeIf { it.isDirectory }
}
