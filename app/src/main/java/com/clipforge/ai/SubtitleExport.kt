package com.clipforge.ai

import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.Presentation
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File

data class Cue(val startMs: Long, val endMs: Long, val text: String)

fun parseSrt(srt: String): List<Cue> {
    val re = Regex("(\\d+):(\\d+):(\\d+)[,.](\\d+)\\s*-->\\s*(\\d+):(\\d+):(\\d+)[,.](\\d+)")
    fun ms(h: String, m: String, s: String, f: String) = ((h.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + f.padEnd(3, '0').take(3).toLong()
    val out = ArrayList<Cue>()
    for (block in srt.replace("\r", "").split(Regex("\\n\\s*\\n"))) {
        val lines = block.trim().split("\n")
        val i = lines.indexOfFirst { it.contains("-->") }
        if (i < 0) continue
        val m = re.find(lines[i]) ?: continue
        val g = m.groupValues
        val text = lines.drop(i + 1).joinToString(" ").trim()
        if (text.isNotEmpty()) out.add(Cue(ms(g[1], g[2], g[3], g[4]), ms(g[5], g[6], g[7], g[8]), text))
    }
    return out
}

@OptIn(UnstableApi::class)
private class SubtitleOverlay(private val cues: List<Cue>, private val offsetMs: Long) : TextOverlay() {
    override fun getText(presentationTimeUs: Long): SpannableString {
        val t = presentationTimeUs / 1000 + offsetMs
        val cue = cues.firstOrNull { t >= it.startMs && t < it.endMs }
        val s = SpannableString(cue?.text ?: " ")
        if (cue != null) {
            s.setSpan(ForegroundColorSpan(Color.WHITE), 0, s.length, 0)
            s.setSpan(BackgroundColorSpan(Color.argb(150, 0, 0, 0)), 0, s.length, 0)
            s.setSpan(AbsoluteSizeSpan(46, false), 0, s.length, 0)
            s.setSpan(StyleSpan(Typeface.BOLD), 0, s.length, 0)
        }
        return s
    }
    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
        OverlaySettings.Builder().setBackgroundFrameAnchor(0f, -0.45f).build()
}

object SubtitleExport {
    /** Cuts [startMs, endMs] of [video], crops to 9:16 and burns the cues in. Must be called on the main thread. */
    @OptIn(UnstableApi::class)
    fun run(ctx: Context, video: Uri, startMs: Long, endMs: Long, srt: String, onDone: (Boolean, String) -> Unit) {
        val out = File(ctx.cacheDir, "clipforge_export_${System.currentTimeMillis()}.mp4")
        try {
            val cues = parseSrt(srt)
            val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).setEndPositionMs(endMs).build()
            val item = MediaItem.Builder().setUri(video).setClippingConfiguration(clip).build()
            val effects = ArrayList<Effect>()
            effects.add(Presentation.createForAspectRatio(9f / 16f, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP))
            if (cues.isNotEmpty()) effects.add(OverlayEffect(listOf<TextureOverlay>(SubtitleOverlay(cues, startMs))))
            val edited = EditedMediaItem.Builder(item).setEffects(Effects(emptyList(), effects)).build()
            val transformer = Transformer.Builder(ctx).addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    try { onDone(true, saveToGallery(ctx, out)) } catch (e: Exception) { onDone(false, e.message ?: "не удалось сохранить файл") } finally { out.delete() }
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    out.delete(); onDone(false, exportException.message ?: "ошибка обработки видео")
                }
            }).build()
            transformer.start(edited, out.absolutePath)
        } catch (e: Exception) { out.delete(); onDone(false, e.message ?: "ошибка запуска") }
    }

    private fun saveToGallery(ctx: Context, src: File): String {
        val name = "ClipForge_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ClipForge")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("не удалось создать файл в галерее")
            ctx.contentResolver.openOutputStream(uri).use { o -> requireNotNull(o).let { w -> src.inputStream().use { it.copyTo(w) } } }
            return "Movies/ClipForge/$name"
        }
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ClipForge").apply { mkdirs() }
        src.copyTo(File(dir, name), true)
        return File(dir, name).absolutePath
    }
}
