package com.supafile.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test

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
}

