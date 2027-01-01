package dev.codexui

import android.os.Looper
import java.io.Writer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Diagnostic replays only. Reading another thread's stack can stall it. */
internal class MainThreadTrace {
    private class Sample(val start: Long, val end: Long, val stack: Array<StackTraceElement>)

    private val main = Looper.getMainLooper().thread
    private val samples = ArrayList<Sample>()
    private val done = CountDownLatch(1)
    private var worker: Thread? = null

    fun start(origin: Long) {
        worker = thread(name = "D23-main-sampler", isDaemon = true) {
            while (samples.size < 512 && !done.await(2, TimeUnit.MILLISECONDS)) {
                // The VM may pause for a safepoint. Keep both bounds, not
                // an invented instant in the middle of the capture.
                val start = System.nanoTime() - origin
                val stack = main.stackTrace
                samples.add(Sample(start, System.nanoTime() - origin, stack))
            }
        }
    }

    fun stop() = done.countDown()

    fun writeTo(out: Writer) {
        val sampler = checkNotNull(worker)
        sampler.join(5_000)
        check(!sampler.isAlive) { "Main thread sampler did not stop" }
        // Serialize only class/method names, after the measured window.
        for (sample in samples) {
            val calls = sample.stack.joinToString(";") { "${it.className}.${it.methodName}" }
            out.appendLine("stack=${sample.start},${sample.end} ${calls.ifEmpty { "-" }}")
        }
    }
}
