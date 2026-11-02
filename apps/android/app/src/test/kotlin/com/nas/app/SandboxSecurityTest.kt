package com.nas.app

import com.nas.app.security.PathSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

class SandboxSecurityTest {

    @Test
    fun testAdversarialSandboxCases() {
        val tempDir = Files.createTempDirectory("nasend_android_test_sandbox_${UUID.randomUUID()}").toFile()
        try {
            val shareDir = File(tempDir, "share").apply { mkdirs() }
            val siblingDir = File(tempDir, "share-other").apply { mkdirs() }

            val secretFile = File(tempDir, "secret.txt").apply { writeText("confidential") }
            val siblingFile = File(siblingDir, "sibling_secret.txt").apply { writeText("sibling confidential") }
            val validFile = File(shareDir, "hello.txt").apply { writeText("hello world") }

            // 1. Valid file access
            val res = PathSecurity.sanitizePath(shareDir, "hello.txt")
            assertNotNull(res)
            assertEquals(validFile.canonicalPath, res.canonicalPath)

            // 2. Traversal: ../secret.txt
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "../secret.txt")
            }

            // 3. Traversal: a/../../secret.txt
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "a/../../secret.txt")
            }

            // 4. Backslash traversal: ..\secret.txt
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "..\\secret.txt")
            }

            // 5. URL-encoded traversal: %2e%2e%2f
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "%2e%2e%2fsecret.txt")
            }

            // 6. Absolute Unix-style path: /secret.txt
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "/secret.txt")
            }

            // 7. Windows drive path: C:\Windows
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "C:\\Windows\\System32")
            }
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "C:secret.txt")
            }

            // 8. UNC path: \\server\share
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "\\\\127.0.0.1\\share\\test")
            }
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "//127.0.0.1/share/test")
            }

            // 9. Sibling named with the same prefix as the share: share vs share-other
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "../share-other/sibling_secret.txt")
            }

            // 10. Nonexistent nested upload destination inside share
            val nestedUpload = PathSecurity.sanitizePath(shareDir, "folder1/folder2/new_file.txt")
            assertNotNull(nestedUpload)

            // 11. Unicode filenames
            val unicodeFile1 = PathSecurity.sanitizePath(shareDir, "résumé_2026.pdf")
            assertNotNull(unicodeFile1)
            val unicodeFile2 = PathSecurity.sanitizePath(shareDir, "δια_report.docx")
            assertNotNull(unicodeFile2)

            // 12. Empty path
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "")
            }
            assertThrows(SecurityException::class.java) {
                PathSecurity.sanitizePath(shareDir, "   ")
            }

            // 13. Filename safety: Windows reserved names
            assertFalse(PathSecurity.isSafeFilename("CON"))
            assertFalse(PathSecurity.isSafeFilename("con.txt"))
            assertFalse(PathSecurity.isSafeFilename("aux.json"))
            assertFalse(PathSecurity.isSafeFilename("nul.tar.gz"))
            assertFalse(PathSecurity.isSafeFilename("com1.dat"))

            // 14. Filename safety: Trailing dots and spaces
            assertFalse(PathSecurity.isSafeFilename("file.txt."))
            assertFalse(PathSecurity.isSafeFilename("file.txt "))

            // 15. Filename safety: Max length (255 valid, 256 invalid)
            val name255 = "a".repeat(255)
            val name256 = "a".repeat(256)
            assertTrue(PathSecurity.isSafeFilename(name255))
            assertFalse(PathSecurity.isSafeFilename(name256))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
