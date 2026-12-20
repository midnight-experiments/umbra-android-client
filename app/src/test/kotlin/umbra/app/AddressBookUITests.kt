// The Send form's address book (plan 00068, task 5.4), as a screen test on the JVM:
//
// - on the fixture wallet (`-UmbraUITestFixture`: the keys of the public BIP-39 test phrase on Preprod, made-up coins,
//   no request sent), which is offered every entry: the button beside the address, labelled; the list with each
//   entry's name and its address shortened, in the book's order; Close leaving the field as it was (empty, then holding
//   a choice); a choice putting the whole address in the field in place of what it held (text typed, an earlier
//   choice), the list closed; the review reached with a chosen address;
// - on the transfer fixture (`-UmbraUITestTransferFixture`, network `local-test`), which no entry is of: no button.
//
// No server and no node is asked anything. With `TEXT_SIZE` set (a content size category,
// `UICTContentSizeCategoryAccessibilityL`) the app runs at that text size. What the test read goes to
// `CHECKS/address-book.txt`, its screenshots to `SHOTS`.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/AddressBookUITests.swift.

package umbra.app

import androidx.compose.ui.semantics.getOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/** The book's entries as the app holds them (`AddressBook` in the library): public Preprod shielded addresses. */
val book: List<Triple<String, String, String>> = listOf(
    Triple(
        "address-book-wallet-alice", "Wallet Alice",
        "mn_shield-addr_preprod12kjg9g5m3semj2gwgepst0ly45j6xmkd8q40kuakx3vz2sag8znwetwl5paffs9dl5hy3ut5gxl7tjdxjwcpncqt6wyz0vfz7ul6hgcxvypya",
    ),
    Triple(
        "address-book-wallet-bob", "Wallet Bob",
        "mn_shield-addr_preprod1kuuqagackcfemrrkannzv0d3t6yr43wkgf7up4dpdg46k823ld2n2qemrs8dzxkz8pcdshh5xhdg2jnm0a2wtdjmmsea20hsw9263vgzuw8t8",
    ),
    Triple(
        "address-book-wallet-charlie", "Wallet Charlie",
        "mn_shield-addr_preprod1c634r9jz3tzc49twj0sv8378muj5us52sfefr6g3rl08qd7dxjsajqdpkd32885wjvrjlnwqft3k422vcf03sk0tr9469cum4mrxgnsn8y03j",
    ),
)

/** An address shortened as the app shows it (`shortAddress`): its first 26 characters, "…", its last 8. */
fun short(address: String): String = if (address.length > 40) "${address.take(26)}…${address.takeLast(8)}" else address

/** The launch arguments' text size, when `TEXT_SIZE` is set. */
val textSizeArguments: List<String>
    get() = System.getenv("TEXT_SIZE")?.takeIf { it.isNotEmpty() }?.let { listOf("-UIPreferredContentSizeCategoryName", it) } ?: emptyList()

/** The transfer fixture's token of type 0, as the app names an unknown token. */
const val fixtureToken = "token-00000000…"

/** Scrolls the sheet's form until `element` can be tapped. */
fun WalletUITest.lift(element: WalletUITest.Element) = reveal(element)

/** The address book's list, there while it is open: its title in its bar (`app.navigationBars["Address book"]`). */
fun WalletUITest.bookList(): WalletUITest.Element =
    Element("the address book's title", listOf((androidx.compose.ui.test.hasText("Address book") and androidx.compose.ui.test.isHeading()) to true))

/** Opens the address book and checks its list: the entries in the book's order, each its name and its address shortened, and no other. */
fun WalletUITest.openBook(shot: String? = null) {
    val button = el("send-address-book")
    lift(button)
    button.tap()
    assertTrue("the list's title", bookList().waitForExistence(5.0))
    val tops = ArrayList<Float>()
    for ((id, name, address) in book) {
        val row = el(id)
        reveal(row)
        assertTrue(name, row.waitForExistence(5.0))
        assertTrue("$name can be tapped", row.isHittable)
        assertEquals(name, row.label)
        assertEquals(short(address), row.value)
        tops.add(row.frame.top)
    }
    assertEquals("the book's order", tops.sorted(), tops)
    val rows = compose.onAllNodes(
        androidx.compose.ui.test.SemanticsMatcher("an entry of the book") {
            (it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag) ?: "").startsWith("address-book-wallet-")
        },
    ).fetchSemanticsNodes(atLeastOneRootRequired = false)
    assertEquals("no other entry", book.size, rows.size)
    if (shot != null) {
        // The list's opening ended.
        pause(1.5)
        shot(shot)
    }
}

