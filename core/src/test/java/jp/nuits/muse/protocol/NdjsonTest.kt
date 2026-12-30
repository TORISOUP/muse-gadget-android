package jp.nuits.muse.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NdjsonTest {
    @Test fun handlesEverySplitIncludingMultibyteAndCrLf() = runBlocking {
        val bytes = "\r\n {\"a\":\"☎😀\"}\r\n\t\n{\"a\":\"b\"}\n".encodeToByteArray()
        for (at in 0..bytes.size) {
            val reader = NdjsonReader(100)
            val values = mutableListOf<String>()
            for (chunk in listOf(bytes.copyOf(at), bytes.copyOfRange(at, bytes.size))) {
                reader.feed(chunk) { values.add(it.getString("a")) }
            }
            reader.finish()
            assertEquals(listOf("☎😀", "b"), values)
        }
    }

    @Test fun boundsCountLfAndRejectTruncationInvalidJsonAndUtf8() {
        runBlocking { NdjsonReader(3).feed("{}\n".encodeToByteArray()) { true } }
        assertThrows(Exception::class.java) {
            runBlocking { NdjsonReader(2).feed("{}\n".encodeToByteArray()) { true } }
        }
        for (input in listOf("{}", "[]\n", "1\n", "{x:1}\n", "{'x':0}\n", "{}{}\n", "/*x*/{}\n",
            "{\"x\":1,}\n", "{\"x\":true} bad\n", "  ").map(String::encodeToByteArray) +
            listOf("{\"x\":\"".encodeToByteArray() + byteArrayOf(-1) + "\"}\n".encodeToByteArray())) {
            assertThrows(Exception::class.java) {
                runBlocking {
                    val reader = NdjsonReader(32)
                    reader.feed(input) { true }
                    reader.finish()
                }
            }
        }
    }

    @Test fun acceptsFragmentedUtf8BomAndRejectsUtf16AndSurrogates() = runBlocking {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val stream = bom + "{\"msg\":\"日本語\"}\n".encodeToByteArray() + bom + "{\"msg\":\"次\"}\n".encodeToByteArray()
        val reader = NdjsonReader(128)
        val got = mutableListOf<String>()
        for (b in stream) {
            reader.feed(byteArrayOf(b)) { got.add(it.getString("msg")) }
        }
        reader.finish()
        assertEquals(listOf("日本語", "次"), got)

        val utf16be = "{\"a\":1}\n".toByteArray(Charsets.UTF_16BE)
        val loneSurrogate = "{\"a\":\"".encodeToByteArray() +
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()) + "\"}\n".encodeToByteArray()
        val bareBomLine = bom + "\n".encodeToByteArray()
        for (bad in listOf(utf16be, loneSurrogate, bareBomLine)) {
            assertThrows(Exception::class.java) {
                runBlocking {
                    val r = NdjsonReader(128)
                    r.feed(bad) { true }
                    r.finish()
                }
            }
        }
    }
}
