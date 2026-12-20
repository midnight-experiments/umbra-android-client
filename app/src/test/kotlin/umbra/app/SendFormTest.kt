// The Send form's checks and its review (`SendForm.kt`): each of the iOS app's refusals, in its words, and the coins
// and change the review shows.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.wallet.CoinView
import umbra.wallet.DustView
import umbra.wallet.TokenBalance
import umbra.wallet.WalletAddressesView
import umbra.wallet.WalletView

class SendFormTest {
    private val usdc = "a5c902be8fff1a0c3f10a926b24c3eaa8a93215535915b5af47d2c6a59febab5"
    private val other = "0123abcdef0123abcdef0123abcdef0123abcdef0123abcdef0123abcdef0123"
    private val own = Bech32mText.encode("mn_shield-addr_preprod", ByteArray(64) { 9 })
    private val to = Bech32mText.encode("mn_shield-addr_preprod", ByteArray(64) { 5 })
    private val height = 100L

    private fun coin(
        position: Long,
        value: String,
        type: String = usdc,
        spent: Boolean = false,
        pathHeight: Long? = height,
        sentIn: String? = null,
    ) = CoinView(
        position = position, commitment = "c$position", nullifier = "n$position", type = type, nonce = "x$position", value = value, spent = spent,
        spentHeight = if (spent) 99 else null, spentTransaction = null, foundAt = 90, pathHeight = pathHeight, sentIn = sentIn, groupReadFull = true,
    )

    private val dust = DustView(height = height, blockTime = null, eraFirstHeight = 1, chains = emptyList(), balance = "5", at = "", pending = 0)

    private fun view(coins: List<CoinView>, balance: String? = null, dust: DustView? = this.dust): WalletView {
        val unspent = coins.filter { !it.spent }
        val balances = listOf(usdc, other).mapNotNull { t ->
            val held = unspent.filter { it.type == t }
            if (held.isEmpty()) null else TokenBalance(t, if (t == usdc && balance != null) balance else sumValues(held))
        }
        return WalletView(
            walletId = "w", server = "https://server.example", network = "preprod",
            addresses = WalletAddressesView(shielded = own, unshielded = null, dust = null), genesis = null, shieldedHeight = height,
            shieldedBlockTime = null, entries = 0, coins = coins, balances = balances, pending = 0, dust = dust, parameters = null, prover = null,
            node = null, feeReady = true, tables = emptyList(), held = emptyList(), padding = "pow2",
        )
    }

    private val two = listOf(coin(1, "1000000"), coin(2, "500000"))

    private fun problem(v: WalletView, address: String, amount: String, type: String = usdc): String? =
        (reviewSendForm(v, type = type, address = address, amountText = amount).exceptionOrNull() as? SendProblem)?.text

    @Test
    fun spendableCoinsAreUnspentUnsentAndAtTheLastRoot() {
        val coins = listOf(
            coin(1, "1"), coin(2, "2", spent = true), coin(3, "3", sentIn = "ab"), coin(4, "4", pathHeight = null),
            coin(5, "5", pathHeight = height - 1), coin(6, "6", type = other),
        )
        assertEquals(listOf(1L), spendableCoins(view(coins), type = usdc).map { it.position })
        assertEquals(listOf(6L), spendableCoins(view(coins), type = other).map { it.position })
        assertEquals("1500000", sumValues(two))
        assertEquals("0", sumValues(emptyList()))
    }

    @Test
    fun refusesAMissingOrWrongAddress() {
        val v = view(two)
        assertEquals("Give the address to send to.", problem(v, " \n", "1"))
        assertEquals("The address is not a Midnight address.", problem(v, "hello", "1"))
        assertEquals(
            "The address is not a shielded address of Preprod (it starts with mn_shield-addr_preview).",
            problem(v, Bech32mText.encode("mn_shield-addr_preview", ByteArray(64)), "1"),
        )
        assertEquals("That is this wallet's own address.", problem(v, own, "1"))
    }

    @Test
    fun refusesAnAmountThatIsNone() {
        val v = view(two)
        val words = "Give an amount of twUSDC, with at most 6 decimals."
        assertEquals(words, problem(v, to, "0"))
        assertEquals(words, problem(v, to, "0.000"))
        assertEquals(words, problem(v, to, "abc"))
        assertEquals(words, problem(v, to, "1.1234567"))
        assertEquals(words, problem(v, to, ""))
        assertEquals(
            "Give an amount of 0123abcd…, a whole number of base units.",
            problem(view(two + coin(3, "7", type = other)), to, "1.5", type = other),
        )
    }

    @Test
    fun refusesMoreThanTheWalletCanSendNow() {
        assertEquals("The wallet can send 1.5 twUSDC now.", problem(view(two), to, "1.6"))
        // A coin with no path to the last root counts in the balance and waits for a sync.
        assertEquals(
            "The wallet can send 1.5 twUSDC now (the rest waits for a sync).",
            problem(view(two + coin(3, "2000000", pathHeight = null)), to, "2"),
        )
    }

    @Test
    fun refusesAWalletWithoutDust() {
        assertEquals("This wallet has no Dust key: it cannot pay a fee.", problem(view(two, dust = null), to, "0.7"))
    }

    @Test
    fun reviewsTheSmallestCoinThatHoldsTheAmount() {
        val review = reviewSendForm(view(two), type = usdc, address = "  $to\n", amountText = "0.7").getOrThrow()
        assertEquals(usdc, review.type)
        assertEquals("700000", review.amount)
        assertEquals(to, review.to)
        assertEquals(listOf(SendReview.Input(1, "1000000")), review.inputs)
        assertEquals("300000", review.change)
        assertEquals(height, review.rootHeight)
    }

    @Test
    fun reviewsAnExactCoinWithNoChange() {
        val review = reviewSendForm(view(two), type = usdc, address = to, amountText = "0.5").getOrThrow()
        assertEquals(listOf(2L), review.inputs.map { it.position })
        assertNull(review.change)
    }

    @Test
    fun reviewsTheLargestCoinsFirstWhenNoneHoldsTheAmount() {
        val review = reviewSendForm(view(two), type = usdc, address = to, amountText = "1,2").getOrThrow()
        assertEquals(listOf(1L, 2L), review.inputs.map { it.position })
        assertEquals("1200000", review.amount)
        assertEquals("300000", review.change)
    }

    @Test
    fun reviewsAreEqualByTheirCoinsPositions() {
        val a = SendReview(usdc, "1", to, listOf(SendReview.Input(1, "5")), "4", 100)
        val b = SendReview(usdc, "1", to, listOf(SendReview.Input(1, "6")), "4", 100)
        val c = SendReview(usdc, "1", to, listOf(SendReview.Input(2, "5")), "4", 100)
        assertEquals(a, b)
        assertTrue(a != c)
        assertEquals(SendProblem("x"), SendProblem("x"))
    }
}
