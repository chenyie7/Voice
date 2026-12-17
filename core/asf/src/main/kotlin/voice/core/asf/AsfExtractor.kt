package voice.core.asf

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import java.io.EOFException
import voice.core.logging.api.Logger

class AsfExtractor : Extractor {

  private var output: ExtractorOutput = ExtractorOutput.PLACEHOLDER
  private var state = STATE_READING_HEADER
  private var headerParsed = false
  private var seekMapOutput = false

  // format: fields of the ASF File Properties Object
  private var packetSize = 0
  private var packetCount = 0L
  private var prerollMs = 0L
  private var durationUs = C.TIME_UNSET
  private var broadcast = false

  private var dataStart = 0L
  private var dataEnd = C.LENGTH_UNSET.toLong()

  private val streamInfos = LinkedHashMap<Int, StreamInfo>()
  private val streams = arrayOfNulls<Stream>(128)

  private var indexIntervalUs = 0L
  private var indexPacketNumbers: IntArray? = null

  private var packet = ParsableByteArray()

  private var author: String? = null
  private var albumArtist: String? = null
  private val textFrames = mutableListOf<TextInformationFrame>()

  override fun sniff(input: ExtractorInput): Boolean {
    val guid = ByteArray(GUID_SIZE)
    return try {
      input.peekFully(guid, 0, GUID_SIZE, true) && guid.contentEquals(GUID_HEADER)
    } catch (e: EOFException) {
      // guard: a file shorter than the GUID is not an ASF file
      false
    }
  }

  override fun init(output: ExtractorOutput) {
    this.output = output
  }

  override fun read(
    input: ExtractorInput,
    seekPosition: PositionHolder,
  ): Int =
    when (state) {
      STATE_READING_HEADER -> readHeader(input, seekPosition)
      STATE_READING_INDEX -> readIndex(input, seekPosition)
      else -> readPacket(input, seekPosition)
    }

  override fun seek(
    position: Long,
    timeUs: Long,
  ) {
    for (stream in streams) {
      stream?.discardObject()
    }
    state =
      when {
        !headerParsed -> STATE_READING_HEADER
        !seekMapOutput -> STATE_READING_INDEX
        else -> STATE_READING_PACKETS
      }
  }

  override fun release() = Unit

  private fun readHeader(
    input: ExtractorInput,
    seekPosition: PositionHolder,
  ): Int {
    if (input.position != 0L) {
      seekPosition.position = 0
      return Extractor.RESULT_SEEK
    }
    val prefix = ParsableByteArray(HEADER_OBJECT_PREFIX_SIZE)
    input.readFully(prefix.data, 0, HEADER_OBJECT_PREFIX_SIZE)
    if (!readGuid(prefix).contentEquals(GUID_HEADER)) throw malformed("Missing ASF Header Object")
    val headerSize = prefix.readLittleEndianLong()
    if (headerSize < HEADER_OBJECT_PREFIX_SIZE || headerSize > MAX_HEADER_SIZE) {
      throw malformed("Invalid ASF header size $headerSize")
    }
    val body = ParsableByteArray((headerSize - HEADER_OBJECT_PREFIX_SIZE).toInt())
    input.readFully(body.data, 0, body.limit())
    parseHeaderObjects(body, body.limit())
    if (packetSize <= 0) throw malformed("ASF file has no usable File Properties Object")

    val dataObjectPosition = input.position
    val dataHeader = ParsableByteArray(DATA_OBJECT_HEADER_SIZE)
    input.readFully(dataHeader.data, 0, DATA_OBJECT_HEADER_SIZE)
    if (!readGuid(dataHeader).contentEquals(GUID_DATA)) throw malformed("Missing ASF Data Object")
    val dataObjectSize = dataHeader.readLittleEndianLong()
    dataStart = input.position
    dataEnd =
      if (!broadcast && dataObjectSize >= DATA_OBJECT_HEADER_SIZE) {
        dataObjectPosition + dataObjectSize
      } else {
        C.LENGTH_UNSET.toLong()
      }

    outputTracks()
    packet = ParsableByteArray(packetSize)
    headerParsed = true
    state = STATE_READING_INDEX
    return readIndex(input, seekPosition)
  }

