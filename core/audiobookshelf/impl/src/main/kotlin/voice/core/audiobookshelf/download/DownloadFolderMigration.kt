package voice.core.audiobookshelf.download

import java.io.File
import java.io.IOException

internal object DownloadFolderMigration {

  fun uidOf(folder: File): Long? {
    val uidFile =
      folder.listFiles()?.firstOrNull { file -> file.isFile && file.name.endsWith(UID_SUFFIX) }
        ?: return null
    return uidFile.name.substringBefore('.').toLongOrNull(16)
  }

  // guard: SimpleCache deletes files it can't match to its index, so only an empty folder or a
  // copy of the same cache may receive the contents
  fun move(from: File, to: File, expectedUid: Long?) {
    val fromCanonical = from.canonicalFile
    val toCanonical = to.canonicalFile
    if (fromCanonical == toCanonical) return
    if (toCanonical.path.startsWith(fromCanonical.path + File.separator)) {
      throw IOException("The target folder is inside the source folder")
    }
    val sourceChildren = from.listFiles().orEmpty()
    val targetChildren: List<File> =
      if (to.exists()) to.listFiles().orEmpty().toList() else emptyList()
    if (targetChildren.isNotEmpty()) {
      val sourceUid = uidOf(from)
      val targetUid = uidOf(to)
      val compatible =
        when {
          sourceUid != null -> sourceUid == targetUid
          expectedUid != null -> expectedUid == targetUid
          else -> false
        }
      if (!compatible) throw IOException("The target folder has other files")
    }
    if (!to.exists() && !to.mkdirs()) throw IOException("Could not create the target folder")
    if (!to.isDirectory) throw IOException("The target is not a folder")
    sourceChildren.forEach { child ->
      val destination = File(to, child.name)
      if (destination.exists()) {
        if (child.isFile && destination.isFile && child.length() == destination.length()) {
          if (!child.delete()) throw IOException("Could not remove the old file")
        } else {
          if (!destination.deleteRecursively()) throw IOException("Could not replace the old file")
          moveEntry(child, destination)
        }
      } else {
        moveEntry(child, destination)
      }
    }
    if (from.isDirectory && from.listFiles().isNullOrEmpty()) from.delete()
  }

  private fun moveEntry(
    source: File,
    destination: File,
  ) {
    if (source.renameTo(destination)) return
    if (source.isDirectory) {
      if (!source.copyRecursively(destination, overwrite = true)) {
        throw IOException("Could not copy a folder")
      }
      if (!source.deleteRecursively()) throw IOException("Could not remove the old folder")
    } else {
      source.copyTo(destination, overwrite = true)
      if (!source.delete()) throw IOException("Could not remove the old file")
    }
  }

  private const val UID_SUFFIX = ".uid"
}
