package voice.core.audiobookshelf.download

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import voice.core.audiobookshelf.ServerDownloads
import voice.core.audiobookshelf.account.PreferencesStore
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.isRemote
import voice.core.data.repo.BookRepository
import voice.core.logging.api.Logger

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
@Inject
public class AudiobookshelfDownloads
internal constructor(
  private val context: Context,
  private val media: AudiobookshelfMedia,
  private val bookRepository: BookRepository,
  private val preferencesStore: PreferencesStore,
  private val notifications: DownloadNotifications,
  sdCard: SdCard,
) : ServerDownloads {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val files = MutableStateFlow<Map<String, FileDownload>>(emptyMap())
  private val refused = MutableStateFlow<Map<String, FileDownload>>(emptyMap())
  private val notMetRequirements = MutableStateFlow(0)
  private val initialized = MutableStateFlow(false)
  private var ticking = false
  private var appVisible = false

  override val storage: SharedFlow<DownloadStorageState> =
    combine(preferencesStore.data, sdCard.present) { preferences, present ->
        DownloadStorageState(
          chosen = preferences.downloadStorage,
          sdCardPresent = present,
          customFolder = preferences.customDownloadFolder,
        )
      }
      .distinctUntilChanged()
      .shareIn(scope, SharingStarted.Eagerly, replay = 1)

  // product: while the SD card is missing its downloads count as not there
  private val present: Flow<Map<String, FileDownload>> =
    combine(files, refused, storage) { files, refused, storage ->
      if (storage.sdCardMissing) refused else files
    }

  internal val downloadManager: DownloadManager by lazy {
    val executor = Executors.newFixedThreadPool(2)
    DownloadManager(
        context,
        DefaultDownloadIndex(media.databaseProvider),
        { request -> media.downloader(request, executor) },
      )
      .apply {
        maxParallelDownloads = 2
        addListener(
          object : DownloadManager.Listener {
            override fun onInitialized(downloadManager: DownloadManager) {
              scope.launch {
                val stored = withContext(Dispatchers.IO) { storedDownloads(downloadManager) }
                // guard: what changed while the index was read is newer
                files.update { stored + it }
                initialized.value = true
                keepTickingWhileDownloading()
              }
            }

            override fun onDownloadChanged(
              downloadManager: DownloadManager,
              download: Download,
              finalException: Exception?,
            ) {
              if (finalException != null) Logger.w(finalException, "A download failed")
              files.update { it + (download.request.id to download.snapshot()) }
              keepTickingWhileDownloading()
            }

            override fun onDownloadRemoved(
              downloadManager: DownloadManager,
              download: Download,
            ) {
              files.update { it - download.request.id }
            }

            override fun onRequirementsStateChanged(
              downloadManager: DownloadManager,
              requirements: Requirements,
              notMetRequirements: Int,
            ) {
              this@AudiobookshelfDownloads.notMetRequirements.value = notMetRequirements
            }
          },
        )
      }
  }

  // ux: null until the stored downloads are read, so a downloaded book never looks streamed
  private val tracked: StateFlow<Map<BookId, BookDownload>?> =
    combine(
        initialized,
        present,
        notMetRequirements,
        bookRepository.flow(),
      ) { initialized, files, notMetRequirements, books ->
        if (!initialized) return@combine null
        val waitingFor =
          when {
            notMetRequirements and Requirements.NETWORK_UNMETERED != 0 -> WaitingFor.Wifi
            notMetRequirements and Requirements.NETWORK != 0 -> WaitingFor.Connection
            else -> null
          }
        books
          .filter { it.id.isRemote }
          .mapNotNull { book ->
            val state =
              bookDownloadState(book.chapters, files, waitingFor) ?: return@mapNotNull null
            book.id to BookDownload(book, state)
          }
          .toMap()
      }
      .stateIn(scope, SharingStarted.Eagerly, null)

  private val known: Flow<Map<BookId, BookDownload>> = tracked.filterNotNull()

  // product: the notification channel comes with the first download, as long as there is none it
  // stays out of the settings
  internal fun start() {
    scope.launch {
      val manager = downloadManager
      manager.requirements = requirements(preferencesStore.data.first().downloadOverMobileData)
      notMetRequirements.value = manager.notMetRequirements
      // guard: downloads to a missing SD card would fail, they wait for the card instead
      storage
        .map { it.sdCardMissing }
        .distinctUntilChanged()
        .collect { missing ->
          manager.setStopReason(
            null,
            if (missing) STOP_REASON_SD_CARD_MISSING else Download.STOP_REASON_NONE,
          )
          val waiting = files.value.values.any { it.state == Download.STATE_STOPPED }
          if (!missing && waiting && appVisible) startService()
        }
    }
    notifyResults()
  }

  internal fun onAppVisible() {
    appVisible = true
    // platform: downloads that were cut off go on, which may only start while Voice is visible
    scope.launch {
      initialized.first { it }
      if (files.value.values.any { it.state.isActive() }) startService()
    }
  }

  internal fun onAppHidden() {
    appVisible = false
  }

  override val states: Flow<Map<BookId, BookDownloadState>> =
    known.map { tracked -> tracked.mapValues { it.value.state } }.distinctUntilChanged()

  override fun chapterStates(bookId: BookId): Flow<Map<ChapterId, ChapterDownloadState>> {
    if (!bookId.isRemote) return flowOf(emptyMap())
    return combine(
        bookRepository.flow(bookId).filterNotNull(),
        initialized,
        present,
      ) { book, initialized, files ->
        if (!initialized) return@combine emptyMap()
        book.chapters.associate { chapter ->
          chapter.id to
            chapterDownloadState(
              chapter = chapter,
              file = files[chapter.id.value]?.takeUnless { it.state == Download.STATE_REMOVING },
            )
        }
      }
      .distinctUntilChanged()
  }

  override val books: Flow<List<BookDownload>> =
    known
      .map { tracked ->
        tracked.values.sortedBy { it.book.name.lowercase() }
      }
      .distinctUntilChanged()

  override val usedBytes: Flow<Long> =
    present
      .map { files ->
        files.values.sumOf { it.bytesDownloaded }
      }
      .distinctUntilChanged()

  override val downloadOverMobileData: Flow<Boolean> =
    preferencesStore.data.map { it.downloadOverMobileData }.distinctUntilChanged()

  override suspend fun setDownloadOverMobileData(enabled: Boolean) {
    preferencesStore.updateData { it.copy(downloadOverMobileData = enabled) }
    withContext(Dispatchers.Main) {
      downloadManager.requirements = requirements(enabled)
    }
  }

  override suspend fun setStorage(storage: DownloadStorage, customFolder: String?): Boolean {
    initialized.first { it }
    val current = preferencesStore.data.first()
    val target = media.folder(storage, customFolder) ?: return false
    val source = media.folder(current.downloadStorage, current.customDownloadFolder)
    val unfinished = files.value.filterValues { it.state != Download.STATE_COMPLETED }
    if (unfinished.isNotEmpty()) {
      withContext(Dispatchers.Main) {
        unfinished.keys.forEach(downloadManager::removeDownload)
      }
      files.first { currentFiles -> unfinished.keys.none { it in currentFiles } }
    }
    if (source == null) {
      if (files.value.isNotEmpty()) {
        withContext(Dispatchers.Main) { downloadManager.removeAllDownloads() }
        files.first { it.isEmpty() }
        notifications.cancelResults()
      }
      preferencesStore.updateData { it.copy(fullDownloadBooks = emptySet()) }
    } else if (source.canonicalFile != target.canonicalFile) {
      if (!media.moveCache(source, target, current.downloadFolderUid)) return false
    }
    preferencesStore.updateData {
      it.copy(
        downloadStorage = storage,
        customDownloadFolder =
          if (storage == DownloadStorage.Custom) customFolder else it.customDownloadFolder,
      )
    }
    val cache = withContext(Dispatchers.IO) { media.cache() } ?: return false
    preferencesStore.updateData { it.copy(downloadFolderUid = cache.uid) }
    return true
  }

  override suspend fun shouldAskForNotifications(): Boolean =
    !preferencesStore.data.first().askedForNotifications

  override suspend fun onAskedForNotifications() {
    preferencesStore.updateData { it.copy(askedForNotifications = true) }
  }

  override suspend fun download(bookId: BookId) {
    if (!bookId.isRemote) return
    if (storage.first().sdCardMissing) {
      val book = bookRepository.get(bookId) ?: return
      refused.update { refused ->
        refused +
          book.chapters.associate { it.id.value to FileDownload(bookId, Download.STATE_FAILED, 0) }
      }
      return
    }
    refused.value = emptyMap()
    setFullDownload(bookId, full = true)
    if (addMissingFiles(bookId)) startService()
  }

  override suspend fun downloadChapter(bookId: BookId, chapterId: ChapterId) {
    if (!bookId.isRemote) return
    if (storage.first().sdCardMissing) {
      refused.update { refused ->
        refused + (chapterId.value to FileDownload(bookId, Download.STATE_FAILED, 0))
      }
      return
    }
    refused.update { it - chapterId.value }
    val book = bookRepository.get(bookId) ?: return
    val chapter = book.chapters.firstOrNull { it.id == chapterId } ?: return
    val added =
      withContext(Dispatchers.Main) {
        addChapterRequest(bookId, chapter)
      }
    if (added) {
      notifications.cancelResult(bookId)
      startService()
    }
  }

  override suspend fun remove(bookId: BookId) {
    remove(setOf(bookId))
  }

  private suspend fun remove(bookIds: Set<BookId>) {
    refused.update { refused -> refused.filterValues { it.bookId !in bookIds } }
    withContext(Dispatchers.Main) {
      files.value
        .filterValues { it.bookId in bookIds }
        .keys
        .forEach { downloadManager.removeDownload(it) }
    }
    bookIds.forEach(notifications::cancelResult)
    val removed = bookIds.mapTo(mutableSetOf()) { it.value }
    preferencesStore.updateData { it.copy(fullDownloadBooks = it.fullDownloadBooks - removed) }
  }

  override suspend fun removeChapter(bookId: BookId, chapterId: ChapterId) {
    refused.update { it - chapterId.value }
    withContext(Dispatchers.Main) {
      downloadManager.removeDownload(chapterId.value)
    }
    notifications.cancelResult(bookId)
    setFullDownload(bookId, full = false)
  }

  override suspend fun removeAll() {
    refused.value = emptyMap()
    withContext(Dispatchers.Main) {
      downloadManager.removeAllDownloads()
    }
    notifications.cancelResults()
    preferencesStore.updateData { it.copy(fullDownloadBooks = emptySet()) }
  }

  internal suspend fun reconcile() {
    // guard: the files on a missing SD card can't be removed or added to
    if (storage.first().sdCardMissing) return
    val books = bookRepository.all().filter { it.id.isRemote }
    val current = books.flatMap { book -> book.chapters.map { it.id.value } }.toSet()
    val present = files.value
    withContext(Dispatchers.Main) {
      (present.keys - current).forEach { downloadManager.removeDownload(it) }
    }
    // guard: only a book that was fully downloaded gets the files the server replaced; a single
    // chapter stays a single chapter
    val fullDownloadBooks = preferencesStore.data.first().fullDownloadBooks
    val added =
      books
        .filter { book ->
          book.id.value in fullDownloadBooks && book.chapters.any { present[it.id.value] == null }
        }
        .map { addMissingFiles(it.id) }
    if (added.any { it } && appVisible) startService()
  }

  internal fun onNotificationAction(
    intent: Intent,
    onDone: () -> Unit,
  ) {
    scope.launch {
      try {
        val bookIds = intent.bookIds()
        when (intent.action) {
          DownloadActionReceiver.ACTION_STOP -> remove(bookIds)
          DownloadActionReceiver.ACTION_RETRY -> bookIds.forEach { download(it) }
        }
      } finally {
        onDone()
      }
    }
  }

  internal fun foregroundNotification(current: List<Download>): Notification {
    val bookIds = current.filter { it.state.isActive() }.mapNotNull { it.bookId() }.toSet()
    return notifications.progress(activeDownloads(bookIds))
  }

  internal fun hasActiveDownloads(): Boolean =
    downloadManager.currentDownloads.any { it.state.isActive() }

  internal val foregroundNotificationChanges: Flow<Unit> =
    known
      .map { tracked -> activeDownloads(tracked.keys).map { it.book.name to it.state } }
      .distinctUntilChanged()
      .map {}

  private fun activeDownloads(bookIds: Set<BookId>): List<ActiveDownload> {
    val tracked = tracked.value.orEmpty()
    return bookIds.mapNotNull { bookId ->
      val download = tracked[bookId] ?: return@mapNotNull null
      val state = download.state as? BookDownloadState.Downloading ?: return@mapNotNull null
      ActiveDownload(download.book, state)
    }
  }

  private suspend fun addMissingFiles(bookId: BookId): Boolean {
    if (!bookId.isRemote) return false
    val book = bookRepository.get(bookId) ?: return false
    return withContext(Dispatchers.Main) {
      val present = files.value
      val missing = book.chapters.filter { present[it.id.value]?.state != Download.STATE_COMPLETED }
      val added = missing.map { chapter -> addChapterRequest(bookId, chapter) }.any { it }
      notifications.cancelResult(bookId)
      added
    }
  }

  private fun addChapterRequest(bookId: BookId, chapter: Chapter): Boolean {
    if (files.value[chapter.id.value]?.state == Download.STATE_COMPLETED) return false
    val request =
      DownloadRequest.Builder(chapter.id.value, chapter.id.value.toUri())
        .setData(bookId.value.encodeToByteArray())
        .build()
    downloadManager.addDownload(request)
    return true
  }

  private suspend fun setFullDownload(bookId: BookId, full: Boolean) {
    preferencesStore.updateData { preferences ->
      val books =
        if (full) {
          preferences.fullDownloadBooks + bookId.value
        } else {
          preferences.fullDownloadBooks - bookId.value
        }
      preferences.copy(fullDownloadBooks = books)
    }
  }

  private fun startService() {
    try {
      DownloadService.startForeground(context, AudiobookshelfDownloadService::class.java)
    } catch (e: IllegalStateException) {
      // platform: in the background Android doesn't allow it, the downloads go on once Voice is
      // visible
      Logger.w(e, "Could not start the downloads")
    }
  }

  // product: tells about books that finished while the listener was elsewhere, Voice itself shows
  // it on the cover
  private fun notifyResults() {
    scope.launch {
      var previous: Map<BookId, BookDownload>? = null
      known.collect { current ->
        val before = previous
        previous = current
        if (before == null) return@collect
        current.forEach { (bookId, download) ->
          val wasDownloading = before[bookId]?.state is BookDownloadState.Downloading
          when (download.state) {
            is BookDownloadState.Downloaded ->
              if (wasDownloading && !appVisible) notifications.downloaded(download.book)
            BookDownloadState.Failed ->
              if (wasDownloading && !appVisible) notifications.failed(download.book)
            is BookDownloadState.Downloading,
            is BookDownloadState.PartiallyDownloaded,
            BookDownloadState.NotDownloaded -> Unit
          }
        }
      }
    }
  }

  private fun storedDownloads(manager: DownloadManager): Map<String, FileDownload> = buildMap {
    manager.downloadIndex.getDownloads().use { cursor ->
      while (cursor.moveToNext()) {
        put(cursor.download.request.id, cursor.download.snapshot())
      }
    }
  }

  private fun keepTickingWhileDownloading() {
    if (ticking || files.value.values.none { it.state == Download.STATE_DOWNLOADING }) return
    ticking = true
    scope.launch {
      while (files.value.values.any { it.state == Download.STATE_DOWNLOADING }) {
        delay(1.seconds)
        val current = downloadManager.currentDownloads.associate { it.request.id to it.snapshot() }
        files.value += current
      }
      ticking = false
    }
  }
}

private const val STOP_REASON_SD_CARD_MISSING = 1

private fun Download.bookId(): BookId? =
  request.data.takeIf { it.isNotEmpty() }?.decodeToString()?.let(::BookId)

// platform: the progress of a running download changes in place, a snapshot can tell it apart from
// before
private fun Download.snapshot(): FileDownload =
  FileDownload(
    bookId = bookId(),
    state = state,
    bytesDownloaded = bytesDownloaded,
  )

private fun requirements(overMobileData: Boolean): Requirements {
  return Requirements(if (overMobileData) Requirements.NETWORK else Requirements.NETWORK_UNMETERED)
}
