package voice.core.audiobookshelf.download

import kotlinx.serialization.Serializable

@Serializable
public enum class DownloadStorage {
  Phone,
  SdCard,
  Custom,
}

public data class DownloadStorageState(
  val chosen: DownloadStorage,
  val sdCardPresent: Boolean,
  val customFolder: String? = null,
) {
  val sdCardMissing: Boolean
    get() = chosen == DownloadStorage.SdCard && !sdCardPresent
}
