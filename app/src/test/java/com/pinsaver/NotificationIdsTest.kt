package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationIdsTest {

    @Test
    fun `result ids are unique across a full range and never equal foreground id`() {
        val ids = (0 until NotificationIds.RESULT_ID_RANGE).map { NotificationIds.resultId(it) }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.none { it == NotificationIds.FOREGROUND_ID })
        assertTrue(ids.all { it >= NotificationIds.RESULT_ID_BASE })
    }

    @Test
    fun `sequence wraps predictably and handles non-positive input`() {
        assertEquals(NotificationIds.resultId(0), NotificationIds.resultId(NotificationIds.RESULT_ID_RANGE))
        assertEquals(NotificationIds.resultId(0), NotificationIds.resultId(-NotificationIds.RESULT_ID_RANGE))
        assertTrue(NotificationIds.resultId(-1) != NotificationIds.FOREGROUND_ID)
    }

    @Test
    fun `consecutive jobs never share a result id`() {
        val a = NotificationIds.resultId(0)
        val b = NotificationIds.resultId(1)
        val c = NotificationIds.resultId(2)
        assertEquals(3, setOf(a, b, c).size)
    }
}
