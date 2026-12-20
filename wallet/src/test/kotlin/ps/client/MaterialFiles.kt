// The proving material for the tests on the JVM: the folder the system property `umbra.material` names (the data
// provider's files under their own names; wallet/build.gradle.kts sets it from the environment variable
// UMBRA_MATERIAL). Without it the proof test is skipped.
package ps.client

import java.io.File

object MaterialFiles {
    private val root = System.getProperty("umbra.material")?.takeIf { it.isNotEmpty() }?.let(::File)
    const val how = "set UMBRA_MATERIAL to a folder of the 12 files"
    const val platform = "jvm-host"

    fun available() = root != null

    fun bytes(name: String): ByteArray = File(root, name).readBytes()

    /// The process's peak resident memory, from /proc where there is one; -1 on macOS.
    fun peakResidentKiB(): Long = -1
}
