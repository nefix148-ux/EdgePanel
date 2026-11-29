package com.example.edgepanel

import org.junit.Assert.assertEquals
import org.junit.Test

class PinsTest {

    @Test
    fun parse_nullAndEmpty_giveEmptyList() {
        assertEquals(emptyList<String>(), Pins.parse(null))
        assertEquals(emptyList<String>(), Pins.parse(""))
    }

    @Test
    fun parse_readsFormatOfOldVersions() {
        assertEquals(listOf("com.a", "org.b"), Pins.parse("com.a,org.b"))
    }

    @Test
    fun parse_skipsEmptyItems() {
        assertEquals(listOf("com.a", "org.b"), Pins.parse(",com.a,,org.b,"))
    }

    @Test
    fun serialize_isCommaSeparatedAndRoundTrips() {
        val list = listOf("com.one", "com.two", "com.three")
        assertEquals("com.one,com.two,com.three", Pins.serialize(list))
        assertEquals(list, Pins.parse(Pins.serialize(list)))
        assertEquals("", Pins.serialize(emptyList()))
    }

    @Test
    fun add_appendsAndSkipsDuplicates() {
        assertEquals(listOf("a", "b"), Pins.add(listOf("a"), "b"))
        assertEquals(listOf("a", "b"), Pins.add(listOf("a", "b"), "a"))
    }

    @Test
    fun remove_dropsPackageAndKeepsOrder() {
        assertEquals(listOf("a", "c"), Pins.remove(listOf("a", "b", "c"), "b"))
        assertEquals(listOf("a"), Pins.remove(listOf("a"), "missing"))
    }

    @Test
    fun insert_putsPackageBackAtItsPlace() {
        assertEquals(listOf("a", "b", "c"), Pins.insert(listOf("a", "c"), 1, "b"))
        assertEquals(listOf("b", "a"), Pins.insert(listOf("a"), 0, "b"))
    }

    @Test
    fun insert_clampsIndexAndSkipsDuplicates() {
        assertEquals(listOf("a", "b"), Pins.insert(listOf("a"), 99, "b"))
        assertEquals(listOf("b", "a"), Pins.insert(listOf("a"), -1, "b"))
        assertEquals(listOf("a", "b"), Pins.insert(listOf("a", "b"), 0, "b"))
    }

    @Test
    fun removeThenInsert_restoresOriginalOrder() {
        val original = listOf("a", "b", "c", "d")
        val index = original.indexOf("c")
        assertEquals(original, Pins.insert(Pins.remove(original, "c"), index, "c"))
    }
}