/** Taps an entry of the open list: the list closes and the field holds its whole address. */
fun WalletUITest.choose(index: Int) {
    val (id, name, address) = book[index]
    el(id).tap()
    assertTrue("the list closed", bookList().waitForNonExistence(5.0))
    assertEquals("the whole address of $name", address, field("send-address").value)
}

class AddressBookUITests : WalletUITest() {
    @Test
    fun testAddressBook() {
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture") + textSizeArguments)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        waitForSynced()

        // The button, beside the address field: on its row, to its right.
        openSend()
        val review = el("send-review")
        assertTrue(review.waitForExistence(5.0))
        val address = field("send-address")
        val button = el("send-address-book")
        lift(button)
        assertTrue("the address book's button", button.waitForExistence(5.0))
        assertTrue(button.isHittable)
        assertEquals("Address book", button.label)
        assertTrue(address.exists)
        assertTrue("right of the field", button.frame.left >= address.frame.right - 1)
        assertTrue(
            "on the field's row",
            abs(button.frame.center.y - address.frame.center.y) < max(button.frame.height, address.frame.height) / 2,
        )
        record("address-book.txt", "button\t${button.label}\tfield ${address.frame}\tbutton ${button.frame}")
        shot("address-book-form")

        // The list: the three entries, the fixture's address not among them. Close leaves the field empty.
        openBook(shot = "address-book-list")
        record("address-book.txt", "list\t" + book.joinToString("; ") { "${it.second} ${short(it.third)}" })
        el("address-book-close").tap()
        assertTrue(bookList().waitForNonExistence(5.0))
        val empty = address.value ?: ""
        assertTrue("the field still empty: $empty", empty.isEmpty())

        // A choice replaces what the field held: the text typed, then the first choice.
        type("send-address", "not an address")
        openBook()
        choose(0)
        openBook()
        choose(1)
        shot("address-book-chosen")

        // Close leaves the field as it was.
        openBook()
        el("address-book-close").tap()
        assertTrue(bookList().waitForNonExistence(5.0))
        assertEquals(book[1].third, address.value)

        // The review with the chosen address: one coin of 12.5 twUSDC for 1, its change, to Wallet Bob.
        type("send-amount", "1")
        lift(review)
        review.tap()
        assertTrue("the review", el("review-coins").waitForExistence(15.0))
        assertTrue(el("review-coins").label.contains("1 coin of 12.5"))
        assertTrue("the review's To", labelled(short(book[1].third)).exists)
        record("address-book.txt", "review\tto ${short(book[1].third)}\t${el("review-coins").label}")
        shot("address-book-review")

        // Back to the form: Wallet Charlie, reviewed too.
        val back = el("send-back")
        lift(back)
        back.tap()
        assertTrue(review.waitForExistence(5.0))
        openBook()
        choose(2)
        lift(review)
        review.tap()
        assertTrue("the review", el("review-coins").waitForExistence(15.0))
        assertTrue("the review's To", labelled(short(book[2].third)).exists)
        record("address-book.txt", "review\tto ${short(book[2].third)}\t${el("review-coins").label}")

        // The transfer fixture's network, `local-test`: no entry of it, so no button.
        terminate()
        launch(listOf("-UmbraUITestReset", "-UmbraUITestTransferFixture") + textSizeArguments)
        assertTrue("the transfer fixture's coins", el(fixtureToken).waitForExistence(30.0))
        openSend()
        assertTrue(el("send-review").waitForExistence(10.0))
        assertTrue(field("send-address").exists)
        assertFalse("no entry of local-test: no button", el("send-address-book").exists)
        record("address-book.txt", "transfer fixture (local-test)\tno button")
        shot("address-book-none")
    }
}
