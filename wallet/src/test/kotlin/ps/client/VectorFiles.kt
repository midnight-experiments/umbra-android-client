// UmbraDB's client vectors for the tests on the JVM: read from the folder the system property `umbradb.vectors` names
// (`vendor/umbradb/test/private-sync/vectors/`, set in wallet/build.gradle.kts).
package ps.client

import java.io.File

object VectorFiles {
    private val root = File(System.getProperty("umbradb.vectors") ?: error("the system property umbradb.vectors is not set"))

    fun bytes(path: String): ByteArray = File(root, path).readBytes()
}
