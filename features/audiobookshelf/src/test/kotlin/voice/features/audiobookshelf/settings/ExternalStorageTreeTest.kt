package voice.features.audiobookshelf.settings

import android.content.Context
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalStorageTreeTest {

  private val context = ApplicationProvider.getApplicationContext<Context>()

  @Test
  fun `a primary tree uri maps to its folder`() {
    val root = Environment.getExternalStorageDirectory()
    val folder = File(root, "Download/Voice")
    try {
      assert(folder.mkdirs() || folder.isDirectory)
      val uri =
        DocumentsContract.buildTreeDocumentUri(
          "com.android.externalstorage.documents",
          "primary:Download/Voice",
        )

      assertEquals(folder.canonicalFile, treeUriToFolder(context, uri)?.canonicalFile)
    } finally {
      folder.deleteRecursively()
      generateSequence(folder.parentFile) { it.parentFile }
        .takeWhile { it != root.parentFile }
        .firstOrNull { it.listFiles().isNullOrEmpty() && it != root }
        ?.delete()
    }
  }

  @Test
  fun `an unknown volume maps to nothing`() {
    val uri =
      DocumentsContract.buildTreeDocumentUri(
        "com.android.externalstorage.documents",
        "missing:Download/Voice",
      )

    assertNull(treeUriToFolder(context, uri))
  }
}
