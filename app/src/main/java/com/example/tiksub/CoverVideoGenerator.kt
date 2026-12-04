package com.example.tiksub

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt

class CoverVideoGenerator(private val context: Context, private val progress: (String) -> Unit) {
    data class Result(val uri: Uri, val path: String, val notes: String)
    private data class Wave(val rate: Int, val samples: ShortArray)
    private val audioRate = 44100
    private val fps = 25
    private val timeoutUs = 10_000L
    private fun checkActive() { if (Thread.currentThread().isInterrupted) throw InterruptedException("Đã hủy") }
    private fun frames(ms: Long): Long = ms * audioRate / 1000
    private fun await(latch: CountDownLatch, seconds: Long, label: String) {
        checkActive(); check(latch.await(seconds, TimeUnit.SECONDS)) { "$label: quá thời gian chờ" }
    }

    private fun initTts(engine: String?): TextToSpeech {
        val done = CountDownLatch(1)
        val reference = AtomicReference<TextToSpeech?>()
        val result = AtomicReference<Int>(TextToSpeech.ERROR)
        val failure = AtomicReference<Exception?>()
        val lock = Any()
        var abandoned = false
        Handler(Looper.getMainLooper()).post {
            synchronized(lock) {
                if (!abandoned) {
                    try {
                        val listener = TextToSpeech.OnInitListener { code -> result.set(code); done.countDown() }
                        val instance = if (engine == null) TextToSpeech(context, listener) else TextToSpeech(context, listener, engine)
                        reference.set(instance)
                    } catch (e: Exception) { failure.set(e); done.countDown() }
                }
            }
        }
        try {
            await(done, 30, "Khởi tạo TTS")
            synchronized(lock) {
                failure.get()?.let { throw it }
                check(result.get() == TextToSpeech.SUCCESS) { "Engine TTS không khởi tạo được: $engine" }
                return reference.get() ?: error("Không có TTS")
            }
        } catch (e: Exception) {
            synchronized(lock) { abandoned = true; reference.getAndSet(null)?.shutdown() }
            throw e
        }
    }

    private fun openTts(): TextToSpeech {
        val engines = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        if (engines.any { it.serviceInfo.packageName == "com.google.android.tts" }) {
            try { return initTts("com.google.android.tts") }
            catch (e: InterruptedException) { throw e }
            catch (_: Exception) { progress("Google TTS không khả dụng, dùng engine mặc định…") }
        }
        return initTts(null)
    }

