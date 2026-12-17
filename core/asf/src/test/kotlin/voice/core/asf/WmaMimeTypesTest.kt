package voice.core.asf

import androidx.media3.common.Format
import kotlin.test.Test
import kotlin.test.assertEquals

class WmaMimeTypesTest {

  @Test
  fun `audio parameters round trip through the initialization data`() {
    val format =
      Format.Builder()
        .setInitializationData(
          listOf(byteArrayOf(), WmaMimeTypes.encodeAudioParams(371, 16)),
        )
        .build()

    assertEquals(371 to 16, WmaMimeTypes.decodeAudioParams(format))
  }

  @Test
  fun `a format without the parameters gives zeros`() {
    val format = Format.Builder().setInitializationData(listOf(byteArrayOf())).build()

    assertEquals(0 to 0, WmaMimeTypes.decodeAudioParams(format))
  }
}
