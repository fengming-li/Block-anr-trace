package com.anr.trace.utils

import com.anr.trace.AnrEvent
import com.anr.trace.AnrState
import com.anr.trace.ConfirmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class UtilsTest {
    private class Defaults {
        var label: String = "default"
        var values: List<String> = listOf("default")
    }

    @Test
    fun `local serializer keeps event fields and omits nulls`() {
        val event = AnrEvent(
            eventId = "event",
            processName = "test",
            state = AnrState.BLOCK,
            confirmSource = ConfirmSource.NONE,
        )
        val json = event.toJson()
        assertEquals("event", json.fromLocalJson<AnrEvent>()?.eventId)
        assertFalse(json.contains("\"scene\""))
        assertFalse(json.contains("\"signalEvidence\""))
        assertEquals("null", (null as Any?).toJson())
    }

    @Test
    fun `null fields preserve defaults only when requested`() {
        val json = """{"label":null,"values":null}"""
        val defaults = json.fromLocalJson<Defaults>()!!
        assertEquals("default", defaults.label)
        assertEquals(listOf("default"), defaults.values)
        assertNull(json.fromLocalJson<Defaults>(ignoreNull = false)?.label)
    }

    @Test
    fun `strings accept primitive and structured values`() {
        assertEquals("true", "true".fromLocalJson<String>())
        assertEquals("12", "12".fromLocalJson<String>())
        assertEquals("{\"nested\":null}", """{"nested":null}""".fromLocalJson<String>())
        assertEquals("{\"nested\":null}", """{"label":{"nested":null}}""".fromLocalJson<Defaults>()?.label)
        assertEquals("[1,2]", "[1,2]".fromLocalJson<String>())
    }

    @Test
    fun `generic collections remove null entries and keep element types`() {
        val values = """[{"label":"first"},null,{"label":null}]"""
            .fromLocalJsonByType<List<Defaults>>()!!
        assertEquals(2, values.size)
        assertEquals("first", values[0].label)
        assertEquals("default", values[1].label)
    }

    @Test
    fun `malformed input returns null`() {
        assertNull("{".fromLocalJson<Defaults>())
    }
}
