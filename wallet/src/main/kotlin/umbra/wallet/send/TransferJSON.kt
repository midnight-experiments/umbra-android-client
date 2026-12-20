// A transfer's inputs and review as JSON, for comparing them with the web wallet's (`scripts/compare-transfer.mjs`):
// public values only. Bytes are lowercase hex (field elements 32 bytes little-endian, as the web wallet's
// `toHex(bigIntToLe(x, 32))`), values that can pass 2^53 decimal strings, times seconds since 1970. The unproved
// transaction is not here: a caller may write its length, never its bytes.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/TransferJSON.swift`.

package umbra.wallet

import umbra.client.Bytes
import umbra.client.JSONNumber
import umbra.client.JSONValue
import uniffi.ps_client.TransferReview

private fun hexList(list: List<ByteArray>): JSONValue = JSONValue.array(list.map { JSONValue.string(Bytes.hex(it)) })

private fun int(value: Long): JSONValue = JSONValue.number(JSONNumber(value))

private fun int(value: ULong): JSONValue = JSONValue.number(JSONNumber(value.toString()))

private fun str(value: String): JSONValue = JSONValue.string(value)

private fun obj(vararg members: Pair<String, JSONValue>): JSONValue = JSONValue.`object`(members.toList())

/**
 * The inputs as JSON: the request, the coins chosen and their paths, the root and its height, the chain that pays with
 * its coin, its Night record and both paths and roots, the grace period's end, the time. The ledger parameters are left
 * to the caller (the same for every transfer of a sync).
 */
val TransferInputs.json: JSONValue
    get() {
        val d = dust
        return obj(
            "request" to obj("type" to str(Bytes.hex(request.tokenType)), "amount" to str(request.amount), "to" to str(request.to)),
            "coins" to JSONValue.array(
                coins.map { c ->
                    obj("position" to int(c.position), "value" to str(c.value), "commitment" to str(c.commitment), "nullifier" to str(c.nullifier))
                },
            ),
            "paths" to JSONValue.array(
                paths.map { p ->
                    obj("position" to int(p.position), "siblings" to JSONValue.array(p.siblings.map { str(Bytes.hex(it)) }), "root" to str(Bytes.hex(p.root)))
                },
            ),
            "root" to str(Bytes.hex(shielded.root)),
            "rootHeight" to int(shielded.height),
            "feeChain" to obj(
                "index" to int(feeChain.chain.index), "value" to str(feeChain.value), "ctime" to int(feeChain.ctime),
                "height" to int(feeChain.height),
            ),
            "dust" to obj(
                "coin" to obj(
                    "initialValue" to str(d.coin.initialValue), "owner" to str(Bytes.hex(d.coin.owner)), "nonce" to str(Bytes.hex(d.coin.nonce)),
                    "seq" to int(d.coin.seq.toLong()), "ctime" to int(d.coin.ctime), "backingNight" to str(Bytes.hex(d.coin.backingNight)),
                    "mtIndex" to int(d.coin.mtIndex),
                ),
                "generationInfo" to obj(
                    "value" to str(d.generationInfo.value), "owner" to str(Bytes.hex(d.generationInfo.owner)),
                    "nonce" to str(Bytes.hex(d.generationInfo.nonce)), "dtime" to (d.generationInfo.dtime?.let { int(it) } ?: JSONValue.`null`),
                ),
                "generationIndex" to int(d.generationIndex),
                "commitmentSiblings" to hexList(d.commitmentSiblings),
                "generationSiblings" to hexList(d.generationSiblings),
                "commitmentRoot" to str(Bytes.hex(d.commitmentRoot)),
                "generationRoot" to str(Bytes.hex(d.generationRoot)),
                "height" to int(d.height),
                "blockTime" to int(d.blockTime),
                "parameters" to obj(
                    "nightDustRatio" to str(d.parameters.nightDustRatio.toString()),
                    "generationDecayRate" to int(d.parameters.generationDecayRate.toLong()),
                    "dustGracePeriodSeconds" to str(d.parameters.dustGracePeriodSeconds.toString()),
                ),
            ),
            "goodUntil" to int(goodUntil),
            "now" to int(now),
        )
    }

/**
 * The review as JSON, the names of the Rust library's record (the web wallet's `TransferReview` figures and what
 * `shieldedTransfer` and `payFeeWithDust` return beside them).
 */
val TransferReview.json: JSONValue
    get() = obj(
        "tokenType" to str(Bytes.hex(tokenType)), "amount" to str(amount), "to" to str(to),
        "inputs" to JSONValue.array(
            inputs.map { i -> obj("position" to int(i.position), "value" to str(i.value), "nullifier" to str(Bytes.hex(i.nullifier))) },
        ),
        "paymentCommitment" to str(Bytes.hex(paymentCommitment)),
        "change" to (change?.let { str(it) } ?: JSONValue.`null`),
        "changeCommitment" to (changeCommitment?.let { str(Bytes.hex(it)) } ?: JSONValue.`null`),
        "rootHeight" to int(rootHeight), "root" to str(Bytes.hex(root)),
        "fee" to str(fee), "feeRounds" to int(feeRounds.toLong()), "feeChain" to int(feeChain),
        "dustHeight" to int(dustHeight), "dustTime" to int(dustTime), "goodUntil" to int(goodUntil), "ttl" to int(ttl),
    )
