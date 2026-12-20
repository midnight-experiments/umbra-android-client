// UmbraDB's client vectors on a device or emulator: the test package's assets, which are
// `vendor/umbradb/test/private-sync/vectors/` (wallet/build.gradle.kts).
package ps.client

import androidx.test.platform.app.InstrumentationRegistry

object VectorFiles {
    fun bytes(path: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open(path).use { it.readBytes() }
}
