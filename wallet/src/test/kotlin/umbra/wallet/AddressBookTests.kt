// The Send form's address book (`send/AddressBook.kt`): its entries as given, and the filter that chooses the ones a
// wallet is offered:
//
// - the wallet's own shielded address left out (the whole address compared);
// - an entry of another network than the wallet's left out;
// - nothing left: no entry offered, so the form shows no button;
// - each of the three entries with an address of its own, and two names of one address going together.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/AddressBookTests.swift`.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressBookTests {
    companion object {
        /**
         * The Preprod shielded address of the BIP-39 test phrase of zero entropy (the UI tests' fixture wallet): public,
         * and not in the book.
         */
        private const val otherPreprod =
            "mn_shield-addr_preprod1jsy2ala7ahrtndz7r0xxy8g6yulmvlmhmclkt0amrq2dsnutv5j08tnsd0egept2gpmfpdrgpqd87ksj8efr2qdknapet27d0cvsx2cmgn54w"
    }

    private fun names(entries: List<AddressBookEntry>): List<String> = entries.map { it.name }

    /** The book as given: three named Preprod addresses, each from its own constant, in this order. */
    @Test
    fun testTheBookAsGiven() {
        assertEquals(listOf("Wallet Alice", "Wallet Bob", "Wallet Charlie"), names(AddressBook.entries))
        assertEquals(listOf(AddressBook.walletAlice, AddressBook.walletBob, AddressBook.walletCharlie), AddressBook.entries.map { it.address })
        for (entry in AddressBook.entries) {
            assertEquals(entry.name, "preprod", entry.network)
            assertTrue(entry.name, entry.address.startsWith("mn_shield-addr_preprod1"))
            assertEquals(entry.name, 132, entry.address.length)
        }
    }

    /** Another Preprod wallet is offered every entry. */
    @Test
    fun testAnotherWalletOfTheNetworkSeesEveryEntry() {
        val offered = addressBookEntries(ownAddress = otherPreprod, network = "preprod")
        assertEquals(AddressBook.entries, offered)
    }

    /** The wallet's own address is left out, and only it. */
    @Test
    fun testTheOwnAddressIsLeftOut() {
        assertEquals(listOf("Wallet Alice", "Wallet Charlie"), names(addressBookEntries(ownAddress = AddressBook.walletBob, network = "preprod")))
        // The whole address is compared: one that differs in its last character is another wallet's.
        val almost = AddressBook.walletBob.dropLast(1) + (if (AddressBook.walletBob.last() == 'q') "p" else "q")
        assertEquals(listOf("Wallet Alice", "Wallet Bob", "Wallet Charlie"), names(addressBookEntries(ownAddress = almost, network = "preprod")))
        // Nor is a prefix of it taken for it.
        val head = AddressBook.walletBob.take(40)
        assertEquals(listOf("Wallet Alice", "Wallet Bob", "Wallet Charlie"), names(addressBookEntries(ownAddress = head, network = "preprod")))
    }

    /** An entry of another network than the wallet's is left out. */
    @Test
    fun testAnotherNetworksEntryIsLeftOut() {
        val book = listOf(
            AddressBookEntry(name = "On Preprod", network = "preprod", address = "mn_shield-addr_preprod1one"),
            AddressBookEntry(name = "On Preview", network = "preview", address = "mn_shield-addr_preview1two"),
            AddressBookEntry(name = "On Mainnet", network = "mainnet", address = "mn_shield-addr1three"),
        )
        assertEquals(listOf("On Preview"), names(addressBookEntries(ownAddress = "mn_shield-addr_preview1mine", network = "preview", book = book)))
        assertEquals(listOf("On Mainnet"), names(addressBookEntries(ownAddress = "mn_shield-addr1mine", network = "mainnet", book = book)))
        assertEquals(listOf("On Preprod"), names(addressBookEntries(ownAddress = otherPreprod, network = "preprod", book = book)))
        // The app's book holds Preprod entries only: a wallet of any other network is offered none of them.
        for (network in listOf("preview", "mainnet", "undeployed", "local-test")) {
            assertEquals(network, emptyList<AddressBookEntry>(), addressBookEntries(ownAddress = "mn_shield-addr_${network}1mine", network = network))
        }
    }

    /** Nothing left: the own address the only entry of the network, or no entry of it at all. */
    @Test
    fun testNothingLeft() {
        val one = listOf(AddressBookEntry(name = "Mine", network = "preprod", address = otherPreprod))
        assertEquals(emptyList<AddressBookEntry>(), addressBookEntries(ownAddress = otherPreprod, network = "preprod", book = one))
        assertEquals(emptyList<AddressBookEntry>(), addressBookEntries(ownAddress = "mn_shield-addr1mine", network = "mainnet"))
        assertEquals(emptyList<AddressBookEntry>(), addressBookEntries(ownAddress = otherPreprod, network = "preprod", book = emptyList()))
    }

    /**
     * Each of the three entries has an address of its own: a wallet whose address is one of them sees the other two.
     * Two names of one address go together (the rule, on a made-up book).
     */
    @Test
    fun testTheTwoEntriesOfOneAddress() {
        assertEquals("three addresses", 3, AddressBook.entries.map { it.address }.toSet().size)
        assertEquals(listOf("Wallet Alice", "Wallet Bob", "Wallet Charlie"), names(addressBookEntries(ownAddress = otherPreprod, network = "preprod")))
        assertEquals(listOf("Wallet Bob", "Wallet Charlie"), names(addressBookEntries(ownAddress = AddressBook.walletAlice, network = "preprod")))
        assertEquals(listOf("Wallet Alice", "Wallet Bob"), names(addressBookEntries(ownAddress = AddressBook.walletCharlie, network = "preprod")))
        // The rule itself, on a made-up book: two names of one address go together.
        val book = listOf(
            AddressBookEntry(name = "First", network = "preprod", address = "mn_shield-addr_preprod1same"),
            AddressBookEntry(name = "Second", network = "preprod", address = "mn_shield-addr_preprod1other"),
            AddressBookEntry(name = "Third", network = "preprod", address = "mn_shield-addr_preprod1same"),
        )
        assertEquals(listOf("First", "Second", "Third"), names(addressBookEntries(ownAddress = "mn_shield-addr_preprod1else", network = "preprod", book = book)))
        assertEquals(listOf("Second"), names(addressBookEntries(ownAddress = "mn_shield-addr_preprod1same", network = "preprod", book = book)))
    }
}
