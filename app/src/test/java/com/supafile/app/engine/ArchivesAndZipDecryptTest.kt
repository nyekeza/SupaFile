package com.supafile.app.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Tests archive and ZIP decryption behavior. */
class ArchivesAndZipDecryptTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun compoundTarAndLibArchiveDetection() {
        assertEquals("backup" to ".tar.zst", Archives.splitNameAndExtension("backup.tar.zst"))
        assertEquals("kernel-6.12" to ".tar.xz", Archives.splitNameAndExtension("kernel-6.12.tar.xz"))
        assertEquals("logs" to ".tar.bz2", Archives.splitNameAndExtension("logs.tar.bz2"))
        assertEquals("report.final" to ".pdf", Archives.splitNameAndExtension("report.final.pdf"))
        assertEquals(".nomedia" to "", Archives.splitNameAndExtension(".nomedia"))

        assertEquals("backup", Archives.archiveStem(File("backup.tar.zst")))
        assertEquals("release", Archives.archiveStem(File("release.tzst")))
        assertEquals("bundle", Archives.archiveStem(File("bundle.tbz2")))
        assertEquals("photos", Archives.archiveStem(File("photos.7z")))
        assertEquals("comic", Archives.archiveStem(File("comic.cbr")))

        assertEquals(Archives.Kind.TAR_GZ, Archives.detectKind(File("src.tar.gz")))
        assertEquals(Archives.Kind.LIBARCHIVE, Archives.detectKind(File("src.tar.xz")))
        assertEquals(Archives.Kind.LIBARCHIVE, Archives.detectKind(File("src.tar.zst")))
        assertEquals(Archives.Kind.LIBARCHIVE, Archives.detectKind(File("archive.7z")))
        assertEquals(Archives.Kind.LIBARCHIVE, Archives.detectKind(File("part1.rar")))
        assertEquals(Archives.Kind.LIBARCHIVE, Archives.detectKind(File("ubuntu.iso")))
        assertEquals(Archives.Kind.LIBARCHIVE_RAW, Archives.detectKind(File("dump.sql.zst")))
        assertEquals(Archives.Kind.LIBARCHIVE_RAW, Archives.detectKind(File("image.img.xz")))
        assertEquals(Archives.Kind.ZIP, Archives.detectKind(File("app.apk")))
        assertNull(Archives.detectKind(File("movie.mp4")))

        assertTrue(Archives.isBrowsableArchive(File("photos.7z")))
        assertTrue(Archives.isBrowsableArchive(File("backup.tar.zst")))
        assertTrue(Archives.isInspectableArchive(File("pkg.deb")))
        assertFalse(Archives.isBrowsableArchive(File("app.apk")))
        assertTrue(Archives.isInspectableArchive(File("app.apk")))
    }

    @Test
    fun parseVirtualUriRoundTrip() {
        val archive = File("/storage/emulated/0/Download/project.7z")
        val uri = "archive://${archive.absolutePath}!/docs/2026/spec.md"
        val parsed = Archives.parseVirtualUri(uri)
        assertNotNull(parsed)
        assertEquals(archive.absolutePath, parsed!!.first.absolutePath)
        assertEquals("docs/2026/spec.md", parsed.second)

        assertNull(Archives.parseVirtualUri("/storage/emulated/0/Download/project.7z"))
        assertNull(Archives.parseVirtualUri("archive:///storage/emulated/0/Download/project.7z!/"))
    }

    @Test
    fun zipInspectThumbAndExtractWithSingleRootUnwrap() {
        val zipFile = tempFolder.newFile("demo.zip")
        val helloBytes = "Hello SupaFile UTF-8 🚀".toByteArray(StandardCharsets.UTF_8)
        val imgBytes = ByteArray(256) { (it and 0xFF).toByte() }

        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("MyProject/README.md"))
            zos.write(helloBytes)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("MyProject/assets/logo.png"))
            zos.write(imgBytes)
            zos.closeEntry()
        }

        val inspectRes = Archives.inspect(zipFile)
        assertTrue(inspectRes is Archives.LoadResult.Ok)
        val summary = (inspectRes as Archives.LoadResult.Ok).summary
        assertEquals(2, summary.fileCount)
        assertEquals("MyProject", summary.singleRootFolder)
        assertEquals("ZIP", summary.formatLabel)

        val rootItems = Archives.listLevel(summary, "")
        assertEquals(1, rootItems.size)
        assertTrue(rootItems[0].isDirectory)
        assertEquals("MyProject", rootItems[0].name)

        val thumbUri = "archive://${zipFile.absolutePath}!/MyProject/assets/logo.png"
        val thumbRead = Archives.readEntryBytesForThumb(thumbUri)
        assertArrayEquals(imgBytes, thumbRead)

        val outDir = File(tempFolder.root, "extracted_demo")
        val outcome = Archives.extract(
            archiveFile = zipFile,
            destDir = outDir,
            stripPrefix = "MyProject/"
        )
        assertEquals(2, outcome.filesExtracted)
        assertFalse(outcome.cancelled)
        assertArrayEquals(helloBytes, File(outDir, "README.md").readBytes())
        assertArrayEquals(imgBytes, File(outDir, "assets/logo.png").readBytes())
    }

    @Test
    fun zipSlipTraversalEntriesAreBlockedDuringExtraction() {
        val evilZip = tempFolder.newFile("evil.zip")
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../escaped.txt"))
            zos.write("pwned".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("safe/nested/../../outside.sh"))
            zos.write("rm -rf".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("safe/inside.txt"))
            zos.write("clean".toByteArray())
            zos.closeEntry()
        }

        val destDir = File(tempFolder.root, "sandbox/out")
        val outcome = Archives.extract(evilZip, destDir)
        assertEquals(1, outcome.filesExtracted)
        assertTrue(File(destDir, "safe/inside.txt").isFile)
        assertFalse(File(tempFolder.root, "escaped.txt").exists())
        assertFalse(File(tempFolder.root, "sandbox/outside.sh").exists())
    }

    @Test
    fun gzipSingleStreamInspectAndExtract() {
        val gzFile = tempFolder.newFile("notes.txt.gz")
        val payload = "Compressed single stream content\nLine 2".toByteArray(StandardCharsets.UTF_8)
        GZIPOutputStream(FileOutputStream(gzFile)).use { gz ->
            gz.write(payload)
        }

        val res = Archives.inspect(gzFile)
        assertTrue(res is Archives.LoadResult.Ok)
        val summary = (res as Archives.LoadResult.Ok).summary
        assertEquals(1, summary.fileCount)
        assertEquals("notes.txt", summary.entries.single().normalizedPath)

        val outDir = File(tempFolder.root, "gz_out")
        val outcome = Archives.extract(gzFile, outDir)
        assertEquals(1, outcome.filesExtracted)
        assertArrayEquals(payload, File(outDir, "notes.txt").readBytes())
    }
}

