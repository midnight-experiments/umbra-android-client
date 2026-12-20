// The Send form's address book: a fixed list of named shielded addresses, part of the app. The form offers it beside
// the address to send to, and a choice fills that field. Nothing is added, changed or removed in the app: an entry is
// changed here, in its constant.
//
// An entry is offered to a wallet of its network only (the wallet's `network`, the key the form's own address check
// uses: `preprod`, `preview`, `mainnet`, `undeployed`), and never to the wallet whose own shielded address it is (the
// whole address compared). With no entry left, the form shows no button.
//
// The addresses are public: each is what a wallet gives to be paid.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/AddressBook.swift`.

package umbra.wallet

/** A named address of the book. */
data class AddressBookEntry(
    /** What the list shows first. */
    val name: String,
    /** The network the address belongs to: `preprod`, `preview`, `mainnet` or `undeployed`. */
    val network: String,
    /** The whole shielded address, bech32m (`mn_shield-addr_<network>1…`). */
    val address: String,
)

/** The book's entries as given, each address in a constant of its own. */
object AddressBook {
    /** Wallet Alice's Preprod shielded address, as given. */
    const val walletAlice =
        "mn_shield-addr_preprod12kjg9g5m3semj2gwgepst0ly45j6xmkd8q40kuakx3vz2sag8znwetwl5paffs9dl5hy3ut5gxl7tjdxjwcpncqt6wyz0vfz7ul6hgcxvypya"

    /** Wallet Bob's Preprod shielded address, as given. */
    const val walletBob =
        "mn_shield-addr_preprod1kuuqagackcfemrrkannzv0d3t6yr43wkgf7up4dpdg46k823ld2n2qemrs8dzxkz8pcdshh5xhdg2jnm0a2wtdjmmsea20hsw9263vgzuw8t8"

    /** Wallet Charlie's Preprod shielded address, as given. */
    const val walletCharlie =
        "mn_shield-addr_preprod1c634r9jz3tzc49twj0sv8378muj5us52sfefr6g3rl08qd7dxjsajqdpkd32885wjvrjlnwqft3k422vcf03sk0tr9469cum4mrxgnsn8y03j"

    /** Every entry, in the order the list shows them. */
    val entries: List<AddressBookEntry> = listOf(
        AddressBookEntry(name = "Wallet Alice", network = "preprod", address = walletAlice),
        AddressBookEntry(name = "Wallet Bob", network = "preprod", address = walletBob),
        AddressBookEntry(name = "Wallet Charlie", network = "preprod", address = walletCharlie),
    )
}

/**
 * The entries of `book` the Send form offers to a wallet of `network` whose own shielded address is `ownAddress`: those
 * of that network whose address is not the wallet's own, in the book's order. Empty when none is left.
 */
fun addressBookEntries(ownAddress: String, network: String, book: List<AddressBookEntry> = AddressBook.entries): List<AddressBookEntry> =
    book.filter { it.network == network && it.address != ownAddress }
