package app.tslink.engine

import kotlin.math.ceil
import kotlin.math.floor

/** How much fits on the car display for an app (hold menu): the short side in dp. */
enum class AppSize(val shortDp: Int) { NORMAL(600), COMPACT(640) }

/**
 * The car display's logical size. It always has the phone's density: some apps
 * (React Native) size themselves with it whatever display they are on. For a
 * tablet layout it then needs more logical pixels than the stream has, and
 * Android scales them down. 600 dp is the narrowest side at which Android
 * treats it as a tablet and lets portrait-locked apps fill it.
 */
object CarSize {
    const val MAX_OVERRIDES = 64
    /** Size changes reconfigure every app on the display: at most this often (the guard applies the latest). */
    const val MIN_CHANGE_MS = 1_000L
    /** Android clamps a forced size to this many times the display's longest side. */
    private const val MAX_SCALE = 3.0
    /** Each app's buffers grow with the logical size. */
    private const val MAX_LONG_SIDE = 4096
    private val VALID_PKG = Regex("^[A-Za-z0-9_.]{1,128}$")

    /**
     * Logical (w, h) for a [w]x[h] stream: even, same shape, never smaller than
     * the stream. A very small or wide pane gets as much as Android accepts.
     */
    fun logical(w: Int, h: Int, phoneDpi: Int, size: AppSize): Pair<Int, Int> {
        val short = minOf(w, h)
        val long = maxOf(w, h)
        val needed = ceil(size.shortDp * phoneDpi / 160.0).toInt()
        if (needed <= short) return w to h
        val wanted = needed.toDouble() / short
        val limit = minOf(MAX_SCALE, MAX_LONG_SIDE.toDouble() / long)
        if (limit < wanted) return evenDown(w * limit) to evenDown(h * limit)
        fun up(side: Int) = if (side == short) evenUp(needed.toDouble()) else evenUp(side * wanted)
        return up(w) to up(h)
    }

    private fun evenUp(v: Double) = ceil(v / 2).toInt() * 2

    private fun evenDown(v: Double) = floor(v / 2).toInt() * 2

    /** A coordinate on the stream as one on the display, always on it. */
    fun toLogical(v: Float, stream: Int, logical: Int): Float {
        val mapped = v * logical / stream
        return if (mapped.isNaN()) 0f else mapped.coerceIn(0f, (logical - 1).toFloat())
    }

    fun mayChange(lastChange: Long?, now: Long) = lastChange == null || now - lastChange >= MIN_CHANGE_MS

    /**
     * The apps that decide the size: one just launched (it isn't visible yet
     * while it starts), else what is visible.
     */
    fun frontPackages(visible: List<String>, launching: String?, launchAgeMs: Long, graceMs: Long): List<String> =
        if (launching != null && launchAgeMs < graceMs) listOf(launching) else visible

    /** Compact if any front app asks for it (a dialog over it mustn't resize it); null: nothing in front. */
    fun sizeFor(front: List<String>, overrides: Map<String, AppSize>): AppSize? = when {
        front.isEmpty() -> null
        front.any { overrides[it] == AppSize.COMPACT } -> AppSize.COMPACT
        else -> AppSize.NORMAL
    }

    /** The page's per-app overrides: valid ones only, capped. */
    fun parseSizes(entries: Iterable<Pair<String, String>>): Map<String, AppSize> {
        val out = LinkedHashMap<String, AppSize>()
        for ((pkg, size) in entries) {
            if (out.size == MAX_OVERRIDES) break
            if (VALID_PKG.matches(pkg) && size == "compact") out[pkg] = AppSize.COMPACT
        }
        return out
    }
}
