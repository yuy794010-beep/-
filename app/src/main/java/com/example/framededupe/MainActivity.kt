package com.example.framededupe

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.FrameDropEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File

class MainActivity : Activity() {
    private var uri: Uri? = null
    @Volatile private var running = false
    @Volatile private var exporting = false
    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val thumbs = ArrayList<Bitmap>()
    private lateinit var pick: Button
    private lateinit var start: Button
    private lateinit var exportBtn: Button
    private lateinit var status: TextView
    private lateinit var intLabel: TextView
    private lateinit var thLabel: TextView
    private lateinit var dropLabel: TextView
    private lateinit var sbInt: SeekBar
    private lateinit var sbTh: SeekBar
    private lateinit var sbDrop: SeekBar
    private lateinit var adapter: BaseAdapter

    private val START_TXT = "开始处理（导出图片）"
    private val EXPORT_TXT = "导出视频（保留声音，按间隔丢帧）"

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun SeekBar.onChange(f: () -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) = f()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private fun refreshLabels() {
        intLabel.text = "抽帧间隔：%.1f 秒".format((sbInt.progress + 1) / 10.0)
        thLabel.text = "相似度阈值：${sbTh.progress}（越大去掉越多，0 只去完全相同）"
        dropLabel.text = "视频丢帧：约每 ${sbDrop.progress + 2} 帧丢 1 帧（数字越小丢得越多）"
    }

