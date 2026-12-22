// The shielded part of a transfer, up to what the Rust library's `draftTransfer` takes: the coins a transfer may spend,
// the ones it spends for an amount, and each one's path to the root of the wallet's last sync. Ported from the web
// wallet's `src/send/shielded.ts` (`spendable`, `chooseCoins`, `coinPath`; `umbra-web-client` 3ba6dfb). The rest of
// that file (`shieldedTransfer`, `inputOf`: the inputs, the payment and the change) is the Rust library's
// `draftTransfer`, which builds them with the ledger crate.
//
// - **A coin's path** comes from what the sync holds, with no request: the last manifest (its root, its `openRoot`, the
//   tree's size), the full groups' roots of `file/paths`, and the coin's group record. It must lead to that manifest's
//   root, or the coin is not spent.
// - Everything here is public: a coin's position, value and path, the root. The coin secret key stays in the Rust
//   library's `WalletKeys`.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/ShieldedSpend.swift`.

package umbra.wallet

import umbra.client.Bytes
import umbra.client.GroupRoots
import umbra.client.MerklePath
import umbra.client.PathOptions
import umbra.client.groupSize
import umbra.client.groupsOf
import umbra.client.merklePath
import umbra.client.nodeBytes

/**
 * A coin with a position and a value in base units (decimal): what `chooseCoins` reads. The wallet's coins and the
 * screens' coin rows both are: Kotlin cannot add the interface to `WalletCoin` and `CoinView` from here (the Swift's
 * `extension WalletCoin: ValuedCoin {}`), so `chooseCoins` takes each of them in an overload of its own.
 */
interface ValuedCoin {
    val position: Long

    /** Base units, decimal. */
    val value: String
}

/**
 * The coins of `type` (hex) a transfer may spend once synced: unspent, not in a transfer already sent. A coin whose path
 * waits for a sync is among them: the wallet syncs the coins it chooses before the draft (`coinNotSynced`, Decision 8 of
 * spec 00105), so the wait is no reason to leave one out. The web wallet's `spendable`.
 */
fun spendable(wallet: ShieldedWallet, type: String): List<WalletCoin> =
    wallet.state.coins.filter { it.type == type && !it.isSpent && it.sentIn == null }

/**
 * Why a coin is not synced, or null when it is: synced, its path leads to the root of the last sync (its `pathHeight` is
 * that sync's height) and its group's record is held as `coinPath` takes it (a full group, or the open group read at that
 * height; a record whose answer failed its check is dropped). A draft spends only synced coins. The web wallet's
 * `coinNotSynced`.
 */
fun coinNotSynced(wallet: ShieldedWallet, coin: WalletCoin): String? {
    val height = wallet.state.manifest?.height ?: return "the wallet has not synced yet"
    val pathHeight = coin.pathHeight ?: return "its group was not read yet"
    if (pathHeight != height) return "its path leads to the root of height $pathHeight, not to the last sync's ($height)"
    val held = wallet.groups[coin.position / groupSize] ?: return "its group's record was dropped: an answer failed its check"
    if (!held.full && held.height != height) return "its group was read while filling, at height ${held.height}"
    return null
}

/**
 * The coins that pay `amount` (base units, decimal): the smallest one that holds it, or, when none does, the largest
 * first until they do (each input is one proof). Coins of the same value are taken by position, lowest first. Throws,
 * as the web wallet's `chooseCoins`, for an amount that is not positive or that the coins do not hold.
 */
fun <Coin : ValuedCoin> chooseCoins(coins: List<Coin>, amount: String): List<Coin> =
    choose(coins, amount, position = { it.position }, value = { it.value })

/** `chooseCoins` of the wallet's coins. */
@JvmName("chooseWalletCoins")
fun chooseCoins(coins: List<WalletCoin>, amount: String): List<WalletCoin> =
    choose(coins, amount, position = { it.position }, value = { it.value })

/** `chooseCoins` of the screens' coin rows. */
@JvmName("chooseCoinViews")
fun chooseCoins(coins: List<CoinView>, amount: String): List<CoinView> =
    choose(coins, amount, position = { it.position }, value = { it.value })

private fun <Coin> choose(coins: List<Coin>, amount: String, position: (Coin) -> Long, value: (Coin) -> String): List<Coin> {
    if (!isDecimal(amount) || compareDecimal(amount, "0") <= 0) throw WalletError("the amount must be positive")
    val byValue = coins.sortedWith { a, b ->
        val c = compareDecimal(value(a), value(b))
        if (c != 0) c else position(a).compareTo(position(b))
    }
    byValue.firstOrNull { compareDecimal(value(it), amount) >= 0 }?.let { return listOf(it) }
    val chosen = ArrayList<Coin>()
    var sum = "0"
    for (coin in byValue.asReversed()) {
        chosen.add(coin)
        sum = addDecimal(sum, value(coin))
        if (compareDecimal(sum, amount) >= 0) return chosen.toList()
    }
    throw WalletError("the coins that can be spent now hold $sum, less than $amount")
}

/**
 * A coin's path to the root of the wallet's last sync, from what that sync holds: the manifest's roots and size, the
 * full groups' roots, and the coin's group record (which must hold the coin's commitment in its slot). The web
 * wallet's `coinPath`.
 */
fun coinPath(wallet: ShieldedWallet, coin: WalletCoin): MerklePath {
    val m = wallet.state.manifest
    val paths = m?.names?.get("paths")
    val root = paths?.root
    val openRoot = paths?.openRoot
    if (m == null || root == null || openRoot == null) throw WalletError("the wallet holds no manifest with the paths: sync first")
    val size = m.groupsOf("paths").treeSize
    if (coin.position >= size) throw WalletError("the coin at position ${coin.position} is past the tree of the last sync")
    val group = coin.position / groupSize
    val held = wallet.groups[group] ?: throw WalletError("the wallet has not read the group of position ${coin.position} yet: sync again")
    if (!held.full && held.height != m.height) {
        throw WalletError("the group of position ${coin.position} was read while filling, at height ${held.height}: sync again")
    }
    val slot = (coin.position % groupSize).toInt()
    val record = held.record
    val commitment = Bytes.fromHex(coin.commitment, length = 32)
    if (record.size != groupSize * nodeBytes || !record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes).contentEquals(commitment)) {
        throw WalletError("the group's slot does not hold the coin's commitment")
    }
    val roots = GroupRoots(size = size, closedRoots = wallet.roots, openRoot = Bytes.fromHex(openRoot, length = 32))
    return merklePath(
        RustTreeHash(), roots = roots, position = coin.position, record = record,
        options = PathOptions(expectedRoot = Bytes.fromHex(root, length = 32), memo = wallet.memo(), tree = wallet.tree),
    )
}

/** Whether `text` is a non-negative decimal integer, digits only. */
internal fun isDecimal(text: String): Boolean = text.isNotEmpty() && text.all { it in '0'..'9' }
