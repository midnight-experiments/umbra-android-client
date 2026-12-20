// The Rust library's Dust functions the wallet calls (`dustFirstNonce`, `dustCommitment`, `dustNullifier`,
// `successorDustUtxo`, `updatedValue`, `dustGenerationValue`), under names of their own, and the bindings' Dust records
// under names that the client library does not use: the client library has a `DustParameters` of its own (the
// manifest's, as decimal strings). Field elements are 32 bytes little-endian, values in specks or stars decimal strings,
// times seconds since 1970 (the ledger package keeps whole seconds of a `Date`, its milliseconds dropped).
// Ported from the iOS wallet's `Sources/UmbraWallet/RustDust.swift`.

package umbra.wallet

import uniffi.ps_client.WalletKeys
import uniffi.ps_client.dustCommitment as commitmentOf
import uniffi.ps_client.dustFirstNonce as firstNonceOf
import uniffi.ps_client.dustGenerationValue as generationOf
import uniffi.ps_client.dustNullifier as nullifierOf
import uniffi.ps_client.successorDustUtxo as successorOf
import uniffi.ps_client.updatedValue as valueOf

/** The bindings' Dust parameters, as the ledger takes them. */
typealias LedgerDustParameters = uniffi.ps_client.DustParameters

/** The bindings' Dust output with its tree position: the ledger's `QualifiedDustOutput`. */
typealias LedgerDustOutput = uniffi.ps_client.QualifiedDustOutput

/** The bindings' generation record of a Night output: the ledger's `DustGenerationInfo`. */
typealias LedgerGenerationInfo = uniffi.ps_client.DustGenerationInfo

internal object RustDust {
    /** The nonce of the first Dust coin of a Night output for `owner`, 32 bytes little-endian. */
    fun firstNonce(backingNight: ByteArray, owner: ByteArray): ByteArray = firstNonceOf(backingNight = backingNight, owner = owner)

    /** A Dust output's commitment, 32 bytes little-endian. */
    fun commitment(output: LedgerDustOutput): ByteArray = commitmentOf(output = output)

    /** The nullifier a spend of the output publishes, with the wallet's Dust secret key; 32 bytes little-endian. */
    fun nullifier(output: LedgerDustOutput, keys: WalletKeys): ByteArray = nullifierOf(output = output, keys = keys)

    /**
     * The output a spend of `output` makes: declared at `now` (seconds), paying `fee` specks, its commitment at
     * `position` of the tree.
     */
    fun successor(
        output: LedgerDustOutput,
        now: ULong,
        fee: String,
        position: ULong,
        generation: LedgerGenerationInfo,
        keys: WalletKeys,
        parameters: LedgerDustParameters,
    ): LedgerDustOutput = successorOf(
        output = output, now = now, subtractFee = fee, newCommitmentIndex = position, generationInfo = generation, keys = keys,
        dustParameters = parameters,
    )

    /** What an output made at `ctime` with `initialValue` specks is worth at `now` (seconds), in specks. */
    fun updatedValue(ctime: ULong, initialValue: String, generation: LedgerGenerationInfo, now: ULong, parameters: LedgerDustParameters): String =
        valueOf(ctime = ctime, initialValue = initialValue, generationInfo = generation, now = now, dustParameters = parameters)

    /** What the generation tree's position of a Night output stores, 32 bytes. */
    fun generationValue(generation: LedgerGenerationInfo): ByteArray = generationOf(generationInfo = generation)
}
