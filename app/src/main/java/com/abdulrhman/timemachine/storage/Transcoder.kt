package com.abdulrhman.timemachine.storage

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer

/**
 * Video-only re-encoder used when a segment moves to trash: the original
 * 720p / ~900 kbps recording becomes a 640x360 / ~400 kbps copy, roughly
 * halving the disk used. No audio track is recorded, so none is handled.
 *
 * Standard MediaExtractor -> decoder -> encoder -> MediaMuxer pipeline.
 * Returns false on any failure; the caller then falls back to moving the
 * original file as-is instead of losing the recording.
 *
 * 0.1.1 fix: the old code drained the encoder only once after the decoder
 * finished, so it could return a truncated file whose encoder end-of-stream
 * had not arrived yet. It also renamed the temp file BEFORE calling
 * muxer.stop(), i.e. before the MP4 header (`moov`) was written — such a
 * file cannot be played. Now the encoder is drained until its own
 * end-of-stream flag is seen (with a 60s deadline), muxer.stop() runs
 * BEFORE the rename, and the temp file is deleted on any failure path.
 */
object Transcoder {
    private const val TIMEOUT_US = 10_000L
    private const val MIME_VIDEO = "video/avc"

    fun transcode(input: File, output: File, width: Int, height: Int, bitrate: Int): Boolean {
        if (!input.exists() || input.length() == 0L) return false
        val temp = File(output.parentFile, output.name + ".tmp")
        temp.delete()
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerStopped = false
        try {
            extractor = MediaExtractor().apply { setDataSource(input.absolutePath) }
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    trackIndex = i
                    inputFormat = format
                    break
                }
            }
            if (trackIndex < 0 || inputFormat == null) return false
            extractor.selectTrack(trackIndex)

            val outFormat = MediaFormat.createVideoFormat(MIME_VIDEO, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoder = MediaCodec.createEncoderByType(MIME_VIDEO).apply {
                configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            decoder = MediaCodec.createDecoderByType(
                inputFormat.getString(MediaFormat.KEY_MIME)!!
            ).apply {
                configure(inputFormat, inputSurface, null, 0)
                start()
            }

            muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrack = -1
            var extractorDone = false
            var decoderDone = false
            var encoderDone = false
            val bufferInfo = MediaCodec.BufferInfo()
            val deadline = SystemClock.uptimeMillis() + 60_000L

            while (!encoderDone && SystemClock.uptimeMillis() < deadline) {
                if (!extractorDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                when {
                    outIndex >= 0 -> {
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                        }
                        decoder.releaseOutputBuffer(outIndex, true)
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { /* surface output: ignore */ }
                }
                // Drain the encoder into the muxer until it would block.
                while (!encoderDone) {
                    val encIndex = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        encIndex >= 0 -> {
                            val encoded = encoder.getOutputBuffer(encIndex)!!
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                bufferInfo.size = 0
                            }
                            if (bufferInfo.size > 0 && muxerStarted) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(muxerTrack, encoded, bufferInfo)
                            }
                            encoder.releaseOutputBuffer(encIndex, false)
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                encoderDone = true
                            }
                        }
                        encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        else -> break
                    }
                }
            }
            if (!muxerStarted || !encoderDone) return false
            // Finalize the MP4 header BEFORE renaming: muxer.stop() writes
            // the `moov` atom. Renaming first produced unplayable files.
            runCatching { muxer.stop() }
            muxerStopped = true
            return temp.renameTo(output)
        } catch (_: Exception) {
            return false
        } finally {
            if (muxerStarted && !muxerStopped) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { extractor?.release() }
            // Temp file must not survive a failed transcode.
            if (temp.exists()) temp.delete()
        }
    }
}
