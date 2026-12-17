package voice.core.asf

import android.content.Context
import android.net.Uri
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.amr.AmrExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ts.AdtsExtractor

fun playbackExtractorsFactory(): ExtractorsFactory =
  WithAsfExtractor(DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))

fun metadataMediaSourceFactory(context: Context): MediaSource.Factory =
  DefaultMediaSourceFactory(
    context,
    WithAsfExtractor(
      DefaultExtractorsFactory()
        .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
        .setAmrExtractorFlags(AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
        .setMp4ExtractorFlags(
          Mp4Extractor.FLAG_READ_SEF_DATA or Mp4Extractor.FLAG_OMIT_TRACK_SAMPLE_TABLE,
        ),
    ),
  )

// perf: AsfExtractor goes first, because its sniff reads only the 16 byte header GUID
private class WithAsfExtractor(private val defaults: DefaultExtractorsFactory) : ExtractorsFactory {

  override fun createExtractors(): Array<Extractor> = createExtractors(Uri.EMPTY, emptyMap())

  override fun createExtractors(
    uri: Uri,
    responseHeaders: Map<String, List<String>>,
  ): Array<Extractor> =
    arrayOf<Extractor>(AsfExtractor()) + defaults.createExtractors(uri, responseHeaders)
}
