// The two synthetic test transactions Details' Prover section proves ("Prove the test transactions"), so the prover can
// be tried and timed on a device with no wallet and no coin: a Zswap transfer (one coin spent, a payment and the change:
// three proofs) and a Dust spend that pays its own fee (one proof). They are project 00068's phase 1 baseline
// (`baseline/transactions/`, made by `make-transactions.mjs` with `@midnightntwrk/ledger-v9` 1.0.2 from made-up keys
// and fixed seeds), the same bytes as the Rust library's `mobile/tests/prove/`, kept as Java resources under
// `umbra/wallet/TestTransactions/`:
//
//   zswap-transfer.unproven.bin   2,204 bytes   SHA-256 48c40b14c1246c36e58b805b7d6ba452bd38b9ade75ce9440ad1d6b054ee1f39
//   dust-spend.unproven.bin       1,393 bytes   SHA-256 116d1d73768b1b77645531469ea51d516cbbfd48e99bcca6175e779706ea7d92
//
// **They are public**: no wallet's key is in them, so unlike a transfer's they may be kept, and the proved result of
// each may be written to a file for a verifier outside the app. A proved test transaction is valid only against its own
// synthetic ledger state, which no network holds: it cannot be submitted anywhere.
// Ported from the iOS wallet's `Sources/UmbraWallet/Prover/TestTransactions.swift`.

package umbra.wallet

import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One of the synthetic test transactions (see the file's description). */
class TestTransaction(kind: String) : UnprovedTransaction {
    /** A test transaction of `kinds`: its file's name without the extension, and what it is, in words. */
    data class Kind(val kind: String, val label: String)

    companion object {
        val kinds: List<Kind> = listOf(
            Kind("zswap-transfer", "the test Zswap transfer (3 proofs)"),
            Kind("dust-spend", "the test Dust spend (1 proof)"),
        )

        private fun resource(kind: String): ByteArray? = try {
            TestTransaction::class.java.getResourceAsStream("/umbra/wallet/TestTransactions/$kind.unproven.bin")?.use { it.readBytes() }
        } catch (e: IOException) {
            null
        }
    }

    private val lock = ReentrantLock()

    /** The file's name without its extension: `zswap-transfer` or `dust-spend`. */
    val kind: String

    /** What it is, in words. */
    val label: String

    private var bytes: ByteArray

    /** The test transaction `kind`, read from the library's resources. */
    init {
        val label = kinds.firstOrNull { it.kind == kind }?.label
        val bytes = label?.let { resource(kind) }
        if (label == null || bytes == null) throw WalletError("no test transaction $kind")
        this.kind = kind
        this.label = label
        this.bytes = bytes
    }

    override fun <T> withTransaction(body: (ByteArray) -> T): T = lock.withLock {
        if (bytes.isEmpty()) throw WalletError("the test transaction was cleared")
        body(bytes)
    }

    override fun clear() {
        lock.withLock { bytes = ByteArray(0) }
    }
}
