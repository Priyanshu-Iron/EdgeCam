package com.edgecam.core.hdr

object PreviewSize {
    /** Largest-area 4:3 size within the bounds; else the largest within bounds; else the smallest. */
    fun choose(sizes: List<Pair<Int, Int>>, maxWidth: Int = 1920, maxHeight: Int = 1440): Pair<Int, Int> {
        require(sizes.isNotEmpty()) { "no sizes" }
        fun area(s: Pair<Int, Int>) = s.first.toLong() * s.second
        val within = sizes.filter { it.first <= maxWidth && it.second <= maxHeight }
        return within.filter { it.first * 3 == it.second * 4 }.maxByOrNull(::area)
            ?: within.maxByOrNull(::area)
            ?: sizes.minByOrNull(::area)!!
    }
}