  private fun readIndex(
    input: ExtractorInput,
    seekPosition: PositionHolder,
  ): Int {
    val length = input.length
    val indexMayExist =
      dataEnd != C.LENGTH_UNSET.toLong() &&
        (length == C.LENGTH_UNSET.toLong() || dataEnd + OBJECT_HEADER_SIZE <= length)
    if (indexMayExist && indexPacketNumbers == null) {
      if (input.position != dataEnd) {
        seekPosition.position = dataEnd
        return Extractor.RESULT_SEEK
      }
      readTrailingObjects(input)
    }
    output.seekMap(AsfSeekMap())
    seekMapOutput = true
    state = STATE_READING_PACKETS
    seekPosition.position = dataStart
    return Extractor.RESULT_SEEK
  }

  private fun readTrailingObjects(input: ExtractorInput) {
    val objectHeader = ByteArray(OBJECT_HEADER_SIZE)
    try {
      while (input.readFully(objectHeader, 0, OBJECT_HEADER_SIZE, true)) {
        val header = ParsableByteArray(objectHeader)
        val guid = readGuid(header)
        val size = header.readLittleEndianLong()
        if (size < OBJECT_HEADER_SIZE) return
        val bodySize = size - OBJECT_HEADER_SIZE
        if (
          guid.contentEquals(GUID_SIMPLE_INDEX) &&
            bodySize in SIMPLE_INDEX_FIXED_SIZE..MAX_INDEX_SIZE
        ) {
          val body = ParsableByteArray(bodySize.toInt())
          if (!input.readFully(body.data, 0, body.limit(), true)) return
          parseSimpleIndex(body)
          return
        }
        if (bodySize > Int.MAX_VALUE || !input.skipFully(bodySize.toInt(), true)) return
      }
    } catch (e: EOFException) {
      // guard: a truncated index only means that seeking falls back to the packet estimate
    }
  }

  private fun parseSimpleIndex(body: ParsableByteArray) {
    body.skipBytes(GUID_SIZE)
    val interval100ns = body.readLittleEndianLong()
    body.skipBytes(4)
    val entryCount = body.readLittleEndianUnsignedInt()
    if (
      interval100ns <= 0 ||
        entryCount <= 0 ||
        entryCount > body.bytesLeft() / SIMPLE_INDEX_ENTRY_SIZE
    ) {
      return
    }
    indexIntervalUs = interval100ns / 10
    indexPacketNumbers =
      IntArray(entryCount.toInt()) {
        val packetNumber = body.readLittleEndianUnsignedInt()
        body.skipBytes(2)
        packetNumber.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
      }
  }

  private fun readPacket(
    input: ExtractorInput,
    seekPosition: PositionHolder,
  ): Int {
    val position = input.position
    if (position < dataStart) {
      seekPosition.position = dataStart
      return Extractor.RESULT_SEEK
    }
    // guard: the loader retries at the last read position, which need not be a packet boundary
    val offsetInPacket = (position - dataStart) % packetSize
    if (offsetInPacket != 0L) {
      seekPosition.position = position + packetSize - offsetInPacket
      return Extractor.RESULT_SEEK
    }
    if (dataEnd != C.LENGTH_UNSET.toLong() && position + packetSize > dataEnd) {
      return Extractor.RESULT_END_OF_INPUT
    }
    if (!input.readFully(packet.data, 0, packetSize, true)) {
      return Extractor.RESULT_END_OF_INPUT
    }
    packet.setPosition(0)
    try {
      parsePacket()
    } catch (e: RuntimeException) {
      // guard: a damaged packet must not fail the whole file
      Logger.w(e, "Skipping malformed ASF packet")
      for (stream in streams) stream?.discardObject()
    }
    return Extractor.RESULT_CONTINUE
  }

