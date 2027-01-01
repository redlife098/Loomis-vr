package com.loomis.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomCatalogTest {
    @Test fun roundTripsCatalog() {
        val cat = RoomCatalog(activeId = "office")
        cat.addOrUpdate(RoomProfile("default", "Living Room", 100L, 6, 1200, 2))
        cat.addOrUpdate(RoomProfile("office", "Desk | Office", 200L, 4, 800, 1))
        val back = RoomCatalog.parse(cat.format())
        assertNotNull(back)
        assertEquals("office", back!!.activeId)
        assertEquals(2, back.rooms.size)
        assertEquals("Desk   Office", back.rooms[1].name)
        assertEquals(800, back.rooms[1].pointCount)
    }

    @Test fun renameRemoveAndNextIdBehaveSafely() {
        val cat = RoomCatalog(activeId = "desk")
        cat.addOrUpdate(RoomProfile("desk", "Desk"))
        assertEquals("desk_2", cat.nextId("Desk"))
        assertTrue(cat.rename("desk", "Study"))
        assertEquals("Study", cat.active()?.name)
        cat.addOrUpdate(RoomProfile("lounge", "Lounge"))
        assertNotNull(cat.remove("desk"))
        assertEquals("lounge", cat.activeId)
        assertNull(RoomCatalog.parse("wrong 1"))
    }
}
