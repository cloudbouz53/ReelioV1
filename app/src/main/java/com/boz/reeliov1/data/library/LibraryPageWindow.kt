package com.boz.reeliov1.data.library

/** Retains five pages of cards; older cursor tokens allow scrolling back without retaining records. */
internal class LibraryPageWindow<T>(private val id: (T) -> String) {
    data class Chunk<T>(val cursor: String?, val next: String?, val items: List<T>)
    private val pages = ArrayDeque<Chunk<T>>()
    private val earlier = ArrayDeque<String?>()
    val hasPrevious get() = earlier.isNotEmpty()
    val previousCursor get() = earlier.lastOrNull()
    val nextCursor get() = pages.lastOrNull()?.next
    val items get() = pages.flatMap { it.items }.distinctBy(id)
    /** Refetching [retainedCount] chunks from [retainedFrom] rebuilds the current span (keyset cursors survive deletes). */
    val retainedFrom get() = pages.firstOrNull()?.cursor
    val retainedCount get() = pages.size.coerceAtLeast(1)
    /** The query/order (or source) every retained cursor was issued for; the backend rejects them under another. */
    var scope: Any? = null
        private set

    fun replace(items: List<T>, next: String?, scope: Any? = null) {
        pages.clear(); earlier.clear(); pages.addLast(Chunk(null, next, items)); this.scope = scope
    }
    /** Swaps in a span refetched under [scope]. Earlier cursors stay unless the span now starts at page 1. */
    fun refresh(chunks: List<Chunk<T>>, scope: Any? = this.scope) {
        require(chunks.isNotEmpty())
        require(chunks.first().cursor == null || scope == this.scope)
        if (chunks.first().cursor == null) earlier.clear()
        pages.clear(); pages.addAll(chunks.take(5)); this.scope = scope
    }
    fun append(cursor: String?, items: List<T>, next: String?) {
        pages.addLast(Chunk(cursor, next, items))
        if (pages.size > 5) earlier.addLast(pages.removeFirst().cursor)
    }
    fun prepend(cursor: String?, items: List<T>, next: String?) {
        check(earlier.isNotEmpty() && earlier.last() == cursor)
        earlier.removeLast(); pages.addFirst(Chunk(cursor, next, items))
        if (pages.size > 5) pages.removeLast()
    }
}