  private fun parsePacket() {
    var lengthTypeFlags = packet.readUnsignedByte()
    if (lengthTypeFlags and 0x80 != 0) {
      packet.skipBytes(lengthTypeFlags and 0x0F)
      lengthTypeFlags = packet.readUnsignedByte()
    }
    val propertyFlags = packet.readUnsignedByte()
    val packetLength = readVariable(lengthTypeFlags shr 5, packetSize)
    val _ = readVariable(lengthTypeFlags shr 1, 0)
    val paddingLength = readVariable(lengthTypeFlags shr 3, 0)
    packet.skipBytes(4 + 2)
    val payloadsEnd = packetLength.coerceAtMost(packetSize) - paddingLength

    val multiplePayloads = lengthTypeFlags and 0x01 != 0
    var payloadCount = 1
    var payloadLengthType = 0
    if (multiplePayloads) {
      val payloadFlags = packet.readUnsignedByte()
      payloadCount = payloadFlags and 0x3F
      payloadLengthType = payloadFlags shr 6
    }

    repeat(payloadCount) {
      if (packet.position >= payloadsEnd) return
      val streamByte = packet.readUnsignedByte()
      val stream = streams[streamByte and 0x7F]
      val objectNumber = readVariable(propertyFlags shr 4, 0)
      val offsetOrTime = readVariable(propertyFlags shr 2, 0)
      val replicatedLength = readVariable(propertyFlags, 0)
      var objectSize = 0L
      var objectTimeMs = 0L
      var timeDelta = 0
      when {
        replicatedLength >= 8 -> {
          objectSize = packet.readLittleEndianUnsignedInt()
          objectTimeMs = packet.readLittleEndianUnsignedInt()
          packet.skipBytes(replicatedLength - 8)
        }
        replicatedLength == 1 -> timeDelta = packet.readUnsignedByte()
        replicatedLength != 0 -> return
      }
      val payloadLength =
        if (multiplePayloads) readVariable(payloadLengthType, 0) else payloadsEnd - packet.position
      // guard: FFmpeg accepts payloads that touch the padding, never one past the packet
      if (payloadLength < 0 || payloadLength > packetSize - packet.position) return
      val payloadEnd = packet.position + payloadLength
      if (stream != null) {
        if (replicatedLength == 1) {
          // format: a compressed payload holds sub-payloads, each with a time delta
          var timeMs = offsetOrTime.toLong()
          while (packet.position < payloadEnd) {
            val subPayloadSize = packet.readUnsignedByte()
            if (subPayloadSize > payloadEnd - packet.position) break
            stream.outputWholeObject(packet, subPayloadSize, toTimeUs(timeMs))
            timeMs += timeDelta
          }
        } else {
          stream.appendFragment(
            packet,
            payloadLength,
            objectNumber,
            offsetOrTime,
            objectSize,
            toTimeUs(objectTimeMs),
          )
        }
      }
      packet.setPosition(payloadEnd)
    }
  }

  private fun readVariable(
    lengthType: Int,
    defaultValue: Int,
  ): Int =
    when (lengthType and 0x03) {
      1 -> packet.readUnsignedByte()
      2 -> packet.readLittleEndianUnsignedShort()
      3 -> packet.readLittleEndianUnsignedInt().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
      else -> defaultValue
    }

  private fun toTimeUs(timeMs: Long): Long = (timeMs - prerollMs) * 1000

  private fun parseHeaderObjects(
    buffer: ParsableByteArray,
    end: Int,
  ) {
    while (buffer.position + OBJECT_HEADER_SIZE <= end) {
      val start = buffer.position
      val guid = readGuid(buffer)
      val size = buffer.readLittleEndianLong()
      if (size < OBJECT_HEADER_SIZE || start + size > end) return
      val objectEnd = (start + size).toInt()
      when {
        guid.contentEquals(GUID_FILE_PROPERTIES) -> parseFileProperties(buffer)
        guid.contentEquals(GUID_STREAM_PROPERTIES) -> parseStreamProperties(buffer, objectEnd)
        guid.contentEquals(GUID_HEADER_EXTENSION) -> {
          buffer.skipBytes(GUID_SIZE + 2)
          val dataSize = buffer.readLittleEndianUnsignedInt()
          parseHeaderObjects(buffer, minOf(objectEnd.toLong(), buffer.position + dataSize).toInt())
        }
        guid.contentEquals(GUID_EXTENDED_STREAM_PROPERTIES) ->
          parseExtendedStreamProperties(buffer, objectEnd)
        guid.contentEquals(GUID_CONTENT_DESCRIPTION) -> parseContentDescription(buffer, objectEnd)
        guid.contentEquals(GUID_EXTENDED_CONTENT_DESCRIPTION) ->
          parseExtendedContentDescription(buffer, objectEnd)
      }
      buffer.setPosition(objectEnd)
    }
  }

