package app.tslink.engine

import android.system.Os
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

object DriveLog {
    val DIR = File("/data/local/tmp/tslink/drives")
    val TAGS = listOf("tslink", "tslink-core", "tslink-auto", "tslink-link", "tslink-notif")
    const val TOTAL_BYTES = 50L shl 20
    const val FILE_BYTES = 20L shl 20
    const val CONTINUE_MS = 20_000L

    private var logcat: Process? = null

    @Synchronized
    fun start() {
        if (logcat != null) return
        try {
            DIR.mkdirs()
            privateTo(DIR.parentFile!!, 0b111_000_000)
            privateTo(DIR, 0b111_000_000)
            val now = System.currentTimeMillis()
            val files = DIR.listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty().toList()
            val file = continuing(files, now) ?: File(DIR, fileName(now))
            prune(files - file, TOTAL_BYTES - FILE_BYTES).forEach { it.delete() }
            file.createNewFile()
            privateTo(file, 0b110_000_000)
            val p = ProcessBuilder(listOf("logcat", "-v", "epoch", "-T", "1", "-s") + TAGS).redirectErrorStream(true).start()
            logcat = p
            thread(name = "drive-log", isDaemon = true) { copy(p.inputStream, file) }
            Log.i(TAG, "drive log: ${file.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "drive log: $t")
        }
    }

    @Synchronized
    fun stop() {
        logcat?.destroy()
        logcat = null
    }

    fun latest(): File? = DIR.listFiles { f -> f.name.endsWith(".jsonl") }?.maxByOrNull { it.name }

    fun zipAll(): File? {
        val files = DIR.listFiles { f -> f.name.endsWith(".jsonl") }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) return null
        val zip = File(DIR.parentFile, "drives.zip")
        zip.delete()
        zip.createNewFile()
        privateTo(zip, 0b110_000_000)
        ZipOutputStream(FileOutputStream(zip)).use { out ->
            for (f in files) {
                out.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }

    private fun privateTo(f: File, mode: Int) = Os.chmod(f.path, mode)

    fun copy(input: InputStream, file: File) = try {
        copyLines(input, file)
    } catch (_: IOException) {
    }

    private fun copyLines(input: InputStream, file: File) {
        var written = file.length()
        FileOutputStream(file, true).bufferedWriter().use { out ->
            input.bufferedReader().forEachLine { line ->
                val json = jsonLine(line) ?: return@forEachLine
                if (written >= FILE_BYTES) return@forEachLine
                val text = if (written + json.length + 1 >= FILE_BYTES) {
                    JSONObject().put("t", System.currentTimeMillis()).put("note", "drive log full").toString()
                } else {
                    json
                }
                out.write(text)
                out.write("\n")
                out.flush()
                written += text.length + 1
            }
        }
    }

    private val LINE = Regex("""^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+([VDIWEF])\s+(\S+?)\s*:\s?(.*)$""")
    private val PAYLOAD = Regex("""(?:^|: )(perf|phone) (\{.*\})$""")

    fun jsonLine(line: String): String? {
        val m = LINE.matchEntire(line) ?: return null
        val (sec, ms, lvl, tag, msg) = m.destructured
        val o = JSONObject().put("t", sec.toLong() * 1000 + ms.toLong())
        val payload = PAYLOAD.find(msg)?.let { p -> runCatching { p.groupValues[1] to JSONObject(p.groupValues[2]) }.getOrNull() }
        if (payload != null) return o.put(payload.first, payload.second).toString()
        return o.put("lvl", lvl).put("tag", tag).put("msg", msg).toString()
    }

    fun continuing(files: List<File>, nowMs: Long): File? =
        files.maxByOrNull { it.name }?.takeIf { nowMs - it.lastModified() in 0 until CONTINUE_MS }

    fun prune(files: List<File>, budget: Long): List<File> {
        var total = 0L
        return files.sortedByDescending { it.name }.filter { f ->
            total += f.length()
            total > budget
        }
    }

    fun fileName(nowMs: Long): String =
        "drive-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs)) + ".jsonl"
}