    private fun synthesize(tts: TextToSpeech, text: String, rate: Float, file: File): Wave {
        require(text.length <= TextToSpeech.getMaxSpeechInputLength()) { "Câu vượt giới hạn độ dài của TTS" }
        check(tts.setSpeechRate(rate) == TextToSpeech.SUCCESS) { "Không đặt được tốc độ TTS $rate" }
        val id = UUID.randomUUID().toString()
        val latch = CountDownLatch(1)
        val error = AtomicReference<String?>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == id) latch.countDown() }
            @Deprecated("Legacy callback")
            override fun onError(utteranceId: String?) { if (utteranceId == id) { error.set("TTS onError"); latch.countDown() } }
            override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) { error.set("TTS errorCode=$errorCode"); latch.countDown() } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) { error.set("TTS bị dừng"); latch.countDown() } }
        })
        if (file.exists()) check(file.delete()) { "Không xóa được WAV cũ" }
        check(tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS) { "synthesizeToFile thất bại" }
        await(latch, 120, "Tổng hợp giọng đọc")
        error.get()?.let { throw IllegalStateException(it) }
        return readWave(file)
    }

    private fun RandomAccessFile.u16(): Int = readUnsignedByte() or (readUnsignedByte() shl 8)
    private fun RandomAccessFile.u32(): Long = u16().toLong() or (u16().toLong() shl 16)
    private fun RandomAccessFile.tag(): String = ByteArray(4).also { readFully(it) }.toString(Charsets.US_ASCII)
    private fun readWave(file: File): Wave = RandomAccessFile(file, "r").use { f ->
        require(f.tag() == "RIFF") { "TTS không xuất WAV RIFF" }; f.u32()
        require(f.tag() == "WAVE") { "WAV header sai" }
        var format = 0; var channels = 0; var rate = 0; var bits = 0; var align = 0
        var dataOffset = -1L; var dataSize = 0L
        while (f.filePointer + 8 <= f.length()) {
            val tag = f.tag(); val size = f.u32(); val offset = f.filePointer
            require(size <= f.length() - offset) { "WAV chunk bị thiếu: $tag" }
            when (tag) {
                "fmt " -> {
                    require(size >= 16) { "WAV fmt quá ngắn" }
                    format = f.u16(); channels = f.u16(); rate = f.u32().toInt(); f.u32(); align = f.u16(); bits = f.u16()
                    if (format == 0xfffe && size >= 40) { f.seek(offset + 24); format = f.u16() }
                }
                "data" -> { dataOffset = offset; dataSize = size }
            }
            f.seek(minOf(f.length(), offset + size + (size and 1L)))
        }
        require(rate in 8000..192000 && channels in 1..8 && dataOffset >= 0 && dataSize > 0) { "WAV thiếu thông số hoặc không có âm thanh" }
        require((format == 1 && bits in listOf(8,16,24,32)) || (format == 3 && bits == 32)) { "WAV không hỗ trợ: format=$format bits=$bits" }
        require(align == channels * (bits / 8) && dataSize % align == 0L) { "WAV block alignment sai" }
        val count = dataSize / align
        require(count <= rate * 180L) { "Một câu WAV dài quá 180 giây" }
        f.seek(dataOffset)
        val samples = ShortArray(count.toInt())
        val block = ByteArray(align * 2048)
        val bytes = ByteBuffer.wrap(block).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos < samples.size) {
            checkActive()
            val n = minOf(2048, samples.size - pos)
            f.readFully(block, 0, n * align)
            bytes.clear()
            repeat(n) { i ->
                var sum = 0.0
                repeat(channels) {
                    sum += when {
                        format == 3 -> bytes.float.let { if (it.isFinite()) it.coerceIn(-1f,1f) * 32767.0 else 0.0 }
                        bits == 8 -> ((bytes.get().toInt() and 255) - 128) * 256.0
                        bits == 16 -> bytes.short.toDouble()
                        bits == 24 -> (((bytes.get().toInt() and 255) or ((bytes.get().toInt() and 255) shl 8) or ((bytes.get().toInt() and 255) shl 16)) shl 8 shr 16).toDouble()
                        else -> (bytes.int shr 16).toDouble()
                    }
                }
                samples[pos+i] = (sum / channels).roundToInt().coerceIn(-32768,32767).toShort()
            }
            pos += n
        }
        Wave(rate, samples)
    }

    private fun resample(wave: Wave, outCount: Int): ShortArray {
        require(outCount > 0 && wave.samples.isNotEmpty()) { "Không có PCM" }
        val src = wave.samples
        if (src.size == outCount) return src
        val step = src.size.toDouble() / outCount
        return ShortArray(outCount) { i ->
            if (i % 4096 == 0) checkActive()
            val x = (i * step).coerceAtMost((src.size - 1).toDouble())
            val a = x.toInt(); val b = minOf(a + 1, src.lastIndex); val fraction = x - a
            (src[a] * (1 - fraction) + src[b] * fraction).roundToInt().coerceIn(-32768,32767).toShort()
        }
    }

    private fun writeSilence(out: RandomAccessFile, byteCount: Long) {
        val zero = ByteArray(65536); var remaining = byteCount
        while (remaining > 0) { checkActive(); val n = minOf(remaining, zero.size.toLong()).toInt(); out.write(zero, 0, n); remaining -= n }
    }
    private fun writePcm(out: RandomAccessFile, data: ShortArray) {
        val bytes = ByteArray(8192); var pos = 0
        while (pos < data.size) {
            checkActive(); val n = minOf(bytes.size / 2, data.size - pos)
            for (i in 0 until n) { val s = data[pos+i].toInt(); bytes[i*2] = s.toByte(); bytes[i*2+1] = (s shr 8).toByte() }
            out.write(bytes,0,n*2); pos += n
        }
    }

    fun generate(cues: List<Cue>): Result {
        require(cues.isNotEmpty()) { "Chưa nạp phụ đề" }
        val dir = File(context.cacheDir, "tiksub-${UUID.randomUUID()}")
        check(dir.mkdirs()) { "Không tạo được thư mục tạm" }
        val notes = mutableListOf<String>()
        try {
            val durationMs = maxOf(cues.maxOf { it.endMs ?: it.startMs }, cues.last().startMs + SubtitleParser.limit(cues,cues.lastIndex))
            val totalFrames = frames(durationMs)
            val pcm = File(dir,"master.pcm")
            val wav = File(dir,"speech.wav")
            val tts = openTts()
            var compressed = 0
            try {
                val vi = Locale("vi", "VN")
                val lang = tts.setLanguage(vi)
                if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                    val fallback = Locale.getDefault()
                    check(tts.setLanguage(fallback) >= TextToSpeech.LANG_AVAILABLE) { "Không có giọng tiếng Việt hoặc giọng mặc định. Hãy cài dữ liệu giọng đọc." }
                    notes.add("Cảnh báo: không có giọng vi-VN, dùng $fallback; phát âm tiếng Việt có thể sai.")
                }
                RandomAccessFile(pcm,"rw").use { out ->
                    out.setLength(0)
                    for ((i,cue) in cues.withIndex()) {
                        checkActive()
                        val maxMs = SubtitleParser.limit(cues,i)
                        val startFrame = frames(cue.startMs)
                        val maxFrames = (frames(cue.startMs+maxMs)-startFrame).toInt()
                        require(maxFrames > 0) { "Câu ${i+1} không có thời lượng" }
                        var rate = (cue.text.length * 75.0 / maxMs).toFloat().coerceIn(1.05f,1.85f)
                        progress("Đang đọc câu ${i+1}/${cues.size} (${String.format(Locale.ROOT,"%.2f",rate)}x)")
                        var wave = synthesize(tts,cue.text,rate,wav)
                        repeat(2) {
                            val actualMs = wave.samples.size * 1000.0 / wave.rate
                            if (actualMs > maxMs && rate < 1.85f) {
                                rate = (rate * actualMs.toFloat() / maxMs * 1.03f).coerceIn(rate,1.85f)
                                progress("Đang điều chỉnh câu ${i+1}/${cues.size} (${String.format(Locale.ROOT,"%.2f",rate)}x)")
                                wave = synthesize(tts,cue.text,rate,wav)
                            }
                        }
                        val naturalFrames = ceil(wave.samples.size.toDouble() * audioRate / wave.rate).toInt().coerceAtLeast(1)
                        val fit = minOf(naturalFrames,maxFrames)
                        if (fit < naturalFrames) compressed++
                        val samples = resample(wave,fit)
                        // Short end fade prevents abrupt clicks at the end of a compressed cue.
                        val fade = minOf(220,samples.size / 4)
                        for (j in 0 until fade) samples[samples.lastIndex-j] = (samples[samples.lastIndex-j].toInt()*j/fade).toShort()
                        val target = startFrame*2
                        check(out.filePointer <= target) { "Phát hiện chồng âm tại câu ${i+1}" }
                        writeSilence(out,target-out.filePointer)
                        writePcm(out,samples)
                    }
                    writeSilence(out,totalFrames*2-out.filePointer)
                }
            } finally { tts.stop(); tts.shutdown() }
            if (compressed > 0) notes.add("$compressed câu vẫn quá dài ở tốc độ TTS tối đa; đã nén thời gian PCM (có thể cao giọng).")
            val audio = File(dir,"audio.mp4"); val video = File(dir,"video.mp4"); val output = File(dir,"result.mp4")
            progress("Đang mã hóa AAC…"); encodeAudio(pcm,audio,totalFrames)
            progress("Đang tạo video đen H.264…"); val size = encodeVideo(video,durationMs)
            progress("Đang ghép MP4…"); combine(audio,video,output)
            progress("Đang lưu vào Movies/TikSub…")
            val name = "TikSub_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.mp4"
            val uri = publish(output,name)
            notes.add("${size}x$size · AAC mono 44.1 kHz · ${durationMs}ms timeline")
            return Result(uri,"Movies/TikSub/$name",notes.joinToString("\n"))
        } finally { dir.deleteRecursively() }
    }

    // Each encoder is drained continuously. Separate single-track files avoid
    // buffering all encoded packets in RAM while waiting for both formats.
    private fun encodeTrack(codec: MediaCodec, format: MediaFormat, file: File,
                            feed: (MediaCodec,Int) -> Boolean) {
        var muxer: MediaMuxer? = null; var started = false; var codecStarted = false
        try {
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start(); codecStarted = true
            val mux = MediaMuxer(file.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4); muxer = mux
            val info = MediaCodec.BufferInfo(); var inputDone = false; var outputDone = false; var track = -1
            var lastPts = -1L; var lastActivity = System.nanoTime()
            while (!outputDone) {
                checkActive(); var didWork = false
                if (!inputDone) {
                    val input = codec.dequeueInputBuffer(timeoutUs)
                    if (input >= 0) { inputDone = feed(codec,input); didWork = true }
                }
                val index = codec.dequeueOutputBuffer(info,timeoutUs)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!started) { "Encoder đổi format lần thứ hai" }
                        track = mux.addTrack(codec.outputFormat); mux.start(); started = true; didWork = true
                    }
                    index >= 0 -> {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                check(started) { "Encoder chưa cung cấp format" }
                                val buffer = codec.getOutputBuffer(index) ?: error("Thiếu output buffer")
                                buffer.position(info.offset); buffer.limit(info.offset+info.size)
                                // AAC implementations may emit a negative initial timestamp.
                                info.presentationTimeUs = maxOf(0L,info.presentationTimeUs)
                                check(info.presentationTimeUs >= lastPts) { "Encoder trả timestamp đảo thứ tự" }
                                lastPts = info.presentationTimeUs
                                mux.writeSampleData(track,buffer,info)
                            }
                            outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally { codec.releaseOutputBuffer(index,false) }
                        didWork = true
                    }
                }
                if (didWork) lastActivity = System.nanoTime()
                check(System.nanoTime()-lastActivity < 30_000_000_000L) { "MediaCodec không phản hồi trong 30 giây" }
            }
            check(started) { "Không có track đã mã hóa" }
            mux.stop(); started = false
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            if (codecStarted) runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun encodeAudio(pcm: File, file: File, total: Long) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,audioRate,1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE,64000); setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,16384)
        }
        RandomAccessFile(pcm,"r").use { input ->
            var sample = 0L; val temp = ByteArray(16384)
            encodeTrack(MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC),format,file) { codec,index ->
                val pts = sample*1_000_000/audioRate
                if (sample >= total) { codec.queueInputBuffer(index,0,0,pts,MediaCodec.BUFFER_FLAG_END_OF_STREAM); true }
                else {
                    val buffer = codec.getInputBuffer(index) ?: error("Thiếu AAC input buffer")
                    buffer.clear(); val count = minOf((total-sample)*2,temp.size.toLong(),buffer.remaining().toLong()).toInt() and -2
                    check(count > 0) { "AAC input buffer quá nhỏ" }
                    input.readFully(temp,0,count); buffer.put(temp,0,count)
                    codec.queueInputBuffer(index,0,count,pts,0); sample += count/2; false
                }
            }
        }
    }

    private fun blackFrame(codec: MediaCodec,index: Int,size: Int,color: Int) {
        val image = if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) codec.getInputImage(index) else null
        if (image != null) {
            try {
                image.planes.forEachIndexed { planeIndex,plane ->
                    val buffer = plane.buffer; val base = buffer.position(); val width = if (planeIndex == 0) size else size/2
                    val value = if (planeIndex == 0) 16.toByte() else 128.toByte()
                    for (y in 0 until width) for (x in 0 until width) buffer.put(base+y*plane.rowStride+x*plane.pixelStride,value)
                }
            } finally { image.close() }
        } else {
            check(color != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) { "Flexible YUV input image không khả dụng" }
            val buffer = codec.getInputBuffer(index) ?: error("Thiếu AVC input buffer")
            buffer.clear()
            val stride = codec.inputFormat.let { if (it.containsKey(MediaFormat.KEY_STRIDE)) maxOf(size,it.getInteger(MediaFormat.KEY_STRIDE)) else size }
            val slice = codec.inputFormat.let { if (it.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) maxOf(size,it.getInteger(MediaFormat.KEY_SLICE_HEIGHT)) else size }
            // Explicit planar/semi-planar fallback is safe only for tightly packed buffers.
            check(stride == size && slice == size) { "Encoder yêu cầu stride/slice riêng" }
            repeat(size*size) { buffer.put(16.toByte()) }; repeat(size*size/2) { buffer.put(128.toByte()) }
        }
    }

    private fun encodeVideo(file: File,durationMs: Long): Int {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime,true) } }
        val colors = listOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
        val errors = mutableListOf<String>()
        for (size in listOf(64,128,256,320)) for (info in encoders) {
            checkActive()
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
            if (!caps.videoCapabilities.areSizeAndRateSupported(size,size,fps.toDouble())) continue
            for (color in colors.filter { it in caps.colorFormats }) {
                try {
                    if (file.exists()) check(file.delete())
                    val format = MediaFormat.createVideoFormat(mime,size,size).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT,color); setInteger(MediaFormat.KEY_FRAME_RATE,fps)
                        setInteger(MediaFormat.KEY_BIT_RATE, maxOf(64000,caps.videoCapabilities.bitrateRange.lower))
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,2)
                        if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES,0)
                        setInteger(MediaFormat.KEY_COLOR_RANGE,MediaFormat.COLOR_RANGE_LIMITED)
                    }
                    val count = (durationMs*fps+999)/1000; var frame = 0L
                    encodeTrack(MediaCodec.createByCodecName(info.name),format,file) { codec,index ->
                        val pts = frame*1_000_000/fps
                        if (frame >= count) { codec.queueInputBuffer(index,0,0,pts,MediaCodec.BUFFER_FLAG_END_OF_STREAM); true }
                        else { blackFrame(codec,index,size,color); codec.queueInputBuffer(index,0,size*size*3/2,pts,0); frame++; false }
                    }
                    return size
                } catch (e: InterruptedException) { throw e }
                catch (e: Exception) { errors.add("${info.name}/$size/$color: ${e.message}"); progress("Đang thử encoder H.264 khác…") }
            }
        }
        error("Không mã hóa được H.264. ${errors.takeLast(6).joinToString("; ")}")
    }

    private fun combine(audio: File,video: File,output: File) {
        val a = MediaExtractor(); val v = MediaExtractor(); var mux: MediaMuxer? = null; var started = false
        try {
            a.setDataSource(audio.absolutePath); v.setDataSource(video.absolutePath)
            a.selectTrack(0); v.selectTrack(0)
            val af = a.getTrackFormat(0); val vf = v.getTrackFormat(0)
            val m = MediaMuxer(output.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4); mux = m
            val ai = m.addTrack(af); val vi = m.addTrack(vf); m.start(); started = true
            var buffer = ByteBuffer.allocateDirect(1024*1024); val info = MediaCodec.BufferInfo()
            while (a.sampleTime >= 0 || v.sampleTime >= 0) {
                checkActive(); val useAudio = a.sampleTime >= 0 && (v.sampleTime < 0 || a.sampleTime <= v.sampleTime)
                val ex = if (useAudio) a else v
                if (Build.VERSION.SDK_INT >= 28 && ex.sampleSize > buffer.capacity()) {
                    require(ex.sampleSize <= 32*1024*1024) { "MP4 packet quá lớn" }; buffer = ByteBuffer.allocateDirect(ex.sampleSize.toInt())
                }
                buffer.clear(); val n = ex.readSampleData(buffer,0); check(n >= 0) { "Không đọc được MP4 packet" }
                info.set(0,n,ex.sampleTime,if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                buffer.position(0); buffer.limit(n); m.writeSampleData(if (useAudio) ai else vi,buffer,info); ex.advance()
            }
            m.stop(); started = false
        } finally { if (started) runCatching { mux?.stop() }; runCatching { mux?.release() }; a.release(); v.release() }
    }

    @Suppress("DEPRECATION")
    private fun publish(file: File,name: String): Uri {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME,name); put(MediaStore.Video.Media.MIME_TYPE,"video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH,"${Environment.DIRECTORY_MOVIES}/TikSub"); put(MediaStore.Video.Media.IS_PENDING,1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,values) ?: error("MediaStore không tạo được file")
            try {
                resolver.openOutputStream(uri,"w")?.use { out -> file.inputStream().use { input -> input.copyTo(out) } } ?: error("Không mở được file đích")
                values.clear(); values.put(MediaStore.Video.Media.IS_PENDING,0); check(resolver.update(uri,values,null,null)>0) { "Không hoàn tất MediaStore" }
                return uri
            } catch (e: Exception) { resolver.delete(uri,null,null); throw e }
        }
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),"TikSub")
        check(folder.isDirectory || folder.mkdirs()) { "Không tạo được Movies/TikSub" }
        val destination = File(folder,name)
        try { file.copyTo(destination); val done = CountDownLatch(1); val result = AtomicReference<Uri?>()
            MediaScannerConnection.scanFile(context,arrayOf(destination.absolutePath),arrayOf("video/mp4")) { _,uri -> result.set(uri); done.countDown() }
            done.await(15,TimeUnit.SECONDS); return result.get() ?: Uri.fromFile(destination)
        } catch (e: Exception) { destination.delete(); throw e }
    }
}