  private fun parseFileProperties(buffer: ParsableByteArray) {
    buffer.skipBytes(GUID_SIZE + 8 + 8)
    packetCount = buffer.readLittleEndianLong()
    val playDuration100ns = buffer.readLittleEndianLong()
    buffer.skipBytes(8)
    prerollMs = buffer.readLittleEndianLong()
    val flags = buffer.readLittleEndianUnsignedInt()
    buffer.skipBytes(4)
    val maximumPacketSize = buffer.readLittleEndianUnsignedInt()
    broadcast = flags and 0x01L != 0L
    if (maximumPacketSize in 1 until MAX_PACKET_SIZE) packetSize = maximumPacketSize.toInt()
    durationUs =
      if (!broadcast && playDuration100ns > 0) {
        (playDuration100ns / 10 - prerollMs * 1000).coerceAtLeast(0)
      } else {
        C.TIME_UNSET
      }
  }

  private fun parseStreamProperties(
    buffer: ParsableByteArray,
    objectEnd: Int,
  ) {
    val streamType = readGuid(buffer)
    buffer.skipBytes(GUID_SIZE + 8)
    val typeSpecificLength = buffer.readLittleEndianUnsignedInt()
    buffer.skipBytes(4)
    val flags = buffer.readLittleEndianUnsignedShort()
    buffer.skipBytes(4)
    val encrypted = flags and 0x8000 != 0
    if (encrypted || buffer.position + typeSpecificLength > objectEnd) return
    // product: Voice plays audio only, so video streams in ASF files are ignored
    if (!streamType.contentEquals(GUID_AUDIO_MEDIA)) return
    val typeSpecificEnd = buffer.position + typeSpecificLength.toInt()
    val info = streamInfos.getOrPut(flags and 0x7F) { StreamInfo(flags and 0x7F) }
    parseWaveFormat(buffer, typeSpecificEnd, info)
  }

