package com.clipforge.ai

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.max

class MainActivity : AppCompatActivity() {
    private external fun transcribeWavNative(modelPath: String, wavPath: String): String
    private lateinit var webView: WebView
    private var nativeReady = false
    @Volatile private var modelFile: File? = null
    @Volatile private var lastVideoUri: Uri? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) copyModel(uri) }
    private val videoPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) transcribeVideo(uri) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { System.loadLibrary("clipforge_whisper"); nativeReady = true } catch (_: UnsatisfiedLinkError) { nativeReady = false }
        val stored = File(filesDir, "models/ggml-base-q5_1.bin")
        if (stored.exists() && stored.length() > 1_000_000) { if (isGgml(stored)) modelFile = stored else stored.delete() }
        webView = WebView(this)
        setContentView(webView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = true
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(ClipForgeBridge(), "ClipForgeAndroid")
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun isGgml(f: File): Boolean = try {
        f.inputStream().use { i -> val b = ByteArray(4); i.read(b) == 4 && b[0] == 0x6c.toByte() && b[1] == 0x6d.toByte() && b[2] == 0x67.toByte() && b[3] == 0x67.toByte() }
    } catch (_: Exception) { false }

    private fun copyModel(uri: Uri) {
        worker.execute {
            try {
                val dir = File(filesDir, "models").apply { mkdirs() }
                val temp = File(dir, "model.tmp")
                contentResolver.openInputStream(uri).use { input -> requireNotNull(input) { "Не удалось открыть файл" }.use { src -> temp.outputStream().use { out -> src.copyTo(out) } } }
                val mb = temp.length() / 1024 / 1024
                require(temp.length() > 10_000_000) { "Файл слишком маленький ($mb МБ). Нужен ggml-base-q5_1.bin, около 57 МБ" }
                if (!isGgml(temp)) { temp.delete(); throw IllegalArgumentException("Это не модель Whisper (файл $mb МБ, не формат ggml). Скачай ggml-base-q5_1.bin с huggingface.co/ggerganov/whisper.cpp") }
                val dest = File(dir, "ggml-base-q5_1.bin")
                if (!temp.renameTo(dest)) { temp.copyTo(dest, true); temp.delete() }
                modelFile = dest
                js("window.onWhisperModelResult && window.onWhisperModelResult('Модель готова: ${dest.length()/1024/1024} МБ')")
            } catch (e: Exception) { js("window.onWhisperModelResult && window.onWhisperModelResult('${quote("Ошибка модели: ${e.message ?: "ошибка"}")}')") }
        }
    }

    private fun transcribeVideo(uri: Uri) {
        val model = modelFile
        if (!nativeReady || model == null || !model.exists()) { js("window.onWhisperVideoResult && window.onWhisperVideoResult(false,'Сначала выбери модель Whisper')"); return }
        lastVideoUri = uri
        worker.execute {
            val wav = File(cacheDir, "clipforge_video_audio.wav")
            try {
                js("window.onWhisperVideoResult && window.onWhisperVideoResult(null,'Извлекаю аудио из видео…')")
                decodeAudioToWav(uri, wav)
                js("window.onWhisperVideoResult && window.onWhisperVideoResult(null,'Whisper распознаёт речь…')")
                val result = transcribeWavNative(model.absolutePath, wav.absolutePath)
                val ok = !result.startsWith("ERROR:")
                js("window.onWhisperVideoResult && window.onWhisperVideoResult($ok,'${quote(result)}')")
            } catch (e: Exception) {
                js("window.onWhisperVideoResult && window.onWhisperVideoResult(false,'${quote(e.message ?: "Не удалось обработать видео")}')")
            } finally { wav.delete() }
        }
    }

    // Decodes the audio track in a stream: MediaCodec -> mono -> 16 kHz (linear) -> WAV on disk.
    // Memory stays flat, so long videos work.
    private fun decodeAudioToWav(uri: Uri, wav: File) {
        val extractor = MediaExtractor()
        extractor.setDataSource(this, uri, null)
        var track = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; format = f; break }
        }
        require(track >= 0 && format != null) { "В этом видео не найдена аудиодорожка" }
        extractor.selectTrack(track)
        val mime = format!!.getString(MediaFormat.KEY_MIME)!!
        val decoder = MediaCodec.createDecoderByType(mime)
        var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        var isFloat = false
        decoder.configure(format, null, null, 0)
        decoder.start()

        var outBytes = 0L
        var srcIndex = 0L          // number of source frames consumed
        var nextOut = 0.0          // source position of the next 16 kHz sample
        var prev = 0.0             // previous mono source sample
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        wav.outputStream().buffered(1 shl 16).use { out ->
            out.write(ByteArray(44)) // header is patched at the end
            val one = ByteArray(2)
            try {
                while (!outputDone) {
                    if (!inputDone) {
                        val inIndex = decoder.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val input = decoder.getInputBuffer(inIndex)!!
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0) { decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                            else { decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0); extractor.advance() }
                        }
                    }
                    when (val outIndex = decoder.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = decoder.outputFormat
                            if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            isFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outIndex >= 0) {
                            val buf = decoder.getOutputBuffer(outIndex)
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset); buf.limit(info.offset + info.size)
                                val bb = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
                                val ch = max(1, channels)
                                val frames = info.size / ((if (isFloat) 4 else 2) * ch)
                                val step = sampleRate / 16000.0
                                for (n in 0 until frames) {
                                    var sum = 0.0
                                    for (c in 0 until ch) sum += if (isFloat) bb.float * 32768.0 else bb.short.toDouble()
                                    val s = sum / ch
                                    if (srcIndex == 0L) prev = s
                                    // emit every 16 kHz sample that lies between the previous and current source frame
                                    while (nextOut <= srcIndex) {
                                        val frac = (nextOut - (srcIndex - 1)).coerceIn(0.0, 1.0)
                                        val v = (prev * (1.0 - frac) + s * frac).toInt().coerceIn(-32768, 32767)
                                        one[0] = (v and 0xFF).toByte(); one[1] = ((v shr 8) and 0xFF).toByte()
                                        out.write(one); outBytes += 2
                                        nextOut += step
                                    }
                                    prev = s
                                    srcIndex++
                                }
                            }
                            outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            decoder.releaseOutputBuffer(outIndex, false)
                        }
                    }
                }
            } finally { try { decoder.stop() } catch (_: Exception) {}; decoder.release(); extractor.release() }
        }
        require(outBytes > 0) { "Не удалось декодировать аудио" }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)); header.putInt((36 + outBytes).toInt()); header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII)); header.putInt(16); header.putShort(1); header.putShort(1)
        header.putInt(16000); header.putInt(32000); header.putShort(2); header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII)); header.putInt(outBytes.toInt())
        RandomAccessFile(wav, "rw").use { it.seek(0); it.write(header.array()) }
    }

    private fun js(code: String) = runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(code, null) }
    private fun quote(value: String) = value.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "")

    inner class ClipForgeBridge {
        @JavascriptInterface fun modelStatus() = when { !nativeReady -> "Whisper-библиотека не загрузилась"; modelFile?.exists() == true -> "Модель готова (${modelFile!!.length()/1024/1024} МБ)"; else -> "Модель не выбрана" }
        @JavascriptInterface fun modelReady() = nativeReady && modelFile?.exists() == true
        @JavascriptInterface fun chooseWhisperModel() { runOnUiThread { modelPicker.launch(arrayOf("application/octet-stream", "application/x-binary", "*/*")) } }
        @JavascriptInterface fun chooseVideoForWhisper() { runOnUiThread { videoPicker.launch(arrayOf("video/*")) } }
        @JavascriptInterface fun transcribeWavBase64(data: String) {
            val model = modelFile
            if (!nativeReady || model == null || !model.exists()) { js("window.onWhisperResult && window.onWhisperResult(false,'Сначала выбери модель Whisper')"); return }
            worker.execute {
                val wav = File(cacheDir, "clipforge_input.wav")
                try { wav.writeBytes(Base64.decode(data, Base64.DEFAULT)); val result = transcribeWavNative(model.absolutePath, wav.absolutePath); js("window.onWhisperResult && window.onWhisperResult(${!result.startsWith("ERROR:")},'${quote(result)}')") }
                catch (e: Exception) { js("window.onWhisperResult && window.onWhisperResult(false,'${quote(e.message ?: "ошибка распознавания")}')") }
                finally { wav.delete() }
            }
        }
        @JavascriptInterface fun hasVideo() = lastVideoUri != null
        @JavascriptInterface fun exportClip(startMs: Long, endMs: Long, srt: String) {
            val v = lastVideoUri
            if (v == null) { js("window.onClipExportResult && window.onClipExportResult(false,'Сначала выбери видео для распознавания')"); return }
            if (endMs <= startMs) { js("window.onClipExportResult && window.onClipExportResult(false,'Неверный интервал')"); return }
            js("window.onClipExportResult && window.onClipExportResult(null,'Обрабатываю видео, это может занять несколько минут…')")
            runOnUiThread {
                SubtitleExport.run(this@MainActivity, v, startMs, endMs, srt) { ok, msg ->
                    js("window.onClipExportResult && window.onClipExportResult($ok,'${quote(msg)}')")
                }
            }
        }
        @JavascriptInterface fun showMessage(message: String) { runOnUiThread { Toast.makeText(this@MainActivity, message.take(180), Toast.LENGTH_SHORT).show() } }
    }
    override fun onDestroy() { worker.shutdown(); super.onDestroy() }
    @Deprecated("Deprecated in Java") override fun onBackPressed() { if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed() }
}
