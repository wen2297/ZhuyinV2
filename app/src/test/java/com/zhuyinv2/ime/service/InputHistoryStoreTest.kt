package com.zhuyinv2.ime.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InputHistoryStoreTest {

    private fun tempStore(): Pair<InputHistoryStore, File> {
        val dir = Files.createTempDirectory("history-test").toFile()
        val file = File(dir, InputHistoryStore.FILE_NAME)
        return InputHistoryStore(file) to file
    }

    @Test
    fun `records newest first and collapses consecutive duplicates`() {
        val (store, _) = tempStore()
        assertTrue(store.record("今天晚上"))
        assertFalse(store.record("今天晚上"))
        assertTrue(store.record("hello"))
        assertFalse(store.record("   "))
        assertEquals(listOf("hello", "今天晚上"), store.snapshot())
    }

    @Test
    fun `caps at max entries dropping oldest`() {
        val (store, _) = tempStore()
        repeat(InputHistoryStore.MAX_ENTRIES + 25) { store.record("詞$it") }
        assertEquals(InputHistoryStore.MAX_ENTRIES, store.size())
        assertEquals("詞${InputHistoryStore.MAX_ENTRIES + 24}", store.snapshot().first())
    }

    @Test
    fun `persist reload and clear round trip`() {
        val (store, file) = tempStore()
        store.record("台北車站")
        store.persist()
        val reloaded = InputHistoryStore(file).apply { load() }
        assertEquals(listOf("台北車站"), reloaded.snapshot())
        reloaded.clear()
        assertEquals(0, reloaded.size())
        assertFalse(file.exists())
    }
}