  // format: WAVEFORMATEX
  private fun parseWaveFormat(
    buffer: ParsableByteArray,
    end: Int,
    info: StreamInfo,
  ) {
    if (end - buffer.position < WAVEFORMAT_SIZE) return
    val formatTag = buffer.readLittleEndianUnsignedShort()
    info.channelCount = buffer.readLittleEndianUnsignedShort()
    info.sampleRate = buffer.readLittleEndianUnsignedInt().toInt()
    info.averageBitrate =
      (buffer.readLittleEndianUnsignedInt() * 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    info.blockAlign = buffer.readLittleEndianUnsignedShort()
    info.bitsPerSample = buffer.readLittleEndianUnsignedShort()
    info.extraData =
      if (end - buffer.position >= 2) {
        val size = minOf(buffer.readLittleEndianUnsignedShort(), end - buffer.position)
        ByteArray(size).also { buffer.readBytes(it, 0, size) }
      } else {
        ByteArray(0)
      }
    info.mimeType =
      when (formatTag) {
        0x0160 -> WmaMimeTypes.AUDIO_WMA_V1
        0x0161 -> WmaMimeTypes.AUDIO_WMA_V2
        0x0162 -> WmaMimeTypes.AUDIO_WMA_PRO
        0x0055 -> MimeTypes.AUDIO_MPEG
        else -> null
      }
  }

  private fun parseExtendedStreamProperties(
    buffer: ParsableByteArray,
    objectEnd: Int,
  ) {
    buffer.skipBytes(8 + 8 + 4 * 6)
    val maxObjectSize = buffer.readLittleEndianUnsignedInt()
    buffer.skipBytes(4)
    val streamNumber = buffer.readLittleEndianUnsignedShort() and 0x7F
    buffer.skipBytes(2 + 8)
    val nameCount = buffer.readLittleEndianUnsignedShort()
    val payloadExtensionCount = buffer.readLittleEndianUnsignedShort()
    val info = streamInfos.getOrPut(streamNumber) { StreamInfo(streamNumber) }
    if (maxObjectSize in 1..MAX_OBJECT_SIZE.toLong()) info.maxObjectSize = maxObjectSize.toInt()
    repeat(nameCount) {
      buffer.skipBytes(2)
      buffer.skipBytes(buffer.readLittleEndianUnsignedShort())
    }
    repeat(payloadExtensionCount) {
      buffer.skipBytes(GUID_SIZE + 2)
      buffer.skipBytes(buffer.readLittleEndianUnsignedInt().toInt())
    }
    if (buffer.position + OBJECT_HEADER_SIZE <= objectEnd) parseHeaderObjects(buffer, objectEnd)
  }

  private fun parseContentDescription(
    buffer: ParsableByteArray,
    objectEnd: Int,
  ) {
    if (objectEnd - buffer.position < CONTENT_DESCRIPTION_HEADER_SIZE) return
    val lengths = IntArray(5) { buffer.readLittleEndianUnsignedShort() }
    val title = readUtf16(buffer, lengths[0], objectEnd)
    author = readUtf16(buffer, lengths[1], objectEnd).takeIf { it.isNotEmpty() }
    for (index in 2 until 5) {
      buffer.skipBytes(lengths[index].coerceAtMost((objectEnd - buffer.position).coerceAtLeast(0)))
    }
    if (title.isNotEmpty()) textFrames += TextInformationFrame(ID_TITLE, null, listOf(title))
  }

  // format: the extended descriptors use the Windows Media tag names, like WM/AlbumTitle
  private fun parseExtendedContentDescription(
    buffer: ParsableByteArray,
    objectEnd: Int,
  ) {
    if (objectEnd - buffer.position < 2) return
    val count = buffer.readLittleEndianUnsignedShort()
    repeat(count) {
      if (objectEnd - buffer.position < 2) return
      val nameLength = buffer.readLittleEndianUnsignedShort()
      if (nameLength > objectEnd - buffer.position) return
      val name = readUtf16(buffer, nameLength, objectEnd)
      if (objectEnd - buffer.position < 4) return
      val dataType = buffer.readLittleEndianUnsignedShort()
      val valueLength = buffer.readLittleEndianUnsignedShort()
      val value = readTagValue(buffer, dataType, valueLength, objectEnd) ?: return@repeat
      addExtendedTag(name, value)
    }
  }

  private fun readTagValue(
    buffer: ParsableByteArray,
    dataType: Int,
    byteLength: Int,
    end: Int,
  ): String? {
    if (byteLength > end - buffer.position) {
      buffer.skipBytes((end - buffer.position).coerceAtLeast(0))
      return null
    }
    return when {
      dataType == TAG_TYPE_UNICODE -> readUtf16(buffer, byteLength, end)
      dataType == TAG_TYPE_DWORD && byteLength == 4 ->
        buffer.readLittleEndianUnsignedInt().toString()
      else -> {
        buffer.skipBytes(byteLength)
        null
      }
    }
  }

  private fun readUtf16(
    buffer: ParsableByteArray,
    byteLength: Int,
    end: Int,
  ): String {
    val length = byteLength.coerceIn(0, (end - buffer.position).coerceAtLeast(0))
    val bytes = ByteArray(length)
    buffer.readBytes(bytes, 0, length)
    return String(bytes, Charsets.UTF_16LE).trimEnd('\u0000')
  }

  private fun addExtendedTag(
    name: String,
    value: String,
  ) {
    if (value.isEmpty()) return
    when (val key = name.removePrefix(WM_TAG_PREFIX).uppercase()) {
      "ALBUMTITLE" -> textFrames += TextInformationFrame(ID_ALBUM, null, listOf(value))
      "ALBUMARTIST" -> albumArtist = value
      "GENRE" -> textFrames += TextInformationFrame(ID_GENRE, null, listOf(value))
      "COMPOSER" -> textFrames += TextInformationFrame(ID_COMPOSER, null, listOf(value))
      "TITLE",
      "AUTHOR",
      "ENCODINGSETTINGS" -> Unit
      else -> textFrames += TextInformationFrame(ID_USER_TEXT, key, listOf(value))
    }
  }

  private fun formatMetadata(): Metadata? {
    val frames = buildList {
      addAll(textFrames)
      (author ?: albumArtist)?.let { add(TextInformationFrame(ID_ARTIST, null, listOf(it))) }
    }
    return if (frames.isEmpty()) null else Metadata(*frames.toTypedArray())
  }

  private fun outputTracks() {
    val metadata = formatMetadata()
    for (info in streamInfos.values) {
      val mimeType = info.mimeType ?: continue
      val builder =
        Format.Builder()
          .setId(info.streamNumber)
          .setContainerMimeType(CONTAINER_MIME_TYPE)
          .setSampleMimeType(mimeType)
          .setChannelCount(info.channelCount)
          .setSampleRate(info.sampleRate)
          .setAverageBitrate(info.averageBitrate)
          .setMetadata(metadata)
      if (info.maxObjectSize > 0) builder.setMaxInputSize(info.maxObjectSize)
      if (mimeType.startsWith(WMA_MIME_PREFIX)) {
        builder.setInitializationData(
          listOf(
            info.extraData,
            WmaMimeTypes.encodeAudioParams(info.blockAlign, info.bitsPerSample),
          ),
        )
      }
      val trackOutput = output.track(info.streamNumber, C.TRACK_TYPE_AUDIO)
      trackOutput.format(builder.build())
      streams[info.streamNumber] = Stream(trackOutput)
    }
    output.endTracks()
  }

  private inner class AsfSeekMap : SeekMap {
    override fun isSeekable(): Boolean =
      indexPacketNumbers != null ||
        (this@AsfExtractor.durationUs != C.TIME_UNSET &&
          this@AsfExtractor.durationUs > 0 &&
          packetCount > 0)

    // guard: qualify the outer field, or SeekMap.getDurationUs() calls itself
    override fun getDurationUs(): Long = this@AsfExtractor.durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
      val index = indexPacketNumbers
      if (index != null) {
        // format: index entry i covers time i * interval, which still includes the preroll
        val prerollUs = prerollMs * 1000
        val entry = ((timeUs + prerollUs) / indexIntervalUs).coerceIn(0, index.size - 1L).toInt()
        val entryTimeUs = (entry * indexIntervalUs - prerollUs).coerceAtLeast(0)
        return SeekMap.SeekPoints(
          SeekPoint(entryTimeUs, dataStart + index[entry].toLong() * packetSize),
        )
      }
      if (!isSeekable()) return SeekMap.SeekPoints(SeekPoint(0, dataStart))
      val packetNumber =
        (timeUs.toDouble() / this@AsfExtractor.durationUs * packetCount)
          .toLong()
          .coerceIn(0, packetCount - 1)
      return SeekMap.SeekPoints(SeekPoint(timeUs, dataStart + packetNumber * packetSize))
    }
  }

