package moe.shizuku.manager.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AppDataArchiveTest {

    @Test
    fun `parseManifest accepts valid v1 archive manifest`() {
        val json = """
            {
              "format": "shizuku-next-app-data",
              "version": 1,
              "package": "com.example.app",
              "sections": ["data", "obb"]
            }
        """.trimIndent()
        val manifest = AppDataArchive.parseManifest(json)
        assertNotNull(manifest)
        assertEquals("com.example.app", manifest!!.packageName)
        assertEquals(listOf("data", "obb"), manifest.sections)
    }

    @Test
    fun `parseManifest rejects wrong format version duplicate or unknown sections`() {
        assertNull(AppDataArchive.parseManifest("not json"))
        assertNull(AppDataArchive.parseManifest("""{"format":"other","version":1,"package":"a.b","sections":["data"]}"""))
        assertNull(AppDataArchive.parseManifest("""{"format":"shizuku-next-app-data","version":2,"package":"a.b","sections":["data"]}"""))
        assertNull(AppDataArchive.parseManifest("""{"format":"shizuku-next-app-data","version":1,"package":"   ","sections":["data"]}"""))
        assertNull(AppDataArchive.parseManifest("""{"format":"shizuku-next-app-data","version":1,"package":"a.b","sections":[]}"""))
        assertNull(AppDataArchive.parseManifest("""{"format":"shizuku-next-app-data","version":1,"package":"a.b","sections":["data","data"]}"""))
        assertNull(AppDataArchive.parseManifest("""{"format":"shizuku-next-app-data","version":1,"package":"a.b","sections":["internal"]}"""))
    }

    @Test
    fun `targetFor resolves per-user data and obb roots`() {
        assertEquals("/storage/emulated/0/Android/data/com.example.app", AppDataArchive.targetFor(0, "com.example.app", "data"))
        assertEquals("/storage/emulated/10/Android/obb/com.example.app", AppDataArchive.targetFor(10, "com.example.app", "obb"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `targetFor rejects dot dot traversal`() {
        AppDataArchive.targetFor(0, "..", "data")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `targetFor rejects dot package`() {
        AppDataArchive.targetFor(0, ".", "data")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `targetFor rejects nul byte in package name`() {
        AppDataArchive.targetFor(0, "com.example\u0000app", "data")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `targetFor rejects slash in package name`() {
        AppDataArchive.targetFor(0, "com.example/evil", "data")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `targetFor rejects backslash in package name`() {
        AppDataArchive.targetFor(0, "com.example\\evil", "data")
    }
}
