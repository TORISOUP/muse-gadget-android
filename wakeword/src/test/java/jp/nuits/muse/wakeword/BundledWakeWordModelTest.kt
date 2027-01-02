package jp.nuits.muse.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class BundledWakeWordModelTest {
    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "native/wakeword").isDirectory) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate muse-gadget-android repository root")
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val first = needle[0]
        val limit = haystack.size - needle.size
        outer@ for (i in 0..limit) {
            if (haystack[i] != first) continue
            for (j in 1 until needle.size) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    @Test
    fun bundledModelMatchesManifestAttributionAndJniLibraries() {
        val root = findRepoRoot()
        val pteFile = File(root, "native/wakeword/models/hey_muse_ja_en.pte")
        val manifestFile = File(root, "native/wakeword/models/hey_muse_ja_en.json")
        assertTrue("Missing bundled .pte model", pteFile.isFile)
        assertTrue("Missing bundled model manifest", manifestFile.isFile)

        val pteBytes = pteFile.readBytes()
        val manifest = manifestFile.readText(Charsets.UTF_8)
        assertFalse(
            "Smoke-test model must never be bundled",
            Regex(""""smoke"\s*:\s*true""").containsMatchIn(manifest),
        )
        val expectedSize = Regex(""""pte_size"\s*:\s*(\d+)""").find(manifest)?.groupValues?.get(1)?.toInt()
        val expectedSha = Regex(""""pte_sha256"\s*:\s*"([0-9a-f]{64})"""").find(manifest)?.groupValues?.get(1)
        val stateBytes = Regex(""""state_bytes"\s*:\s*(\d+)""").find(manifest)?.groupValues?.get(1)?.toInt()

        assertEquals(expectedSize, pteBytes.size)
        assertEquals(2160, stateBytes)
        val actualSha = MessageDigest.getInstance("SHA-256").digest(pteBytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, actualSha)

        for (abi in listOf("armeabi-v7a", "arm64-v8a")) {
            val soFile = File(root, "wakeword/src/main/jniLibs/$abi/libmuse_wakeword.so")
            assertTrue("Missing prebuilt JNI library for $abi", soFile.isFile)
            val offset = indexOfBytes(soFile.readBytes(), pteBytes)
            assertTrue("Bundled hey_muse_ja_en.pte bytes not found in $abi/libmuse_wakeword.so", offset >= 0)
            assertEquals("Embedded .pte in $abi/libmuse_wakeword.so must be 16-byte aligned", 0, offset % 16)
        }

        val attribution = File(root, "licenses/wakeword/ATTRIBUTION.md")
        val notices = File(root, "THIRD_PARTY_NOTICES.md")
        assertTrue("Missing licenses/wakeword/ATTRIBUTION.md", attribution.isFile)
        val attributionText = attribution.readText(Charsets.UTF_8)
        for (credit in listOf("Kokoro", "Piper", "tiny-voca-ja", "tohoku-f01")) {
            assertTrue("Expected $credit in wakeword ATTRIBUTION.md", attributionText.contains(credit))
        }
        assertTrue(
            "Expected hey_muse_ja_en.pte reference in THIRD_PARTY_NOTICES.md",
            notices.readText(Charsets.UTF_8).contains("hey_muse_ja_en.pte"),
        )
    }
}
