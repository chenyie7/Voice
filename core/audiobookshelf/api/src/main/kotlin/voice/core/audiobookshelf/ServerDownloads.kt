package voice.core.audiobookshelf

import kotlinx.coroutines.flow.Flow
import voice.core.audiobookshelf.download.BookDownload
import voice.core.audiobookshelf.download.BookDownloadState
import voice.core.audiobookshelf.download.ChapterDownloadState
import voice.core.audiobookshelf.download.DownloadStorage
import voice.core.audiobookshelf.download.DownloadStorageState
import voice.core.data.BookId
import voice.core.data.ChapterId

interface ServerDownloads {

  val states: Flow<Map<BookId, BookDownloadState>>

  fun chapterStates(bookId: BookId): Flow<Map<ChapterId, ChapterDownloadState>>

  val books: Flow<List<BookDownload>>

  val usedBytes: Flow<Long>

  val downloadOverMobileData: Flow<Boolean>

  suspend fun setDownloadOverMobileData(enabled: Boolean)

  val storage: Flow<DownloadStorageState>

  suspend fun setStorage(storage: DownloadStorage, customFolder: String? = null): Boolean

  suspend fun download(bookId: BookId)

  suspend fun downloadChapter(bookId: BookId, chapterId: ChapterId)

  suspend fun remove(bookId: BookId)

  suspend fun removeChapter(bookId: BookId, chapterId: ChapterId)

  suspend fun removeAll()

  suspend fun shouldAskForNotifications(): Boolean

  suspend fun onAskedForNotifications()
}
