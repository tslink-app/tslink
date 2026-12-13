package app.tslink.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException

class DriveLogTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(name: String, bytes: Int, modified: Long = 0) =
        tmp.newFile(name).apply { writeBytes(ByteArray(bytes)); setLastModified(modified) }

    @Test fun stoppingLogcatMidReadKeepsWhatWasCopied() {
        val first = "1797166671.488  1914  1920 I tslink  : session up\n".toByteArray()
        val input = object : InputStream() {
            var pos = 0
            override fun read(): Int =
                if (pos < first.size) first[pos++].toInt() else throw InterruptedIOException("read interrupted by close() on another thread")
        }
        val out = tmp.newFile("drive.jsonl")
        DriveLog.copy(input, out)
        assertEquals("session up", JSONObject(out.readLines().single()).getString("msg"))
    }

    @Test fun logLineBecomesJson() {
        val o = JSONObject(DriveLog.jsonLine("1797166671.488  1914  1920 I tslink  : session up: 9.9.0.2:4433")!!)
        assertEquals(1797166671488L, o.getLong("t"))
        assertEquals("I", o.getString("lvl"))
        assertEquals("tslink", o.getString("tag"))
        assertEquals("session up: 9.9.0.2:4433", o.getString("msg"))
    }

    @Test fun perfAndPhoneLinesKeepTheirNumbersAsJson() {
        val perf = JSONObject(DriveLog.jsonLine("""1797166671.488  1914  1920 I tslink-core: tslink_core::server: perf {"rtt":9.4,"fps_max":30}""")!!)
        assertEquals(30, perf.getJSONObject("perf").getInt("fps_max"))
        val phone = JSONObject(DriveLog.jsonLine("""1797166671.488  1914  1920 I tslink  : phone {"t":"phone","bat":76}""")!!)
        assertEquals(76, phone.getJSONObject("phone").getInt("bat"))
    }

    @Test fun brokenPayloadStaysAPlainLine() {
        val o = JSONObject(DriveLog.jsonLine("1797166671.488  1914  1920 W tslink  : perf {oops")!!)
        assertEquals("perf {oops", o.getString("msg"))
    }

    @Test fun logcatHeadersAreSkipped() {
        assertNull(DriveLog.jsonLine("--------- beginning of main"))
    }

    @Test fun aRestartWithin20sContinuesTheLastDrive() {
        val old = file("drive-20261213-090000.jsonl", 10, modified = 1_000_000)
        val last = file("drive-20261213-130000.jsonl", 10, modified = 2_000_000)
        assertEquals(last, DriveLog.continuing(listOf(old, last), 2_000_000 + 19_000))
        assertNull(DriveLog.continuing(listOf(old, last), 2_000_000 + 21_000))
        assertNull(DriveLog.continuing(emptyList(), 0))
    }

    @Test fun oldestDrivesGoFirstWhenOverBudget() {
        val a = file("drive-20261201-080000.jsonl", 400)
        val b = file("drive-20261205-080000.jsonl", 400)
        val c = file("drive-20261210-080000.jsonl", 400)
        assertEquals(listOf(b, a), DriveLog.prune(listOf(a, b, c), 500))
        assertEquals(emptyList<File>(), DriveLog.prune(listOf(a, b, c), 1200))
    }

    @Test fun fileNamesSortByTime() {
        val name = DriveLog.fileName(0)
        assertEquals(true, name.matches(Regex("""drive-\d{8}-\d{6}\.jsonl""")))
    }
}
