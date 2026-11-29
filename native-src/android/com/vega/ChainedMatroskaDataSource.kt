package com.vega

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes Matroska (.mkv) files with a chained SeekHead seekable by Media3.
 *
 * Media3 follows a Cues entry from the first SeekHead, but does not follow a
 * SeekHead entry that points to a second SeekHead. Some versions of mkvmerge
 * write the Cues entry only in that second SeekHead. This wrapper discovers the
 * chained entry with two small range reads and rewrites the bytes exposed to
 * Media3 so the first entry points directly to Cues without modifying the
 * source file or remote response.
 */
@UnstableApi
class ChainedMatroskaDataSource private constructor(
    private val upstreamFactory: DataSource.Factory,
) : DataSource {

    class Factory(private val upstreamFactory: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = ChainedMatroskaDataSource(upstreamFactory)
    }

    private data class UnsignedElement(
        val payloadOffset: Long,
        val payloadLength: Int,
        val value: Long,
    )

    private class Patch(
        val seekIdOffset: Long,
        val seekIdBytes: ByteArray?,
        val seekPositionOffset: Long,
        val seekPositionBytes: ByteArray?,
    )

    private val upstream: DataSource = upstreamFactory.createDataSource()
    private var patch: Patch = NO_PATCH
    private var readPosition: Long = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        readPosition = dataSpec.position
        patch = if (isMatroska(dataSpec.uri)) getPatch(dataSpec) else NO_PATCH
        return upstream.open(dataSpec)
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val bytesRead = upstream.read(buffer, offset, length)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            return bytesRead
        }
        applyPatch(buffer, offset, bytesRead, readPosition, patch.seekIdOffset, patch.seekIdBytes)
        applyPatch(buffer, offset, bytesRead, readPosition, patch.seekPositionOffset, patch.seekPositionBytes)
        readPosition += bytesRead
        return bytesRead
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        try {
            upstream.close()
        } finally {
            patch = NO_PATCH
            readPosition = 0L
        }
    }

    private fun getPatch(sourceSpec: DataSpec): Patch {
        val cacheKey = sourceSpec.uri.toString()
        PATCH_CACHE[cacheKey]?.let { return it }

        val discovered = try {
            discoverPatch(sourceSpec)
        } catch (_: Exception) {
            NO_PATCH
        }
        PATCH_CACHE[cacheKey] = discovered
        return discovered
    }

    @Throws(IOException::class)
    private fun discoverPatch(sourceSpec: DataSpec): Patch {
        val header = readRange(sourceSpec, 0L, PROBE_LENGTH)
        val segmentIdOffset = indexOf(header, SEGMENT_ID, 0, header.size)
        if (segmentIdOffset < 0) return NO_PATCH

        val segmentSizeOffset = segmentIdOffset + SEGMENT_ID.size
        val segmentSizeLength = vintLength(header, segmentSizeOffset)
        if (segmentSizeLength < 1) return NO_PATCH
        val segmentContentOffset = (segmentSizeOffset + segmentSizeLength).toLong()

        val chainedSeekIdOffset = indexOf(header, SEEK_ID_FOR_SEEK_HEAD, 0, header.size)
        if (chainedSeekIdOffset < 0) return NO_PATCH

        val chainedPosition = findUnsignedElement(
            header,
            chainedSeekIdOffset + SEEK_ID_FOR_SEEK_HEAD.size,
            minOf(header.size, chainedSeekIdOffset + SEEK_ENTRY_SCAN_LENGTH),
            SEEK_POSITION_ID,
        ) ?: return NO_PATCH

        val chainedSeekHeadOffset = segmentContentOffset + chainedPosition.value
        val chainedSeekHead = readRange(sourceSpec, chainedSeekHeadOffset, PROBE_LENGTH)
        val cuesSeekIdOffset = indexOf(chainedSeekHead, SEEK_ID_FOR_CUES, 0, chainedSeekHead.size)
        if (cuesSeekIdOffset < 0) return NO_PATCH

        val cuesPosition = findUnsignedElement(
            chainedSeekHead,
            cuesSeekIdOffset + SEEK_ID_FOR_CUES.size,
            minOf(chainedSeekHead.size, cuesSeekIdOffset + SEEK_ENTRY_SCAN_LENGTH),
            SEEK_POSITION_ID,
        ) ?: return NO_PATCH

        if (!fitsUnsigned(cuesPosition.value, chainedPosition.payloadLength)) {
            return NO_PATCH
        }

        val seekIdPayloadOffset = chainedSeekIdOffset + 3L
        return Patch(
            seekIdOffset = seekIdPayloadOffset,
            seekIdBytes = CUES_ID,
            seekPositionOffset = chainedPosition.payloadOffset,
            seekPositionBytes = encodeUnsigned(cuesPosition.value, chainedPosition.payloadLength),
        )
    }

    @Throws(IOException::class)
    private fun readRange(sourceSpec: DataSpec, position: Long, requestedLength: Int): ByteArray {
        val probe = upstreamFactory.createDataSource()
        val output = ByteArrayOutputStream(requestedLength)
        try {
            val probeSpec = sourceSpec.buildUpon()
                .setPosition(position)
                .setLength(requestedLength.toLong())
                .build()
            probe.open(probeSpec)
            val chunk = ByteArray(8192)
            var remaining = requestedLength
            while (remaining > 0) {
                val count = probe.read(chunk, 0, minOf(chunk.size, remaining))
                if (count == C.RESULT_END_OF_INPUT) break
                output.write(chunk, 0, count)
                remaining -= count
            }
        } finally {
            probe.close()
        }
        return output.toByteArray()
    }

    companion object {
        private const val PROBE_LENGTH = 128 * 1024
        private const val SEEK_ENTRY_SCAN_LENGTH = 96

        private val SEGMENT_ID = byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67)
        private val SEEK_ID_FOR_SEEK_HEAD = byteArrayOf(
            0x53, 0xAB.toByte(), 0x84.toByte(), 0x11, 0x4D, 0x9B.toByte(), 0x74,
        )
        private val SEEK_ID_FOR_CUES = byteArrayOf(
            0x53, 0xAB.toByte(), 0x84.toByte(), 0x1C, 0x53, 0xBB.toByte(), 0x6B,
        )
        private val SEEK_POSITION_ID = byteArrayOf(0x53, 0xAC.toByte())
        private val CUES_ID = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)

        private val NO_PATCH = Patch(-1L, null, -1L, null)
        private val PATCH_CACHE = ConcurrentHashMap<String, Patch>()

        private fun findUnsignedElement(
            data: ByteArray,
            start: Int,
            end: Int,
            elementId: ByteArray,
        ): UnsignedElement? {
            val idOffset = indexOf(data, elementId, start, end)
            if (idOffset < 0) return null

            val sizeOffset = idOffset + elementId.size
            val sizeLength = vintLength(data, sizeOffset)
            if (sizeLength < 1) return null

            val payloadLengthValue = decodeVint(data, sizeOffset, sizeLength, removeLengthMask = true)
            if (payloadLengthValue < 1 || payloadLengthValue > 8) return null

            val payloadLength = payloadLengthValue.toInt()
            val payloadOffset = sizeOffset + sizeLength
            if (payloadOffset + payloadLength > data.size) return null

            return UnsignedElement(
                payloadOffset = payloadOffset.toLong(),
                payloadLength = payloadLength,
                value = decodeUnsigned(data, payloadOffset, payloadLength),
            )
        }

        private fun vintLength(data: ByteArray, offset: Int): Int {
            if (offset < 0 || offset >= data.size || data[offset].toInt() == 0) return -1
            var mask = 0x80
            for (length in 1..8) {
                if ((data[offset].toInt() and mask) != 0) {
                    return if (offset + length <= data.size) length else -1
                }
                mask = mask ushr 1
            }
            return -1
        }

        private fun decodeVint(
            data: ByteArray,
            offset: Int,
            length: Int,
            removeLengthMask: Boolean,
        ): Long {
            var value = data[offset].toLong() and 0xFFL
            if (removeLengthMask) {
                value = value and (0x80L ushr (length - 1)).inv()
            }
            for (i in 1 until length) {
                value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
            }
            return value
        }

        private fun decodeUnsigned(data: ByteArray, offset: Int, length: Int): Long {
            var value = 0L
            for (i in 0 until length) {
                value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
            }
            return value
        }

        private fun fitsUnsigned(value: Long, byteCount: Int): Boolean {
            if (value < 0 || byteCount !in 1..8) return false
            return byteCount == 8 || value < (1L shl (byteCount * 8))
        }

        private fun encodeUnsigned(value: Long, byteCount: Int): ByteArray {
            var v = value
            val result = ByteArray(byteCount)
            for (i in byteCount - 1 downTo 0) {
                result[i] = (v and 0xFFL).toByte()
                v = v ushr 8
            }
            return result
        }

        private fun applyPatch(
            buffer: ByteArray,
            bufferOffset: Int,
            bytesRead: Int,
            absoluteReadOffset: Long,
            patchOffset: Long,
            replacement: ByteArray?,
        ) {
            if (patchOffset < 0 || replacement == null || replacement.isEmpty()) return
            val readEnd = absoluteReadOffset + bytesRead
            val patchEnd = patchOffset + replacement.size
            val overlapStart = maxOf(absoluteReadOffset, patchOffset)
            val overlapEnd = minOf(readEnd, patchEnd)
            if (overlapStart >= overlapEnd) return

            val sourceOffset = (overlapStart - patchOffset).toInt()
            val destinationOffset = bufferOffset + (overlapStart - absoluteReadOffset).toInt()
            val count = (overlapEnd - overlapStart).toInt()
            System.arraycopy(replacement, sourceOffset, buffer, destinationOffset, count)
        }

        private fun indexOf(data: ByteArray, pattern: ByteArray, start: Int, end: Int): Int {
            val lastStart = minOf(end, data.size) - pattern.size
            val first = maxOf(0, start)
            for (i in first..lastStart) {
                var matches = true
                for (j in pattern.indices) {
                    if (data[i + j] != pattern[j]) {
                        matches = false
                        break
                    }
                }
                if (matches) return i
            }
            return -1
        }

        private fun isMatroska(uri: Uri?): Boolean {
            val path = uri?.path ?: return false
            return path.lowercase(Locale.US).endsWith(".mkv")
        }
    }
}
