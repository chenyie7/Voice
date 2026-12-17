package voice.core.asf

import androidx.media3.common.Format
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WmaMimeTypes {

  const val AUDIO_WMA_V1 = "audio/x-ms-wma-v1"
  const val AUDIO_WMA_V2 = "audio/x-ms-wma-v2"
  const val AUDIO_WMA_PRO = "audio/x-ms-wma-pro"

  // format: the WMA decoders need the WAVEFORMATEX block alignment and bit depth, and Format has
  // no field for them, so both ride in the second initialization data entry
  internal fun encodeAudioParams(
    blockAlign: Int,
    bitsPerSample: Int,
  ): ByteArray =
    ByteBuffer.allocate(8)
      .order(ByteOrder.LITTLE_ENDIAN)
      .putInt(blockAlign)
      .putInt(bitsPerSample)
      .array()

  internal fun decodeAudioParams(format: Format): Pair<Int, Int> {
    val data = format.initializationData.getOrNull(1)?.takeIf { it.size >= 8 } ?: return 0 to 0
    val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    return buffer.int to buffer.int
  }
}
