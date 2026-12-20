// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The errors the client library throws, one type for each kind the TypeScript throws: a value out of range, a failure
// of the server or of a seam, a manifest refused, and the call errors of a route.
// Ported from the iOS wallet's `Sources/UmbraClient/Errors.swift`.

package umbra.client

/** A value a function does not take: the TypeScript's `RangeError`. */
class RangeError(override val message: String) : Exception(message) {
    val description: String get() = message
    override fun toString(): String = message
    override fun equals(other: Any?): Boolean = other is RangeError && other.message == message
    override fun hashCode(): Int = message.hashCode()
}

/**
 * A failure that no value given explains (the TypeScript's plain `Error`): a server, a seam or the hash gave something
 * the format never holds.
 */
class Failure(override val message: String) : Exception(message) {
    val description: String get() = message
    override fun toString(): String = message
    override fun equals(other: Any?): Boolean = other is Failure && other.message == message
    override fun hashCode(): Int = message.hashCode()
}

/**
 * The largest integer a JavaScript number holds exactly: 2^53 − 1. The TypeScript refuses counts and positions past
 * it, and so does this port, so both refuse the same manifests and files.
 */
const val maxSafeInteger: Long = 9_007_199_254_740_991L

/** Throws a `RangeError` unless `value` is at least `min` and at most 2^53 − 1 (the TypeScript's `checkCount`). */
fun checkCount(value: Long, what: String, min: Long = 0) {
    if (value < min || value > maxSafeInteger) throw RangeError("$what must be an integer of at least $min, got $value")
}
