package voice.core.audiobookshelf.download

import android.content.Context
import android.os.Looper
import androidx.core.net.toUri
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadProgress
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import voice.core.audiobookshelf.AudiobookshelfIds
import voice.core.audiobookshelf.MemoryBookRepository
import voice.core.audiobookshelf.MemoryDataStore
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.Preferences
import voice.core.audiobookshelf.account.PreferencesStore
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.Chapter
import voice.core.data.ChapterId

@RunWith(AndroidJUnit4::class)
class ChapterDownloadsTest {

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val server = MockWebServer()
  private val phoneFolder = java.io.File(context.noBackupFilesDir, "audiobookshelf/downloads")
  private val cardPresent = MutableStateFlow(true)
  private val sdCard =
    mockk<SdCard> {
      every { folder() } returns null
      every { present } returns cardPresent
    }
  private val preferences = MemoryDataStore(Preferences())
  private val first = chapter(1, "ino1")
  private val second = chapter(2, "ino2")
  private val book =
    mockk<Book> {
      every { id } returns AudiobookshelfIds.bookId("item9")
      every { name } returns "Book"
      every { chapters } returns listOf(first, second)
    }
  private lateinit var media: AudiobookshelfMedia
  private lateinit var downloads: AudiobookshelfDownloads

  @Before
  fun setUp() {
    server.start()
    val accountStore =
      AccountStore(
        MemoryDataStore<Account?>(
          Account(
            serverUrl = server.url("/").toString(),
            userId = "user",
            username = "paul",
            accessToken = "access",
            refreshToken = "refresh",
            libraryIds = listOf("library"),
            serverVersion = "2.37.1",
          ),
        ),
      )
    val preferencesStore = PreferencesStore(preferences)
    media =
      AudiobookshelfMedia(
        context = context,
        http = AudiobookshelfHttp(accountStore, OkHttpClient()),
        accountStore = accountStore,
        preferencesStore = preferencesStore,
        sdCard = sdCard,
      )
    downloads =
      AudiobookshelfDownloads(
        context = context,
        media = media,
        bookRepository = MemoryBookRepository(book),
        preferencesStore = preferencesStore,
        notifications = mockk(relaxed = true),
        sdCard = sdCard,
      )
  }

  @After
  fun tearDown() {
    server.close()
    phoneFolder.deleteRecursively()
  }

  @Test
  fun `downloading one chapter adds only that file`() {
    start()
    downloads.downloadManager.pauseDownloads()
    await { downloads.downloadChapter(book.id, first.id) }

    eventually {
      downloads.downloadManager.currentDownloads.map { it.request.id } == listOf(first.id.value)
    }

    val states = await { downloads.chapterStates(book.id).first() }
    assertIs<ChapterDownloadState.Downloading>(states[first.id])
    assertEquals(ChapterDownloadState.NotDownloaded, states[second.id])
  }

  @Test
  fun `a downloaded chapter makes the book partially downloaded`() {
    downloaded(book, first)
    start()

    val states = await {
      downloads.chapterStates(book.id).first { it[first.id] == ChapterDownloadState.Downloaded }
    }

    assertEquals(ChapterDownloadState.NotDownloaded, states[second.id])
    assertEquals(
      BookDownloadState.PartiallyDownloaded(
        bytes = AUDIO.size.toLong(),
        downloadedChapters = 1,
        totalChapters = 2,
      ),
      await { downloads.states.first { book.id in it } }[book.id],
    )
  }

  @Test
  fun `downloading the whole book adds only the missing files`() {
    downloaded(book, first)
    start()
    val _ = await { downloads.states.first { book.id in it } }
    downloads.downloadManager.pauseDownloads()
    await { downloads.download(book.id) }

    eventually {
      downloads.downloadManager.currentDownloads.map { it.request.id } == listOf(second.id.value)
    }
    assertTrue(await { preferences.data.first() }.fullDownloadBooks.contains(book.id.value))
  }