  private class StreamInfo(val streamNumber: Int) {
    var mimeType: String? = null
    var channelCount = Format.NO_VALUE
    var sampleRate = Format.NO_VALUE
    var averageBitrate = Format.NO_VALUE
    var blockAlign = 0
    var bitsPerSample = 0
    var maxObjectSize = 0
    var extraData = ByteArray(0)
  }

  private class Stream(private val trackOutput: TrackOutput) {
    private var buffer = ByteArray(0)
    private var objectSize = 0
    private var filled = 0
    private var objectNumber = -1
    private var objectTimeUs = 0L
    private val sample = ParsableByteArray()

    fun discardObject() {
      objectSize = 0
      filled = 0
      objectNumber = -1
    }

    fun appendFragment(
      packet: ParsableByteArray,
      length: Int,
      number: Int,
      offset: Int,
      size: Long,
      timeUs: Long,
    ) {
      if (offset == 0) {
        if (size <= 0 || size > MAX_OBJECT_SIZE) {
          discardObject()
          return
        }
        if (buffer.size < size) buffer = ByteArray(size.toInt())
        objectSize = size.toInt()
        filled = 0
        objectNumber = number
        objectTimeUs = timeUs
      } else if (objectSize == 0 || number != objectNumber || offset != filled) {
        discardObject()
        return
      }
      val count = minOf(length, objectSize - filled)
      packet.readBytes(buffer, filled, count)
      filled += count
      if (filled == objectSize) {
        sample.reset(buffer, objectSize)
        outputSample(sample, objectSize, objectTimeUs)
        discardObject()
      }
    }

