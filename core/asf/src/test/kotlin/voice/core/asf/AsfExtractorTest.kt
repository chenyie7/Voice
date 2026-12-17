package voice.core.asf

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.test.utils.FakeExtractorOutput
import androidx.media3.test.utils.FakeTrackOutput
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class AsfExtractorTest {

  @get:Rule val temporaryFolder = TemporaryFolder()

  private val sample = File(javaClass.classLoader!!.getResource("test.wma")!!.file)

  @Test
  fun `sniff accepts asf and rejects other files`() {
    assertTrue(AsfExtractor().sniff(input(sample, 0)))
    val other = temporaryFolder.newFile("other.mp3").apply { writeText("not an asf file") }
    assertFalse(AsfExtractor().sniff(input(other, 0)))
  }

  @Test
  fun `reads the duration and the wma v2 format`() {
    val output = extract(sample)
    val format = assertNotNull(trackOf(output).lastFormat)

    assertEquals(1, output.numberOfTracks)
    assertEquals(C.TRACK_TYPE_AUDIO, trackOf(output).type)
    assertEquals(WmaMimeTypes.AUDIO_WMA_V2, format.sampleMimeType)
    assertEquals(44100, format.sampleRate)
    assertEquals(2, format.channelCount)
    assertEquals(64000, format.averageBitrate)
    assertEquals(2, format.initializationData.size)
    assertEquals(371 to 16, WmaMimeTypes.decodeAudioParams(format))
    assertEquals(3_000_000L, assertNotNull(output.seekMap).durationUs)
  }

  @Test
  fun `reads the tags into id3 text frames`() {
    val format = assertNotNull(trackOf(extract(sample)).lastFormat)
    val metadata = assertNotNull(format.metadata)
    val frames =
      (0 until metadata.length()).mapNotNull { metadata.get(it) as? TextInformationFrame }
    val values = frames.associate { it.id to it.values.first() }

    assertEquals("WMA Test", values["TIT2"])
    assertEquals("Voice Test", values["TPE1"])
    assertEquals("WMA Album", values["TALB"])
    assertEquals("Audiobook", values["TCON"])
  }

  @Test
  fun `reads audio samples with increasing times`() {
    val track = trackOf(extract(sample))

    assertTrue(track.sampleCount >= 60)
    assertEquals(0L, track.getSampleTimeUs(0))
    val times = (1 until track.sampleCount).map { track.getSampleTimeUs(it) }
    assertTrue(times.zipWithNext().all { (previous, next) -> next > previous })
    assertTrue(track.getSampleTimeUs(track.sampleCount - 1) in 2_900_000L..3_100_000L)
  }

  @Test
  fun `the seek map puts a seek point inside the data`() {
    val seekMap = assertNotNull(extract(sample).seekMap)

    assertTrue(seekMap.isSeekable)
    val seekPoint = seekMap.getSeekPoints(1_500_000L).first
    assertTrue(seekPoint.position in 0L..sample.length())
    assertTrue(seekPoint.timeUs in 0L..1_500_000L)
  }

  private fun trackOf(output: FakeExtractorOutput): FakeTrackOutput = output.trackOutputs.valueAt(0)

  private fun input(
    file: File,
    position: Long,
  ): DefaultExtractorInput {
    val dataSource = FileDataSource()
    dataSource.open(DataSpec(Uri.fromFile(file), position, C.LENGTH_UNSET.toLong()))
    return DefaultExtractorInput(dataSource, position, file.length())
  }

  private fun extract(file: File): FakeExtractorOutput {
    val extractor = AsfExtractor()
    val output = FakeExtractorOutput()
    extractor.init(output)
    var input = input(file, 0)
    val seekPosition = PositionHolder()
    while (true) {
      when (extractor.read(input, seekPosition)) {
        Extractor.RESULT_SEEK -> input = input(file, seekPosition.position)
        Extractor.RESULT_END_OF_INPUT -> return output
      }
    }
  }
}
