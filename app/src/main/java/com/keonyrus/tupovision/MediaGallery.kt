package com.keonyrus.tupovision

import android.content.ContentValues
import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.meta.wearable.dat.camera.types.VideoQuality
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class VideoStreamResolution(val id: String, val label: String, val quality: VideoQuality) {
  LOW("low", "Низкое (360p)", VideoQuality.LOW),
  MEDIUM("medium", "Среднее (504p)", VideoQuality.MEDIUM),
  HIGH("high", "Высокое (720p)", VideoQuality.HIGH);

  companion object {
    fun fromId(id: String?): VideoStreamResolution =
        entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: HIGH
  }
}

enum class VideoFormatOption(val id: String, val label: String, val mimeType: String) {
  MP4_H264("h264", "MP4 (H.264)", MediaFormat.MIMETYPE_VIDEO_AVC),
  MP4_HEVC("hevc", "MP4 (H.265 / HEVC)", MediaFormat.MIMETYPE_VIDEO_HEVC);

  companion object {
    fun fromId(id: String?): VideoFormatOption =
        entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: MP4_H264
  }
}

object MediaGallery {
  private val stampFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

  fun savePhoto(context: Context, jpeg: ByteArray): Uri? {
    val name = "TupoVision_${stampFormat.format(Date())}.jpg"
    val values =
        ContentValues().apply {
          put(MediaStore.Images.Media.DISPLAY_NAME, name)
          put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
          put(
              MediaStore.Images.Media.RELATIVE_PATH,
              Environment.DIRECTORY_PICTURES + "/TupoVision",
          )
          put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
    return try {
      resolver.openOutputStream(uri)?.use { it.write(jpeg) }
          ?: throw IllegalStateException("Не удалось открыть поток записи")
      values.clear()
      values.put(MediaStore.Images.Media.IS_PENDING, 0)
      resolver.update(uri, values, null, null)
      uri
    } catch (e: Exception) {
      runCatching { resolver.delete(uri, null, null) }
      null
    }
  }

  fun saveVideo(context: Context, file: File): Uri? {
    if (!file.isFile || file.length() <= 0L) return null
    val name = "TupoVision_${stampFormat.format(Date())}.mp4"
    val values =
        ContentValues().apply {
          put(MediaStore.Video.Media.DISPLAY_NAME, name)
          put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
          put(
              MediaStore.Video.Media.RELATIVE_PATH,
              Environment.DIRECTORY_MOVIES + "/TupoVision",
          )
          put(MediaStore.Video.Media.IS_PENDING, 1)
        }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
    return try {
      resolver.openOutputStream(uri)?.use { out ->
        file.inputStream().use { input -> input.copyTo(out) }
      } ?: throw IllegalStateException("Не удалось открыть поток видео")
      values.clear()
      values.put(MediaStore.Video.Media.IS_PENDING, 0)
      resolver.update(uri, values, null, null)
      uri
    } catch (e: Exception) {
      runCatching { resolver.delete(uri, null, null) }
      null
    }
  }
}

/**
 * Encodes planar I420 frames from [Frames] into an MP4 file (H.264 or HEVC) using Android's
 * hardware MediaCodec + MediaMuxer, then exports the recording to Movies/TupoVision.
 */
class VideoRecorder(
    private val context: Context,
    private val targetFps: Int,
    private val formatOption: VideoFormatOption,
    private val maxDurationSec: Int,
    private val onProgressSec: (Int) -> Unit,
    private val onFinished: (Uri?, String?) -> Unit,
) {
  private data class RawFrame(val i420: ByteArray, val width: Int, val height: Int, val atMs: Long)

  private val queue = LinkedBlockingQueue<RawFrame>(8)
  private val stopRequested = AtomicBoolean(false)
  private var worker: Thread? = null
  private val startAtMs = System.currentTimeMillis()
  private var lastReportedSec = -1

  fun start() {
    worker =
        Thread(
                { runLoop() },
                "tupo-video-recorder",
            )
            .apply {
              isDaemon = true
              start()
            }
  }

  fun offer(i420: ByteArray, width: Int, height: Int) {
    if (stopRequested.get()) return
    val now = System.currentTimeMillis()
    val elapsedSec = ((now - startAtMs) / 1000L).toInt()
    if (elapsedSec != lastReportedSec) {
      lastReportedSec = elapsedSec
      onProgressSec(elapsedSec)
    }
    if (maxDurationSec > 0 && elapsedSec >= maxDurationSec) {
      stop()
      return
    }
    if (queue.remainingCapacity() == 0) queue.poll()
    queue.offer(RawFrame(i420, width, height, now))
  }

  fun stop() {
    if (stopRequested.compareAndSet(false, true)) {
      worker?.interrupt()
    }
  }

  private fun runLoop() {
    val outFile = File(context.cacheDir, "rec_${System.currentTimeMillis()}.mp4")
    var codec: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var muxerStarted = false
    var trackIndex = -1
    var encodedFrames = 0L
    var width = 0
    var height = 0
    var errorMsg: String? = null

    try {
      while (!stopRequested.get() || queue.isNotEmpty()) {
        val frame = queue.poll(120, TimeUnit.MILLISECONDS)
        if (frame == null) {
          if (maxDurationSec > 0 &&
              (System.currentTimeMillis() - startAtMs) / 1000L >= maxDurationSec) {
            stopRequested.set(true)
          }
          continue
        }

        if (codec == null) {
          width = frame.width
          height = frame.height
          val created = createEncoder(width, height, targetFps.coerceIn(2, 30), formatOption)
          codec = created.first
          muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }

        val activeCodec = codec!!
        val activeMuxer = muxer!!

        if (frame.width != width || frame.height != height) {
          // Resolution changed mid-recording; ignore mismatched frame safely.
          continue
        }

        val inIdx = activeCodec.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
          val img = activeCodec.getInputImage(inIdx)
          if (img != null) {
            writeI420ToImage(frame.i420, width, height, img)
            img.close()
          } else {
            val buf = activeCodec.getInputBuffer(inIdx)
            if (buf != null) {
              buf.clear()
              val n = minOf(buf.remaining(), frame.i420.size)
              buf.put(frame.i420, 0, n)
            }
          }
          val ptsUs = (frame.atMs - startAtMs).coerceAtLeast(0L) * 1000L
          activeCodec.queueInputBuffer(inIdx, 0, frame.i420.size, ptsUs, 0)
          encodedFrames += 1
        }

        val info = MediaCodec.BufferInfo()
        drain@ while (true) {
          val outIdx = activeCodec.dequeueOutputBuffer(info, 0)
          when {
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
              if (!muxerStarted) {
                trackIndex = activeMuxer.addTrack(activeCodec.outputFormat)
                activeMuxer.start()
                muxerStarted = true
              }
            }
            outIdx >= 0 -> {
              val outBuf = activeCodec.getOutputBuffer(outIdx)
              if (outBuf != null &&
                  (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                  info.size > 0 &&
                  muxerStarted) {
                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)
                activeMuxer.writeSampleData(trackIndex, outBuf, info)
              }
              activeCodec.releaseOutputBuffer(outIdx, false)
            }
            else -> break@drain
          }
        }
      }

      if (codec != null && muxer != null && encodedFrames > 0) {
        val inIdx = codec.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
          codec.queueInputBuffer(
              inIdx,
              0,
              0,
              ((System.currentTimeMillis() - startAtMs) * 1000L).coerceAtLeast(0L),
              MediaCodec.BUFFER_FLAG_END_OF_STREAM,
          )
        }
        val info = MediaCodec.BufferInfo()
        var eos = false
        val deadline = System.currentTimeMillis() + 2000L
        while (!eos && System.currentTimeMillis() < deadline) {
          val outIdx = codec.dequeueOutputBuffer(info, 10_000)
          when {
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
              if (!muxerStarted) {
                trackIndex = muxer.addTrack(codec.outputFormat)
                muxer.start()
                muxerStarted = true
              }
            }
            outIdx >= 0 -> {
              val outBuf = codec.getOutputBuffer(outIdx)
              if (outBuf != null &&
                  (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                  info.size > 0 &&
                  muxerStarted) {
                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)
                muxer.writeSampleData(trackIndex, outBuf, info)
              }
              if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
              codec.releaseOutputBuffer(outIdx, false)
            }
          }
        }
      }
    } catch (e: Exception) {
      errorMsg = e.message ?: e.javaClass.simpleName
    } finally {
      runCatching { codec?.stop() }
      runCatching { codec?.release() }
      if (muxerStarted) runCatching { muxer?.stop() }
      runCatching { muxer?.release() }
    }

    val uri =
        if (errorMsg == null && encodedFrames > 0 && outFile.isFile) {
          MediaGallery.saveVideo(context, outFile)
        } else {
          null
        }
    runCatching { outFile.delete() }
    if (uri == null && errorMsg == null) {
      errorMsg = if (encodedFrames == 0L) "Не поступило ни одного видеокадра" else "Не удалось сохранить видео в галерею"
    }
    onFinished(uri, errorMsg)
  }

  private fun createEncoder(
      width: Int,
      height: Int,
      fps: Int,
      option: VideoFormatOption,
  ): Pair<MediaCodec, String> {
    val candidates =
        if (option == VideoFormatOption.MP4_HEVC) {
          listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
          listOf(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
    var lastError: Exception? = null
    for (mime in candidates) {
      try {
        val format =
            MediaFormat.createVideoFormat(mime, width, height).apply {
              setInteger(
                  MediaFormat.KEY_COLOR_FORMAT,
                  MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
              )
              setInteger(MediaFormat.KEY_BIT_RATE, if (width >= 1000) 4_000_000 else 2_000_000)
              setInteger(MediaFormat.KEY_FRAME_RATE, fps)
              setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
        val encoder = MediaCodec.createEncoderByType(mime)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        return encoder to mime
      } catch (e: Exception) {
        lastError = e
      }
    }
    throw lastError ?: IllegalStateException("Видеокодек недоступен")
  }

  private fun writeI420ToImage(i420: ByteArray, width: Int, height: Int, image: Image) {
    val planes = image.planes
    if (planes.size < 3) return
    val ySize = width * height
    val chromaSize = ySize / 4
    copyPlane(i420, 0, width, height, planes[0].buffer, planes[0].rowStride, planes[0].pixelStride)
    copyPlane(
        i420,
        ySize,
        width / 2,
        height / 2,
        planes[1].buffer,
        planes[1].rowStride,
        planes[1].pixelStride,
    )
    copyPlane(
        i420,
        ySize + chromaSize,
        width / 2,
        height / 2,
        planes[2].buffer,
        planes[2].rowStride,
        planes[2].pixelStride,
    )
  }

  private fun copyPlane(
      src: ByteArray,
      srcOffset: Int,
      w: Int,
      h: Int,
      dst: ByteBuffer,
      rowStride: Int,
      pixelStride: Int,
  ) {
    dst.rewind()
    if (pixelStride == 1 && rowStride == w) {
      val needed = minOf(w * h, dst.remaining())
      dst.put(src, srcOffset, needed)
      return
    }
    for (row in 0 until h) {
      val rowStart = srcOffset + row * w
      val dstRowStart = row * rowStride
      if (pixelStride == 1) {
        dst.position(dstRowStart)
        dst.put(src, rowStart, w)
      } else {
        for (col in 0 until w) {
          dst.put(dstRowStart + col * pixelStride, src[rowStart + col])
        }
      }
    }
  }
}