    fun outputWholeObject(
      packet: ParsableByteArray,
      size: Int,
      timeUs: Long,
    ) {
      discardObject()
      outputSample(packet, size, timeUs)
    }

    private fun outputSample(
      data: ParsableByteArray,
      size: Int,
      timeUs: Long,
    ) {
      trackOutput.sampleData(data, size)
      trackOutput.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, size, 0, null)
    }
  }

  private companion object {
    const val CONTAINER_MIME_TYPE = "video/x-ms-asf"
    const val WMA_MIME_PREFIX = "audio/x-ms-wma"

    const val ID_TITLE = "TIT2"
    const val ID_ARTIST = "TPE1"
    const val ID_ALBUM = "TALB"
    const val ID_GENRE = "TCON"
    const val ID_COMPOSER = "TCOM"
    const val ID_USER_TEXT = "TXXX"

    const val WM_TAG_PREFIX = "WM/"
    const val TAG_TYPE_UNICODE = 0
    const val TAG_TYPE_DWORD = 3
    const val CONTENT_DESCRIPTION_HEADER_SIZE = 10

    const val STATE_READING_HEADER = 0
    const val STATE_READING_INDEX = 1
    const val STATE_READING_PACKETS = 2

    const val GUID_SIZE = 16
    const val OBJECT_HEADER_SIZE = 24
    const val HEADER_OBJECT_PREFIX_SIZE = 30
    const val DATA_OBJECT_HEADER_SIZE = 50
    const val SIMPLE_INDEX_FIXED_SIZE = 32L
    const val SIMPLE_INDEX_ENTRY_SIZE = 6
    const val WAVEFORMAT_SIZE = 16

    const val MAX_HEADER_SIZE = 64L shl 20
    const val MAX_INDEX_SIZE = 64L shl 20
    const val MAX_PACKET_SIZE = 1L shl 20
    const val MAX_OBJECT_SIZE = 1 shl 24

    // format: ASF stores the first three GUID fields little-endian, as on disk
    val GUID_HEADER = guid("3026B2758E66CF11A6D900AA0062CE6C")
    val GUID_DATA = guid("3626B2758E66CF11A6D900AA0062CE6C")
    val GUID_FILE_PROPERTIES = guid("A1DCAB8C47A9CF118EE400C00C205365")
    val GUID_STREAM_PROPERTIES = guid("9107DCB7B7A9CF118EE600C00C205365")
    val GUID_HEADER_EXTENSION = guid("B503BF5F2EA9CF118EE300C00C205365")
    val GUID_EXTENDED_STREAM_PROPERTIES = guid("CBA5E61472C632438399A96952065B5A")
    val GUID_CONTENT_DESCRIPTION = guid("3326B2758E66CF11A6D900AA0062CE6C")
    val GUID_EXTENDED_CONTENT_DESCRIPTION = guid("40A4D0D207E3D21197F000A0C95EA850")
    val GUID_AUDIO_MEDIA = guid("409E69F84D5BCF11A8FD00805F5C442B")
    val GUID_SIMPLE_INDEX = guid("90080033B1E5CF1189F400A0C90349CB")

    fun guid(hex: String): ByteArray =
      ByteArray(GUID_SIZE) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun readGuid(buffer: ParsableByteArray): ByteArray =
      ByteArray(GUID_SIZE).also { buffer.readBytes(it, 0, GUID_SIZE) }

    fun malformed(message: String): ParserException =
      ParserException.createForMalformedContainer(message, null)
  }
}
