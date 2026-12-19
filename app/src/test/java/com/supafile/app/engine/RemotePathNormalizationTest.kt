package com.supafile.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URL

/** Tests remote path normalization. */
class RemotePathNormalizationTest {

    @Test
    fun normalizeAndJoinRemotePaths() {
        assertEquals("/", RemoteClient.normalizeRemotePath(""))
        assertEquals("/", RemoteClient.normalizeRemotePath("   /   "))
        assertEquals("/Nextcloud/Photos", RemoteClient.normalizeRemotePath("Nextcloud//Photos/"))
        assertEquals("/Documents/2026", RemoteClient.joinRemotePath("/Documents/", "/2026/"))
        assertEquals("/readme.txt", RemoteClient.joinRemotePath("/", "readme.txt"))
    }

    @Test
    fun percentDecodePathKeepsPlusLiteralAndDecodesUtf8() {
        assertEquals("/C++ notes/café.pdf", RemoteClient.percentDecodePath("/C++%20notes/caf%C3%A9.pdf"))
        assertEquals("/a+b/c", RemoteClient.percentDecodePath("/a%2Bb/c"))
        assertEquals("/plain/name", RemoteClient.percentDecodePath("/plain/name"))
        assertEquals("/bad%zz", RemoteClient.percentDecodePath("/bad%zz"))
    }

    @Test
    fun resolveWebdavHrefHandlesAbsoluteRelativeAndFullUrls() {
        val base = URL("https://nas.local/remote.php/dav/files/me/Photos/")
        assertEquals(
            "/remote.php/dav/files/me/Photos/",
            RemoteClient.resolveWebdavHrefPath(base, "/remote.php/dav/files/me/Photos/")
        )
        assertEquals(
            "/remote.php/dav/files/me/Photos/a%20b.txt",
            RemoteClient.resolveWebdavHrefPath(base, "a%20b.txt")
        )
        assertEquals(
            "/dav/files/me/Photos/c.jpg",
            RemoteClient.resolveWebdavHrefPath(base, "https://nas.local/dav/files/me/Photos/c.jpg")
        )
    }
}

