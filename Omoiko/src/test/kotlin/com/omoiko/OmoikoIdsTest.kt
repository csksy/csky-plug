package com.omoiko

import org.junit.Assert.assertEquals
import org.junit.Test

class OmoikoIdsTest {

    @Test
    fun `title codes decode to anilist ids`() {
        assertEquals(20, OmoikoIds.titleId("ai47gf"))
        assertEquals(21, OmoikoIds.titleId("2fjn88"))
        assertEquals(195539, OmoikoIds.titleId("g85bfy"))
        assertEquals(195604, OmoikoIds.titleId("c18fo3"))
    }

    @Test
    fun `episode codes match the site`() {
        assertEquals("24omwj", OmoikoIds.epCode(195539, 1))
        assertEquals("1729kd", OmoikoIds.epCode(20, 1))
        assertEquals("3h72ro", OmoikoIds.epCode(21, 1))
    }

    @Test
    fun `invalid codes decode to zero`() {
        assertEquals(0, OmoikoIds.titleId("xyz"))
        assertEquals(0, OmoikoIds.titleId(""))
        assertEquals(0, OmoikoIds.titleId("ZZZZZZ"))
    }
}
