package com.openlattice.chronicle.filters

import java.math.BigInteger

/**
 * A release name's place in the order the self-host updater uses (`version_key` in
 * `selfhost/chronicle_ops/update.py`): three numbers without leading zeros, then an optional `-prerelease` that is
 * older than the release itself (its numeric parts order as numbers and before its text parts), then optional
 * `+build` data that does not order. A leading `v` is ignored.
 *
 * A name of any other shape (`development`, `2026.12`, an empty header) has no place in the order: [parse] answers
 * null, and neither the server nor an app refuses or holds anything because of it.
 */
internal class ServerRelease private constructor(
    private val numbers: List<BigInteger>,
    /** Null for a release; otherwise each part as a number or as text. */
    private val prerelease: List<Comparable<*>>?,
) : Comparable<ServerRelease> {

    override fun compareTo(other: ServerRelease): Int {
        for (index in numbers.indices) {
            val order = numbers[index].compareTo(other.numbers[index])
            if (order != 0) return order
        }
        if (prerelease == null || other.prerelease == null) {
            return (if (prerelease == null) 1 else 0) - (if (other.prerelease == null) 1 else 0)
        }
        for (index in 0 until minOf(prerelease.size, other.prerelease.size)) {
            val order = compareParts(prerelease[index], other.prerelease[index])
            if (order != 0) return order
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun equals(other: Any?): Boolean = other is ServerRelease && compareTo(other) == 0

    override fun hashCode(): Int = 31 * numbers.hashCode() + (prerelease?.map { it.toString() }?.hashCode() ?: 1)

    internal companion object {
        /** The longest name [ServerReleaseHeaderFilter] sends, so the longest a request may name. */
        const val MAX_LENGTH: Int = ServerReleaseHeaderFilter.MAX_LENGTH

        private const val NUMBER = "(0|[1-9][0-9]*)"
        private const val PARTS = "([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)"
        private val NAME = Regex("$NUMBER\\.$NUMBER\\.$NUMBER(?:-$PARTS)?(?:\\+$PARTS)?")
        private val DIGITS = Regex("[0-9]+")

        fun parse(name: String?): ServerRelease? {
            if (name == null || name.length > MAX_LENGTH) return null
            val match = NAME.matchEntire(name.removePrefix("v")) ?: return null
            val numbers = (1..3).map { BigInteger(match.groupValues[it]) }
            val prerelease = match.groups[4]?.value?.split('.')?.map { part ->
                if (!DIGITS.matches(part)) return@map part
                if (part.length > 1 && part.startsWith('0')) return null
                BigInteger(part)
            }
            return ServerRelease(numbers, prerelease)
        }

        private fun compareParts(left: Comparable<*>, right: Comparable<*>): Int = when {
            left is BigInteger && right is BigInteger -> left.compareTo(right)
            left is BigInteger -> -1
            right is BigInteger -> 1
            else -> (left as String).compareTo(right as String)
        }
    }
}
