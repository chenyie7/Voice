package voice.core.audiobookshelf.download

public sealed interface ChapterDownloadState {
  public data object NotDownloaded : ChapterDownloadState

  public data class Downloading(val progress: Float) : ChapterDownloadState

  public data object Downloaded : ChapterDownloadState

  public data object Failed : ChapterDownloadState
}
