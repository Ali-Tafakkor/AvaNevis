package org.avanevis.mobile

/** Reorder pending files without displacing completed results or failed imports. */
internal fun List<QueueItem>.waitingNeighbor(index: Int, direction: Int): Int? {
    if (getOrNull(index)?.status != JobStatus.WAITING || (direction != -1 && direction != 1)) return null
    var other = index + direction
    while (other in indices) {
        if (this[other].status == JobStatus.WAITING) return other
        other += direction
    }
    return null
}
