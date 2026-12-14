package org.micam.lisa.core

import kotlin.math.abs

/**
 * Pure still-size clamping against advertised sizes.
 *
 * The UI picker offers sizes taken from the HAL's advertised JPEG stream
 * list, but the effective CameraX `ResolutionStrategy` may still resolve to a
 * different supported size (concurrent-stream limits, closest-match rules).
 * Clamping the requested size to an actually-advertised size *before*
 * building the use case makes the picker honest: the session asks for a size
 * the HAL listed, and any remaining down-selection by CameraX is due to
 * stream-combination constraints, not an unadvertised request.
 *
 * Selection semantics mirror `ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER`
 * at the pixel-count level: exact match wins; otherwise the smallest
 * advertised size with >= requested pixels (tie: closest aspect); otherwise
 * the largest advertised size below the request.
 */
object StillSizeSelector {

    fun clamp(
        requestedWidth: Int,
        requestedHeight: Int,
        advertisedSizes: List<Pair<Int, Int>>,
    ): Pair<Int, Int>? {
        if (advertisedSizes.isEmpty()) return null
        val requested = requestedWidth to requestedHeight
        if (requested in advertisedSizes) return requested

        val requestedPixels = requestedWidth.toLong() * requestedHeight
        val requestedAspect = requestedWidth.toDouble() / requestedHeight.coerceAtLeast(1)

        fun byCloseness(candidates: List<Pair<Int, Int>>): Pair<Int, Int> =
            candidates.minWithOrNull(
                compareBy(
                    { abs(it.first.toDouble() / it.second.coerceAtLeast(1) - requestedAspect) },
                    { abs(it.first.toLong() * it.second - requestedPixels) },
                ),
            )!!

        val higherOrEqual = advertisedSizes.filter { it.first.toLong() * it.second >= requestedPixels }
        if (higherOrEqual.isNotEmpty()) {
            val minPixels = higherOrEqual.minOf { it.first.toLong() * it.second }
            return byCloseness(higherOrEqual.filter { it.first.toLong() * it.second == minPixels })
        }
        val maxPixels = advertisedSizes.maxOf { it.first.toLong() * it.second }
        return byCloseness(advertisedSizes.filter { it.first.toLong() * it.second == maxPixels })
    }
}
