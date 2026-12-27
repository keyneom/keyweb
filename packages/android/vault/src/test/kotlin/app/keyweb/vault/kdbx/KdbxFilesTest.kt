package app.keyweb.vault.kdbx

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Files come across, and any that can't are named.
 *
 * The web's `keepass-files.test.ts` reads the same two databases and expects
 * the same. The older one has a file locked with the passwords' own running
 * key, which this reader used to skip: every password after it was imported as
 * noise, and nothing said so.
 */
class KdbxFilesTest {

    private fun both(check: (KdbxFile) -> Unit) {
        for (version in listOf(3, 4)) {
            val bytes = File("../../../fixtures/keepass-files-v$version.kdbx").readBytes()
            check(KdbxReader.read(bytes, "correct horse battery staple"))
        }
    }

    @Test
    fun `come across from every kind of place`() = both { file ->
        assertEquals(
            mapOf(
                "Passport" to listOf("passport.png" to 3000, "codes.txt" to 20),
                "Also has the passport" to listOf("the same scan.png" to 3000),
                "Names" to listOf("résumé – final.pdf" to 500, "LICENSE" to 4),
                "Nothing in it" to emptyList(),
                "In no folder" to listOf("loose.bin" to 64),
                "Had a file once" to emptyList(),
                "Written last" to emptyList(),
            ),
            file.entries.associate { entry -> entry.title to entry.attachments.map { it.name to it.bytes } },
        )
        assertEquals(6, file.files)
        assertEquals(6588, file.fileBytes)
    }

    @Test
    fun `leave the passwords after them readable`() = both { file ->
        val passwords = file.entries.associate { it.title to it.password }
        assertEquals("one", passwords["Passport"])
        assertEquals("two", passwords["Also has the passport"])
        assertEquals("still readable", passwords["Written last"])
        val codes = file.entries.flatMap { it.attachments }.single { it.name == "codes.txt" }
        assertEquals("1111-2222\n3333-4444\n", String(Base64.getDecoder().decode(codes.data)))
    }

    @Test
    fun `are the same file when they are the same bytes`() = both { file ->
        assertEquals(
            1,
            file.entries.flatMap { it.attachments }.filter { it.bytes == 3000 }.map { it.blobId }.toSet().size,
        )
    }

    @Test
    fun `are named when there is nothing in them, and counted when only the past has them`() =
        both { file ->
            assertEquals(listOf(KdbxUnreadable("Nothing in it", "empty.txt")), file.unreadable)
            assertEquals(1, file.pastFiles)
            assertEquals(emptyList(), file.oversized)
        }
}
