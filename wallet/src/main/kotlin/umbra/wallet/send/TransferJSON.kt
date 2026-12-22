// A transfer's inputs and review as JSON, for comparing them with the web wallet's (`scripts/compare-transfer.mjs`):
// public values only. Bytes are lowercase hex (field elements 32 bytes little-endian, as the web wallet's
// `toHex(bigIntToLe(x, 32))`), values that can pass 2^53 decimal strings, times seconds since 1970. The unproved
// transaction is not here: a caller may write its length, never its bytes.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/TransferJSON.swift`.

package umbra.wallet

import umbra.client.Bytes
import umbra.client.JSONNumber
import umbra.client.JSONValue
import uniffi.ps_client.DustFee
import uniffi.ps_client.TransferReview

private fun hexList(list: List<ByteArray>): JSONValue = JSONValue.array(list.map { JSONValue.string(Bytes.hex(it)) })

private fun int(value: Long): JSONValue = JSONValue.number(JSONNumber(value))

private fun int(value: ULong): JSONValue = JSONValue.number(JSONNumber(value.toString()))

private fun str(value: String): JSONValue = JSONValue.string(value)

private fun obj(vararg members: Pair<String, JSONValue>): JSONValue = JSONValue.`object`(members.toList())

/** A chain's coin, Night record, both paths and roots, the height, block time and Dust parameters, as a draft takes them. */
val DustFee.json: JSONValue
    get() = obj(
        "coin" to obj(
            "initialValue" to str(coin.initialValue), "owner" to str(Bytes.hex(coin.owner)), "nonce" to str(Bytes.hex(coin.nonce)),
            "seq" to int(coin.seq.toLong()), "ctime" to int(coin.ctime), "backingNight" to str(Bytes.hex(coin.backingNight)),
            "mtIndex" to int(coin.mtIndex),
        ),
        "generationInfo" to obj(
            "value" to str(generationInfo.value), "owner" to str(Bytes.hex(generationInfo.owner)),
            "nonce" to str(Bytes.hex(generationInfo.nonce)), "dtime" to (generationInfo.dtime?.let { int(it) } ?: JSONValue.`null`),
        ),
        "generationIndex" to int(generationIndex),
        "commitmentSiblings" to hexList(commitmentSiblings),
        "generationSiblings" to hexList(generationSiblings),
        "commitmentRoot" to str(Bytes.hex(commitmentRoot)),
        "generationRoot" to str(Bytes.hex(generationRoot)),
        "height" to int(height),
        "blockTime" to int(blockTime),
        "parameters" to obj(
            "nightDustRatio" to str(parameters.nightDustRatio.toString()),
            "generationDecayRate" to int(parameters.generationDecayRate.toLong()),
            "dustGracePeriodSeconds" to str(parameters.dustGracePeriodSeconds.toString()),
        ),
    )

/** A chain that can pay: its generation index, its value at the declared time, that time and the height. */
val FeeChain.json: JSONValue
    get() = obj("index" to int(chain.index), "value" to str(value), "ctime" to int(ctime), "height" to int(height))

/**
 * The inputs as JSON: the request, the coins chosen and their paths, the root and its height, the chains that can pay,
 * each with its coin, Night record and both paths and roots, the grace period's end, the time. The ledger parameters are
 * left to the caller (the same for every transfer of a sync).
 */
val TransferInputs.json: JSONValue
    get() = obj(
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
        "feeChains" to JSONValue.array(feeChains.map { it.json }),
        "dust" to JSONValue.array(dust.map { it.json }),
        "goodUntil" to int(goodUntil),
        "now" to int(now),
    )

/**
 * The review as JSON, the names of the Rust library's record (the web wallet's `TransferReview` figures and what
 * `shieldedTransfer` and `payFeeWithDust` return beside them): `feeRounds` the choice's passes, `feeChains` the chains
 * that pay in the order taken, each with what it pays.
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
        "fee" to str(fee), "feeRounds" to int(feeRounds.toLong()),
        "feeChains" to JSONValue.array(feeChains.map { obj("chain" to int(it.chain), "pays" to str(it.pays)) }),
        "dustHeight" to int(dustHeight), "dustTime" to int(dustTime), "goodUntil" to int(goodUntil), "ttl" to int(ttl),
    )
