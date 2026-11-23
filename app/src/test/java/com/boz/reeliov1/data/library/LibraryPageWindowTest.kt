package com.boz.reeliov1.data.library

import org.junit.Assert.*
import org.junit.Test

class LibraryPageWindowTest {
    @Test fun recordsAreBoundedAndEvictedPagesCanBeReadInBothDirections() {
        val window = LibraryPageWindow<Int> { it.toString() }
        window.replace(listOf(0,1),"1")
        for (page in 1..8) window.append("$page",listOf(page*2,page*2+1),"${page+1}")
        assertEquals((8..17).toList(),window.items)
        assertTrue(window.hasPrevious);assertEquals("3",window.previousCursor)
        for (page in 3 downTo 0) {
            val cursor = page.takeIf { it>0 }?.toString()
            window.prepend(cursor,listOf(page*2,page*2+1),"${page+1}")
            assertTrue(window.items.size<=10)
        }
        assertFalse(window.hasPrevious);assertEquals((0..9).toList(),window.items);assertEquals("5",window.nextCursor)
        window.append("5",listOf(9,10,11),"6")
        assertEquals(window.items.distinct(),window.items)
        window.replace(listOf(99),null);assertEquals(listOf(99),window.items);assertFalse(window.hasPrevious);assertNull(window.nextCursor)
    }
    @Test fun refreshSwapsRetainedSpanAndKeepsEarlierCursorsUnlessItStartsAtPageOne() {
        val window = LibraryPageWindow<Int> { it.toString() }
        window.replace(listOf(0),"1")
        for (page in 1..6) window.append("$page",listOf(page),"${page+1}")
        assertEquals("2",window.retainedFrom);assertEquals(5,window.retainedCount);assertEquals("1",window.previousCursor)
        window.refresh(listOf(LibraryPageWindow.Chunk("2","4",listOf(2,3)),LibraryPageWindow.Chunk("4",null,listOf(4))))
        assertEquals(listOf(2,3,4),window.items);assertTrue(window.hasPrevious);assertNull(window.nextCursor)
        window.refresh(listOf(LibraryPageWindow.Chunk(null,"9",listOf(0))))
        assertFalse(window.hasPrevious);assertEquals("9",window.nextCursor);assertNull(window.retainedFrom)
    }
    @Test fun retainedCursorsRememberTheirScope() {
        val window = LibraryPageWindow<Int> { it.toString() }
        assertNull(window.scope)
        window.refresh(listOf(LibraryPageWindow.Chunk(null,"1",listOf(0))),"old");assertEquals("old",window.scope)
        window.append("1",listOf(1),null);assertEquals("old",window.scope)
        // A mid-window span can only be refreshed under the scope that issued its cursors.
        assertThrows(IllegalArgumentException::class.java) { window.refresh(listOf(LibraryPageWindow.Chunk("1",null,listOf(1))),"new") }
        window.refresh(listOf(LibraryPageWindow.Chunk(null,null,listOf(5))),"new");assertEquals("new",window.scope)
        window.replace(emptyList(),null);assertNull(window.scope)
    }
}
