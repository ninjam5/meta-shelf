package dev.questshelf.ui

import dev.questshelf.storage.AppSize
import org.junit.Assert.assertEquals
import org.junit.Test

class StorageTextTest {

    private val mb = 1024L * 1024

    @Test
    fun sizeBreakdownLeavesOutZeroParts() {
        assertEquals("App 12.0 MB", sizeBreakdown(AppSize(12 * mb, 0, 0, exact = false)))
        assertEquals("App 12.0 MB  ·  Game data 30.0 MB", sizeBreakdown(AppSize(12 * mb, 0, 30 * mb, exact = false)))
        assertEquals("App 12.0 MB", sizeBreakdown(AppSize(12 * mb, 0, 0, exact = true)))
        assertEquals("App 12.0 MB  ·  Saves and data 2.0 MB", sizeBreakdown(AppSize(12 * mb, 2 * mb, 0, exact = true)))
        assertEquals("", sizeBreakdown(AppSize(0, 0, 0, exact = true)))
    }

    @Test
    fun appNameListIsCappedWithACount() {
        assertEquals("•  A\n•  B", appNameList(listOf("A", "B")))
        // Up to six names are shown in full; past that five and a count, so it never ends in "and 1 more".
        assertEquals(6, appNameList(listOf("A", "B", "C", "D", "E", "F")).lines().size)
        val long = appNameList(listOf("A", "B", "C", "D", "E", "F", "G", "H")).lines()
        assertEquals(listOf("•  A", "•  B", "•  C", "•  D", "•  E", "•  and 3 more"), long)
    }
}
