package voice.core.audiobookshelf.download

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.core.net.toUri
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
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

@RunWith(AndroidJUnit4::class)
class SdCardDownloadsTest {

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val server = MockWebServer()
  private val cardFolder = File(createTempDirectory().toFile(), "audiobookshelf/downloads")
  private val customFolder = File(createTempDirectory().toFile(), "Voice downloads")
  private val phoneFolder = File(context.noBackupFilesDir, "audiobookshelf/downloads")
  private val cardPresent = MutableStateFlow(true)
  private val sdCard =
    mockk<SdCard> {
      every { folder() } answers { cardFolder.takeIf { cardPresent.value } }
      every { present } returns cardPresent
    }
  private val preferences = MemoryDataStore(Preferences())
  private val books = List(3) { book(it) }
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
        bookRepository = MemoryBookRepository(*books.toTypedArray()),
        preferencesStore = preferencesStore,
        notifications = mockk(relaxed = true),
        sdCard = sdCard,
      )
  }

  @After
  fun tearDown() {
    server.close()
    cardFolder.parentFile!!.parentFile!!.deleteRecursively()
    customFolder.parentFile!!.deleteRecursively()
    phoneFolder.deleteRecursively()
  }

  @Test
  fun `with the SD card chosen a downloaded book lies on the SD card`() {
    chooseSdCard()

    downloaded(books[0])

    assertTrue(cardFolder.walk().any { it.name.endsWith(".exo") })
    assertFalse(phoneFolder.walk().any { it.name.endsWith(".exo") })
  }

  @Test
  fun `downloads on the SD card play offline`() {
    chooseSdCard()
    downloaded(books[0])
    server.close()

    assertContentEquals(AUDIO, play(books[0]))
  }

  @Test
  fun `with the SD card chosen and pulled a downloaded book offline is not available offline`() {
    chooseSdCard()
    downloaded(books[0])
    server.close()
    cardPresent.value = false
    start()

    assertNull(await { downloads.states.first() }[books[0].id])
    assertFailsWith<IOException> { play(books[0]) }
  }

  @Test
  fun `with the SD card chosen and pulled a new download fails`() {
    chooseSdCard()
    cardPresent.value = false
    start()

    await { downloads.download(books[0].id) }

    assertEquals(
      BookDownloadState.Failed,
      await { downloads.states.first { it.isNotEmpty() } }[books[0].id],
    )
    assertTrue(downloads.downloadManager.currentDownloads.isEmpty())
  }

  @Test
  fun `a download to the SD card waits while the card is missing and goes on when it is back`() {
    chooseSdCard()
    index(books[0], Download.STATE_QUEUED)
    cardPresent.value = false
    start()
    downloads.downloadManager.resumeDownloads()
    eventually {
      downloads.downloadManager.currentDownloads.firstOrNull()?.state == Download.STATE_STOPPED
    }

    server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(AUDIO)).build())
    cardPresent.value = true

    eventually {
      downloads.downloadManager.currentDownloads.single().state != Download.STATE_STOPPED
    }
  }

  @Test
  fun `a stopped download to the SD card goes on when the card comes back while Voice is open`() {
    chooseSdCard()
    index(books[0], Download.STATE_QUEUED)
    cardPresent.value = false
    start()
    eventually {
      downloads.downloadManager.currentDownloads.firstOrNull()?.state == Download.STATE_STOPPED
    }
    shadowOf(Looper.getMainLooper()).idle()
    downloads.onAppVisible()
    shadowOf(Looper.getMainLooper()).idle()
    val application = shadowOf(context as Application)
    application.clearStartedServices()

    cardPresent.value = true

    eventually {
      application.nextStartedService?.component?.className ==
        AudiobookshelfDownloadService::class.java.name
    }
  }

  @Test
  fun `a pulled and reinserted SD card plays its downloads offline`() {
    chooseSdCard()
    downloaded(books[0])
    server.close()
    start()
    cardPresent.value = false
    assertFailsWith<IOException> { play(books[0]) }

    cardPresent.value = true

    assertContentEquals(AUDIO, play(books[0]))
    assertIs<BookDownloadState.Downloaded>(
      await { downloads.states.first { books[0].id in it } }[books[0].id],
    )
  }

  @Test
  fun `switching to the SD card moves the 3 downloaded books and they play offline`() {
    books.forEach { downloaded(it) }
    start()
    assertEquals(3, await { downloads.states.first { it.size == 3 } }.size)

    val switched = await { downloads.setStorage(DownloadStorage.SdCard) }

    assertTrue(switched)
    assertEquals(3, await { downloads.states.first() }.size)
    assertEquals(DownloadStorage.SdCard, preferences.value().downloadStorage)
    assertTrue(cardFolder.walk().any { it.name.endsWith(".exo") })
    assertFalse(phoneFolder.walk().any { it.name.endsWith(".exo") })
    server.close()
    books.forEach { assertContentEquals(AUDIO, play(it)) }
  }

  @Test
  fun `switching to a custom folder moves the downloads and they play offline`() {
    downloaded(books[0])
    start()
    assertEquals(1, await { downloads.states.first { it.isNotEmpty() } }.size)

    val switched = await { downloads.setStorage(DownloadStorage.Custom, customFolder.absolutePath) }

    assertTrue(switched)
    assertEquals(DownloadStorage.Custom, preferences.value().downloadStorage)
    assertEquals(customFolder.absolutePath, preferences.value().customDownloadFolder)
    assertTrue(customFolder.walk().any { it.name.endsWith(".exo") })
    assertFalse(phoneFolder.walk().any { it.name.endsWith(".exo") })
    assertIs<BookDownloadState.Downloaded>(
      await { downloads.states.first { books[0].id in it } }[books[0].id],
    )
    server.close()
    assertContentEquals(AUDIO, play(books[0]))
  }

  @Test
  fun `switching back from a custom folder moves the downloads to the phone`() {
    downloaded(books[0])
    start()
    assertTrue(await { downloads.setStorage(DownloadStorage.Custom, customFolder.absolutePath) })

    val switched = await { downloads.setStorage(DownloadStorage.Phone) }

    assertTrue(switched)
    assertEquals(DownloadStorage.Phone, preferences.value().downloadStorage)
    assertTrue(phoneFolder.walk().any { it.name.endsWith(".exo") })
    assertFalse(customFolder.walk().any { it.name.endsWith(".exo") })
    server.close()
    assertContentEquals(AUDIO, play(books[0]))
  }

  @Test
  fun `a folder with a copied cache is recognized as the downloads`() {
    downloaded(books[0])
    start()
    assertEquals(1, await { downloads.states.first { it.isNotEmpty() } }.size)
    media.releaseCaches()
    phoneFolder.copyRecursively(customFolder, overwrite = true)
    phoneFolder.deleteRecursively()

    val switched = await { downloads.setStorage(DownloadStorage.Custom, customFolder.absolutePath) }

    assertTrue(switched)
    assertEquals(DownloadStorage.Custom, preferences.value().downloadStorage)
    assertIs<BookDownloadState.Downloaded>(
      await { downloads.states.first { books[0].id in it } }[books[0].id],
    )
    server.close()
    assertContentEquals(AUDIO, play(books[0]))
  }

  @Test
  fun `a folder with other files is refused and the downloads stay on the phone`() {
    downloaded(books[0])
    start()
    assertEquals(1, await { downloads.states.first { it.isNotEmpty() } }.size)
    assertTrue(customFolder.mkdirs())
    File(customFolder, "notes.txt").writeText("x")

    val switched = await { downloads.setStorage(DownloadStorage.Custom, customFolder.absolutePath) }

    assertFalse(switched)
    assertEquals(DownloadStorage.Phone, preferences.value().downloadStorage)
    assertNull(preferences.value().customDownloadFolder)
    assertTrue(phoneFolder.walk().any { it.name.endsWith(".exo") })
    server.close()
    assertContentEquals(AUDIO, play(books[0]))
  }

  @Test
  fun `a running download stops and is gone after switching to the SD card`() {
    index(books[0], Download.STATE_QUEUED)
    start()
    assertIs<BookDownloadState.Downloading>(
      await { downloads.states.first { it.isNotEmpty() } }[books[0].id],
    )

    val _ = await { downloads.setStorage(DownloadStorage.SdCard) }

    assertEquals(emptyMap(), await { downloads.states.first() })
    assertTrue(downloads.downloadManager.currentDownloads.isEmpty())
  }

  @Test
  fun `signing out with downloads on the SD card removes them`() {
    chooseSdCard()
    downloaded(books[0])
    start()
    val _ = await { downloads.states.first { it.isNotEmpty() } }

    await { downloads.removeAll() }
    val _ = await { downloads.states.first { it.isEmpty() } }

    assertTrue(media.cache()!!.keys.isEmpty())
    assertFalse(cardFolder.walk().any { it.name.endsWith(".exo") })
  }

  private fun chooseSdCard() {
    val _ = await { preferences.updateData { it.copy(downloadStorage = DownloadStorage.SdCard) } }
  }

  private fun downloaded(book: Book) {
    val chapter = book.chapters.single().id.value
    server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(AUDIO)).build())
    val request = DownloadRequest.Builder(chapter, chapter.toUri()).build()
    media.downloader(request, Executors.newSingleThreadExecutor()).download(null)
    index(book, Download.STATE_COMPLETED)
  }

  private fun index(
    book: Book,
    state: Int,
  ) {
    val chapter = book.chapters.single().id.value
    val request =
      DownloadRequest.Builder(chapter, chapter.toUri())
        .setData(book.id.value.encodeToByteArray())
        .build()
    DefaultDownloadIndex(media.databaseProvider)
      .putDownload(Download(request, state, 0, 0, AUDIO.size.toLong(), 0, 0))
  }

  private fun play(book: Book): ByteArray {
    val dataSource = media.playbackDataSourceFactory.createDataSource()
    try {
      dataSource.open(DataSpec(book.chapters.single().id.value.toUri()))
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

  private fun <T> MemoryDataStore<T>.value(): T = await { data.first() }

  private fun book(index: Int): Book {
    val chapter =
      Chapter(
        id = AudiobookshelfIds.chapterId("item$index", trackIndex = 1, ino = "ino$index"),
        name = null,
        duration = 60_000,
        fileLastModified = Instant.fromEpochMilliseconds(0),
        fileSize = AUDIO.size.toLong(),
        markData = emptyList(),
      )
    return mockk {
      every { id } returns AudiobookshelfIds.bookId("item$index")
      every { chapters } returns listOf(chapter)
      every { name } returns "Book $index"
    }
  }

  private companion object {
    val AUDIO = ByteArray(4096) { it.toByte() }
  }
}