    private fun idle() {
        pick.isEnabled = true
        start.isEnabled = uri != null
        exportBtn.isEnabled = uri != null
        start.text = START_TXT
        exportBtn.text = EXPORT_TXT
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        pick = Button(this).apply { text = "选择视频"; setOnClickListener { pickVideo() } }
        intLabel = TextView(this)
        sbInt = SeekBar(this).apply { max = 49; progress = 9; onChange { refreshLabels() } }
        thLabel = TextView(this)
        sbTh = SeekBar(this).apply { max = 24; progress = 8; onChange { refreshLabels() } }
        start = Button(this).apply {
            text = START_TXT; isEnabled = false
            setOnClickListener { if (running) running = false else startJob() }
        }
        dropLabel = TextView(this).apply { setPadding(0, dp(8), 0, 0) }
        sbDrop = SeekBar(this).apply { max = 18; progress = 8; onChange { refreshLabels() } }
        exportBtn = Button(this).apply {
            text = EXPORT_TXT; isEnabled = false
            setOnClickListener {
                if (exporting) {
                    exporting = false
                    transformer?.cancel()
                    status.text = "已取消导出"
                    idle()
                } else exportVideo()
            }
        }
        status = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)) }

        val size = (resources.displayMetrics.widthPixels - dp(40)) / 3
        adapter = object : BaseAdapter() {
            override fun getCount() = thumbs.size
            override fun getItem(i: Int) = thumbs[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val iv = (v as? ImageView) ?: ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = AbsListView.LayoutParams(size, size)
                }
                iv.setImageBitmap(thumbs[i])
                return iv
            }
        }
        val grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(4); verticalSpacing = dp(4)
            adapter = this@MainActivity.adapter
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        listOf(pick, intLabel, sbInt, thLabel, sbTh, start, dropLabel, sbDrop, exportBtn, status, grid)
            .forEach { root.addView(it) }
        setContentView(root)
        refreshLabels()
    }

    private fun pickVideo() {
        startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "video/*"; addCategory(Intent.CATEGORY_OPENABLE)
        }, 1)
    }

    override fun onActivityResult(req: Int, res: Int, d: Intent?) {
        super.onActivityResult(req, res, d)
        if (req == 1 && res == RESULT_OK && d?.data != null) {
            uri = d.data
            pick.text = "已选择视频，点击可更换"
            status.text = "准备就绪"
            idle()
        }
    }

    // ---------- 导出视频：保留声音，按间隔丢帧 ----------
    private fun exportVideo() {
        val u = uri ?: return
        val n = sbDrop.progress + 2
        var fps = 30f
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, u)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toFloat() ?: 0f
            val fc = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toFloat() ?: 0f
            if (dur > 0f && fc > 0f) fps = fc / (dur / 1000f)
        } catch (e: Exception) {
        } finally {
            r.release()
        }
        val target = fps * (n - 1) / n
        val outFile = File(cacheDir, "dedupe_${System.currentTimeMillis()}.mp4")
        val item = EditedMediaItem.Builder(MediaItem.fromUri(u))
            .setEffects(
                Effects(
                    emptyList<AudioProcessor>(),
                    listOf<Effect>(FrameDropEffect.createDefaultFrameDropEffect(target))
                )
            )
            .build()

        pick.isEnabled = false
        start.isEnabled = false
        exportBtn.text = "取消导出"
        val t = Transformer.Builder(this)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    finishExport(outFile)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    exporting = false
                    status.text = "导出失败：${exportException.message}"
                    idle()
                }
            }).build()
        transformer = t
        exporting = true
        status.text = "导出中…帧率约 %.1f → %.1f".format(fps, target)
        t.start(item, outFile.absolutePath)
        handler.post(object : Runnable {
            override fun run() {
                if (!exporting) return
                val h = ProgressHolder()
                if (t.getProgress(h) != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    status.text = "导出中 ${h.progress}%"
                }
                handler.postDelayed(this, 500)
            }
        })
    }

    private fun finishExport(f: File) {
        exporting = false
        status.text = "导出完成，正在保存到相册…"
        Thread {
            var msg: String
            try {
                val v = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, f.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/FrameDedupe")
                }
                val out = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)
                if (out == null) {
                    msg = "保存失败"
                } else {
                    contentResolver.openOutputStream(out)?.use { o -> f.inputStream().use { it.copyTo(o) } }
                    msg = "完成：已保存到相册 Movies/FrameDedupe/${f.name}"
                }
            } catch (e: Exception) {
                msg = "保存出错：${e.message}"
            }
            f.delete()
            runOnUiThread { status.text = msg; idle() }
        }.start()
    }

    // ---------- 导出图片：抽帧并去重 ----------
    private fun startJob() {
        val u = uri ?: return
        val stepMs = (sbInt.progress + 1) * 100L
        val th = sbTh.progress
        running = true
        start.text = "停止"; pick.isEnabled = false; exportBtn.isEnabled = false
        thumbs.clear(); adapter.notifyDataSetChanged()
        Thread {
            val r = MediaMetadataRetriever()
            var seen = 0; var kept = 0
            var msg = ""
            try {
                r.setDataSource(this, u)
                val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
                val hashes = ArrayList<Long>()
                val folder = "FrameDedupe/" + System.currentTimeMillis()
                var t = 0L
                while (t <= durMs && running && seen < 1000) {
                    val bmp = r.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                    if (bmp != null) {
                        seen++
                        val h = dhash(bmp)
                        if (hashes.none { java.lang.Long.bitCount(it xor h) <= th }) {
                            hashes.add(h); kept++
                            save(bmp, folder, t)
                            val tb = Bitmap.createScaledBitmap(bmp, 200, maxOf(1, 200 * bmp.height / bmp.width), true)
                            runOnUiThread { thumbs.add(tb); adapter.notifyDataSetChanged() }
                        }
                    }
                    val s2 = seen; val k2 = kept
                    runOnUiThread { status.text = "已抽取 $s2 帧，保留 $k2，去重 ${s2 - k2}" }
                    t += stepMs
                }
                msg = "完成：抽取 $seen 帧，保留 $kept，去重 ${seen - kept}。已保存到相册 Pictures/$folder"
            } catch (e: Exception) {
                msg = "出错：${e.message}"
            } finally {
                r.release()
                running = false
                runOnUiThread { status.text = msg; idle() }
            }
        }.start()
    }

    private fun gray(p: Int) = (((p shr 16) and 255) * 299 + ((p shr 8) and 255) * 587 + (p and 255) * 114) / 1000

    private fun dhash(b: Bitmap): Long {
        val mid = Bitmap.createScaledBitmap(b, 72, 64, true)
        val s = Bitmap.createScaledBitmap(mid, 9, 8, true)
        var h = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            h = h shl 1
            if (gray(s.getPixel(x, y)) > gray(s.getPixel(x + 1, y))) h = h or 1L
        }
        return h
    }

    private fun save(b: Bitmap, folder: String, tMs: Long) {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "frame_%08d.jpg".format(tMs))
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$folder")
        }
        val out = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return
        contentResolver.openOutputStream(out)?.use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    }
}
