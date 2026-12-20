// The proving material on a device or emulator: downloaded from the base URL the instrumentation argument `material`
// names (`<material>/<name>`, e.g. a stand-in on the host at http://10.0.2.2:<port>/). Without it the proof test is
// skipped.
package ps.client

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object MaterialFiles {
    private val base: String? = InstrumentationRegistry.getArguments().getString("material")?.trimEnd('/')
    const val how = "pass the instrumentation argument material=<base URL>"
    const val platform = "android"

    fun available() = base != null

    fun bytes(name: String): ByteArray {
        val c = URL("$base/$name").openConnection() as HttpURLConnection
        check(c.responseCode == 200) { "http ${c.responseCode} $name" }
        return c.inputStream.use { it.readBytes() }
    }

    /// The process's peak resident memory (`VmHWM` of /proc/self/status), in KiB.
    fun peakResidentKiB(): Long =
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1
}
