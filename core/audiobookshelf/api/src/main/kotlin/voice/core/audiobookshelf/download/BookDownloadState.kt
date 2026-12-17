package voice.core.audiobookshelf.download

import voice.core.data.Book

public sealed interface BookDownloadState {
  public data object NotDownloaded : BookDownloadState

  public data class Downloading(
    val progress: Float,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val waitingFor: WaitingFor?,
  ) : BookDownloadState

  public data class Downloaded(val bytes: Long) : BookDownloadState

  public data class PartiallyDownloaded(
    val bytes: Long,
    val downloadedChapters: Int,
    val totalChapters: Int,
  ) : BookDownloadState

  public data object Failed : BookDownloadState
}

public enum class WaitingFor {
  Wifi,
  Connection,
}

public data class BookDownload(
  val book: Book,
  val state: BookDownloadState,
)
