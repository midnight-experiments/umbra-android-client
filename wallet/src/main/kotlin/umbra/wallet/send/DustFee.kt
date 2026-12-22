// The fee of a transfer, paid with the wallet's Dust coins, up to what the Rust library's drafts take: each chain that
// can pay now and the public data its spend needs. Ported from the web wallet's `src/send/dust.ts` (`umbra-web-client`
// 3ba6dfb): the chains that can pay are `feeChains` (in `Wallet.kt`, ported with the sync); what `dustLocalState`
// builds a chain's one-use local state from is gathered here. Which chains pay, as midnight-wallet chooses them (spec
// 00105, F1), their local states, the spends and the fee's passes (`dustLocalState`, `payFeeWithDust`) are the Rust
// library's drafts (`draftTransfer`, `draftUnshieldedTransfer`, `draftDappFee`).
//
// - **The coin**: a chain's last coin, with its path in the Dust commitment tree and its Night record's path in the
//   generation tree, both read and checked by the wallet's last sync at one height of `mod-dust`.
// - **The roots**: that height's, from the manifest (`paths.root`, `generation-paths.root`); the library refuses paths
//   that do not lead to them.
// - **The declared time**: that height's block time. The ledger takes the spend while that time is within
//   `dustGracePeriodSeconds` of the block that holds it.
// Everything here is public; the Dust secret key stays in the Rust library's `WalletKeys`.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/DustFee.swift`.

package umbra.wallet

import umbra.client.Bytes
import uniffi.ps_client.DustFee
import uniffi.ps_client.WalletKeys

/**
 * What a draft takes of the chain `from`, one of those that can pay: its last coin, its Night record and index, both its
 * paths and the roots they lead to, the height and block time they were read at, and the Dust parameters of that
 * height. The inputs of the web wallet's `dustLocalState(ledger, keys, wallet, from.chain)` and of a spend of
 * `payFeeWithDust`.
 */
fun dustFee(keys: WalletKeys, wallet: DustWallet, from: FeeChain): DustFee {
    val m = wallet.state.manifest
    val owner = keys.dustPublicKey()
    if (m == null || owner == null) throw WalletError("the wallet holds no Dust key or no Dust sync")
    val chain = from.chain
    val commitmentPath = chain.commitmentPath
    val generationPath = chain.generationPath
    if (commitmentPath == null || generationPath == null) throw WalletError("the chain's paths were not read: sync again")
    val commitmentRoot = m.names["paths"]?.root
    val generationRoot = m.names["generation-paths"]?.root
    if (commitmentRoot == null || generationRoot == null) throw WalletError("the wallet's last Dust sync holds no roots of the Dust trees")
    return DustFee(
        coin = qualified(chain.last, owner = owner), generationInfo = generationInfo(owner = owner, record = chain.record),
        generationIndex = chain.index.toULong(), commitmentSiblings = commitmentPath.map { it.copyOf() },
        generationSiblings = generationPath.map { it.copyOf() }, commitmentRoot = Bytes.fromHex(commitmentRoot, length = 32),
        generationRoot = Bytes.fromHex(generationRoot, length = 32), height = from.height.toULong(), blockTime = from.ctime,
        parameters = dustParameters(m),
    )
}

/** What the drafts take of every chain in `pool` (`feeChains`), in its order: the chains the library chooses among. */
fun dustFees(keys: WalletKeys, wallet: DustWallet, pool: List<FeeChain>): List<DustFee> = pool.map { dustFee(keys = keys, wallet = wallet, from = it) }
