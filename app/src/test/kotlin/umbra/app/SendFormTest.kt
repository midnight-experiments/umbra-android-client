// The Send form's checks and its review (`SendForm.kt`): each of the iOS app's refusals, in its words, and the coins
// and change the review shows; for an unshielded token (a choice `u:` and its type), the choices offered, the outputs
// that can be spent, each refusal in the iOS app's order and words, and the outputs and change the review shows.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.wallet.CoinView
import umbra.wallet.DustView
import umbra.wallet.TokenBalance
import umbra.wallet.UnshieldedBalance
import umbra.wallet.UnshieldedOutputView
import umbra.wallet.UnshieldedView
import umbra.wallet.WalletAddressesView
import umbra.wallet.WalletView
import umbra.wallet.nightTokenType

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

    private val ownUnshielded = Bech32mText.encode("mn_addr_preprod", ByteArray(32) { 9 })
    private val toUnshielded = Bech32mText.encode("mn_addr_preprod", ByteArray(32) { 5 })

    /** An unshielded output: its intent hash made of `n`, output 0. */
    private fun output(n: Int, value: String, type: String = nightTokenType, spent: Boolean = false, sentIn: String? = null) = UnshieldedOutputView(
        intentHash = n.toString().padStart(64, '0'), outputNo = 0, type = type, value = value, height = 90L + n, txIndex = 0, blockTime = null,
        spent = spent, spentHeight = if (spent) 99 else null, spentTransaction = null, sentIn = sentIn,
    )

    /** The unshielded half as a read leaves it: the balances of the unspent rows, and of those no transfer sent spends. */
    private fun unshielded(outputs: List<UnshieldedOutputView>, served: Boolean? = true, height: Long? = 95): UnshieldedView {
        val unspent = outputs.filter { !it.spent }
        val balances = unspent.map { it.type }.distinct().map { t ->
            val held = unspent.filter { it.type == t }
            UnshieldedBalance(t, value = sumValues(held), spendable = sumValues(held.filter { it.sentIn == null }))
        }
        return UnshieldedView(address = ownUnshielded, served = served, problem = null, height = height, outputs = outputs, balances = balances)
    }

    private fun view(
        coins: List<CoinView>,
        balance: String? = null,
        dust: DustView? = this.dust,
        unshielded: UnshieldedView? = null,
        unshieldedAddress: String? = null,
    ): WalletView {
        val unspent = coins.filter { !it.spent }
        val balances = listOf(usdc, other).mapNotNull { t ->
            val held = unspent.filter { it.type == t }
            if (held.isEmpty()) null else TokenBalance(t, if (t == usdc && balance != null) balance else sumValues(held))
        }
        return WalletView(
            walletId = "w", server = "https://server.example", network = "preprod",
            addresses = WalletAddressesView(shielded = own, unshielded = unshieldedAddress ?: unshielded?.address, dust = null), genesis = null,
            shieldedHeight = height, shieldedBlockTime = null, entries = 0, coins = coins, balances = balances, pending = 0, dust = dust,
            parameters = null, prover = null, node = null, feeReady = true, tables = emptyList(), held = emptyList(), padding = "pow2",
            unshielded = unshielded,
        )
    }

    private val two = listOf(coin(1, "1000000"), coin(2, "500000"))

    private fun problem(v: WalletView, address: String, amount: String, type: String = usdc): String? =
        (reviewSendForm(v, type = type, address = address, amountText = amount).exceptionOrNull() as? SendProblem)?.text

    /**
     * Unspent and not in a transfer sent; a coin with no path at the last root counts too (spec 00105, Decision 8): the
     * transfer syncs the coins it chooses before its draft (step Paths).
     */
    @Test
    fun spendableCoinsAreUnspentAndUnsent() {
        val coins = listOf(
            coin(1, "1"), coin(2, "2", spent = true), coin(3, "3", sentIn = "ab"), coin(4, "4", pathHeight = null),
            coin(5, "5", pathHeight = height - 1), coin(6, "6", type = other),
        )
        assertEquals(listOf(1L, 4L, 5L), spendableCoins(view(coins), type = usdc).map { it.position })
        assertEquals(listOf(6L), spendableCoins(view(coins), type = other).map { it.position })
        assertEquals("1500000", sumValues(two))
        // Typed: the outputs' sum is another function of the same name.
        assertEquals("0", sumValues(emptyList<CoinView>()))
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
        // A coin with no path to the last root can be sent: the transfer syncs the coins it uses before its draft (step
        // Paths, Decision 8 of spec 00105).
        assertNull(problem(view(two + coin(3, "2000000", pathHeight = null)), to, "2"))
        assertEquals("The wallet can send 3.5 twUSDC now.", problem(view(two + coin(3, "2000000", pathHeight = null)), to, "3.6"))
        // A coin in a transfer sent and not seen yet counts in the balance and cannot be sent.
        assertEquals(
            "The wallet can send 1.5 twUSDC now (the rest is in a transfer sent and not seen yet).",
            problem(view(two + coin(3, "2000000", sentIn = "ab".repeat(32))), to, "2"),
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
        fun review(input: SendReview.Input) =
            SendReview(SendKind.shielded, usdc, "1", to, inputs = listOf(input), outputs = emptyList(), change = "4", rootHeight = 100)
        val a = review(SendReview.Input(1, "5"))
        val b = review(SendReview.Input(1, "6"))
        val c = review(SendReview.Input(2, "5"))
        assertEquals(a, b)
        assertTrue(a != c)
        assertEquals(SendProblem("x"), SendProblem("x"))
    }

    // Unshielded tokens.

    private val night = unshieldedChoice + nightTokenType

    /** Three NIGHT outputs that can be spent (5, 2 and 1.5 NIGHT), one a transfer sent spends (1), one spent (0.5). */
    private val outputs = listOf(
        output(1, "5000000"), output(2, "2000000"), output(3, "1500000"), output(4, "1000000", sentIn = "ab"), output(5, "500000", spent = true),
    )

    private fun unshieldedProblem(v: WalletView, address: String, amount: String): String? = problem(v, address, amount, type = night)

    @Test
    fun aChoiceNamesItsKindAndItsToken() {
        assertEquals(SendChoice(SendKind.shielded, usdc), choiceOf(usdc))
        assertEquals(SendChoice(SendKind.unshielded, nightTokenType), choiceOf(night))
        assertEquals(Token("NIGHT", 6), choiceToken(night))
        assertEquals(Token("twUSDC", 6), choiceToken(usdc))
        // A type that is both a shielded and an unshielded one's: the choice tells them apart.
        assertEquals(Token("0123abcd…", 0), choiceToken(unshieldedChoice + other))
    }

    @Test
    fun choicesAreTheShieldedTokensThenTheUnshieldedOnes() {
        val v = view(two + coin(3, "7", type = other), unshielded = unshielded(outputs + output(6, "42", type = other)))
        assertEquals(listOf(usdc, other, night, unshieldedChoice + other), sendChoices(v))
        // Not read: no unshielded choice; a spent output alone offers nothing.
        assertEquals(listOf(usdc), sendChoices(view(two)))
        assertEquals(listOf(usdc), sendChoices(view(two, unshielded = unshielded(listOf(output(5, "500000", spent = true))))))
        assertEquals(listOf(night), sendChoices(view(emptyList(), unshielded = unshielded(outputs))))
    }

    @Test
    fun spendableOutputsAreUnspentAndNotInATransferSent() {
        val v = view(two, unshielded = unshielded(outputs + output(6, "42", type = other)))
        assertEquals(listOf("5000000", "2000000", "1500000"), spendableOutputs(v, type = nightTokenType).map { it.value })
        assertEquals("8500000", sumValues(spendableOutputs(v, type = nightTokenType)))
        assertEquals("8500000", availableOf(v, choice = night))
        assertEquals("42", availableOf(v, choice = unshieldedChoice + other))
        assertEquals("1500000", availableOf(v, choice = usdc))
        assertEquals("0", availableOf(view(two), choice = night))
        assertEquals("0", sumValues(emptyList<UnshieldedOutputView>()))
    }

    @Test
    fun refusesAnUnshieldedTransferInTheIOSAppsOrder() {
        val v = view(two, unshielded = unshielded(outputs))
        assertEquals(
            "Unshielded tokens are not read: the switch of the Wallet screen's Unshielded tokens section turns their reading on. Send does " +
                "not turn it on.",
            unshieldedProblem(view(two, unshieldedAddress = ownUnshielded), toUnshielded, "1"),
        )
        assertEquals("Give the address to send to.", unshieldedProblem(v, " \n", "1"))
        assertEquals("The address is not a Midnight address.", unshieldedProblem(v, "hello", "1"))
        assertEquals("The address is not an unshielded address of Preprod (it starts with mn_shield-addr_preprod).", unshieldedProblem(v, to, "1"))
        assertEquals(
            "The address is not an unshielded address of Preprod (it starts with mn_addr_preview).",
            unshieldedProblem(v, Bech32mText.encode("mn_addr_preview", ByteArray(32)), "1"),
        )
        assertEquals("That is this wallet's own address.", unshieldedProblem(v, ownUnshielded, "1"))
        // Bech32m takes capitals as well: the same address.
        assertEquals("That is this wallet's own address.", unshieldedProblem(v, ownUnshielded.uppercase(), "1"))
        assertEquals("Give an amount of NIGHT, with at most 6 decimals.", unshieldedProblem(v, toUnshielded, "0"))
        assertEquals("Give an amount of NIGHT, with at most 6 decimals.", unshieldedProblem(v, toUnshielded, "1.1234567"))
        assertEquals(
            "The wallet can send 8.5 NIGHT now (the rest is in a transfer sent and not seen yet).",
            unshieldedProblem(v, toUnshielded, "9"),
        )
        val unsent = view(two, unshielded = unshielded(outputs.filter { it.sentIn == null }))
        assertEquals("The wallet can send 8.5 NIGHT now.", unshieldedProblem(unsent, toUnshielded, "9"))
        assertEquals("This wallet has no Dust key: it cannot pay a fee.", unshieldedProblem(view(two, dust = null, unshielded = unshielded(outputs)), toUnshielded, "1"))
        assertEquals(
            "This server does not serve unshielded tokens: the wallet cannot tell which outputs are unspent.",
            unshieldedProblem(view(two, unshielded = unshielded(outputs, served = false)), toUnshielded, "1"),
        )
        assertEquals(
            "Give an amount of 0123abcd…, a whole number of base units.",
            problem(view(two, unshielded = unshielded(listOf(output(6, "42", type = other)))), toUnshielded, "1.5", type = unshieldedChoice + other),
        )
    }

    @Test
    fun reviewsTheSmallestOutputThatHoldsTheAmount() {
        val review = reviewSendForm(view(two, unshielded = unshielded(outputs)), type = night, address = "  $toUnshielded\n", amountText = "1,2").getOrThrow()
        assertEquals(SendKind.unshielded, review.kind)
        assertEquals(nightTokenType, review.type)
        assertEquals(Token("NIGHT", 6), review.token)
        assertEquals("1200000", review.amount)
        assertEquals(toUnshielded, review.to)
        assertEquals(emptyList<SendReview.Input>(), review.inputs)
        assertEquals(listOf(SendReview.Output("3".padStart(64, '0'), 0, "1500000")), review.outputs)
        assertEquals("300000", review.change)
        assertEquals(95L, review.rootHeight)
    }

    @Test
    fun reviewsTheLargestOutputsFirstWhenNoneHoldsTheAmount() {
        val review = reviewSendForm(view(two, unshielded = unshielded(outputs)), type = night, address = toUnshielded, amountText = "8.2").getOrThrow()
        assertEquals(listOf("5000000", "2000000", "1500000"), review.outputs.map { it.value })
        assertEquals("300000", review.change)
        val exact = reviewSendForm(view(two, unshielded = unshielded(outputs)), type = night, address = toUnshielded, amountText = "2").getOrThrow()
        assertEquals(listOf("2".padStart(64, '0')), exact.outputs.map { it.intentHash })
        assertNull(exact.change)
        // Synced to no height yet: the review says height 0, as the iOS app's.
        assertEquals(0L, reviewSendForm(view(two, unshielded = unshielded(outputs, height = null)), type = night, address = toUnshielded, amountText = "2")
            .getOrThrow().rootHeight)
    }

    @Test
    fun reviewsAreEqualByTheirKindAndTheirOutputsNames() {
        fun review(kind: SendKind, output: SendReview.Output) =
            SendReview(kind, nightTokenType, "1", toUnshielded, inputs = emptyList(), outputs = listOf(output), change = null, rootHeight = 95)
        val a = review(SendKind.unshielded, SendReview.Output("aa", 0, "5"))
        assertEquals(a, review(SendKind.unshielded, SendReview.Output("aa", 0, "6")))
        assertTrue(a != review(SendKind.unshielded, SendReview.Output("aa", 1, "5")))
        assertTrue(a != review(SendKind.unshielded, SendReview.Output("ab", 0, "5")))
        assertTrue(a != review(SendKind.shielded, SendReview.Output("aa", 0, "5")))
        assertEquals(a.hashCode(), review(SendKind.unshielded, SendReview.Output("aa", 0, "6")).hashCode())
    }
}
