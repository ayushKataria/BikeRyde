package com.ayushkataria.bikeryde.ride

/**
 * Keeps an evenly spread selection of a route's points, at most [maxPoints] plus the last one, as
 * they are read one by one. Enough for its rough shape, without ever holding the whole route.
 */
class RouteSampler(private val maxPoints: Int) {
    private var kept = mutableListOf<RidePoint>()
    private var stride = 1
    private var count = 0
    private var last: RidePoint? = null

    /** The selection so far, with the route's actual first and last point. */
    val points: List<RidePoint>
        get() = if (count == 0 || (count - 1) % stride == 0) kept.toList() else kept + listOfNotNull(last)

    fun add(point: RidePoint) {
        if (count % stride == 0) {
            if (kept.size == maxPoints) {
                kept = kept.filterIndexedTo(mutableListOf()) { i, _ -> i % 2 == 0 }
                stride *= 2
            }
            if (count % stride == 0) kept += point
        }
        last = point
        count++
    }
}