  @Test
  fun `removing a downloaded chapter keeps the other file`() {
    downloaded(book, first)
    downloaded(book, second)
    start()
    val _ = await { downloads.states.first { it[book.id] is BookDownloadState.Downloaded } }

    await { downloads.removeChapter(book.id, first.id) }

    assertIs<BookDownloadState.PartiallyDownloaded>(
      await { downloads.states.first { book.id in it } }[book.id],
    )
    assertFalse(await { preferences.data.first() }.fullDownloadBooks.contains(book.id.value))
    server.close()
    assertFailsWith<IOException> { play(first) }
    assertContentEquals(AUDIO, play(second))
  }

  @Test
  fun `reconcile does not download the rest of a partially downloaded book`() {
    downloaded(book, first)
    start()
    val _ = await { downloads.states.first { book.id in it } }
    downloads.downloadManager.pauseDownloads()

    await { downloads.reconcile() }

    assertTrue(downloads.downloadManager.currentDownloads.isEmpty())
    assertEquals(
      ChapterDownloadState.NotDownloaded,
      await { downloads.chapterStates(book.id).first() }[second.id],
    )
  }

  @Test
  fun `reconcile fills in the missing files of a fully downloaded book`() {
    downloaded(book, first)
    val _ = await { preferences.updateData { it.copy(fullDownloadBooks = setOf(book.id.value)) } }
    start()
    val _ = await { downloads.states.first { book.id in it } }
    downloads.downloadManager.pauseDownloads()

    await { downloads.reconcile() }

    eventually {
      downloads.downloadManager.currentDownloads.map { it.request.id } == listOf(second.id.value)
    }
  }

  private fun downloaded(
    book: Book,
    chapter: Chapter,
  ) {
    server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(AUDIO)).build())
    media.downloader(request(book, chapter), Executors.newSingleThreadExecutor()).download(null)
    index(book, chapter, Download.STATE_COMPLETED)
  }

  private fun request(
    book: Book,
    chapter: Chapter,
  ): DownloadRequest =
    DownloadRequest.Builder(chapter.id.value, chapter.id.value.toUri())
      .setData(book.id.value.encodeToByteArray())
      .build()

  private fun index(
    book: Book,
    chapter: Chapter,
    state: Int,
  ) {
    val progress =
      DownloadProgress().apply {
        bytesDownloaded = AUDIO.size.toLong()
        percentDownloaded = 1F
      }
    DefaultDownloadIndex(media.databaseProvider)
      .putDownload(
        Download(request(book, chapter), state, 0, 0, AUDIO.size.toLong(), 0, 0, progress),
      )
  }

  private fun play(chapter: Chapter): ByteArray {
    val dataSource = media.playbackDataSourceFactory.createDataSource()
    try {
      dataSource.open(DataSpec(chapter.id.value.toUri()))
      val buffer = ByteArray(AUDIO.size)
      var read = 0
      while (read < buffer.size) {
        val count = dataSource.read(buffer, read, buffer.size - read)
        if (count < 0) break
        read += count
      }
      return buffer.copyOf(read)
    } finally {
      dataSource.close()
    }
  }

  private fun start() {
    await { downloads.start() }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private fun <T> await(block: suspend () -> T): T {
    shadowOf(Looper.getMainLooper()).idle()
    val result = CoroutineScope(Dispatchers.Main.immediate).async { block() }
    val deadline = System.currentTimeMillis() + 10_000
    while (!result.isCompleted) {
      shadowOf(Looper.getMainLooper()).idle()
      Thread.sleep(5)
      check(System.currentTimeMillis() < deadline)
    }
    return result.getCompleted()
  }

  private fun eventually(condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 10_000
    while (!condition()) {
      shadowOf(Looper.getMainLooper()).idle()
      Thread.sleep(5)
      check(System.currentTimeMillis() < deadline)
    }
  }

  private fun chapter(
    trackIndex: Int,
    ino: String,
  ): Chapter =
    Chapter(
      id =
        ChapterId(AudiobookshelfIds.chapterId("item9", trackIndex = trackIndex, ino = ino).value),
      name = null,
      duration = 60_000,
      fileLastModified = Instant.fromEpochMilliseconds(0),
      fileSize = AUDIO.size.toLong(),
      markData = emptyList(),
    )

  private companion object {
    val AUDIO = ByteArray(4096) { it.toByte() }
  }
}
