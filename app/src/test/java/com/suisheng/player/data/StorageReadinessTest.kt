package com.suisheng.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageReadinessTest {

    @Test
    fun `U盘路径归到对应存储卷根`() {
        assertEquals(
            "/storage/1A2B-3C4D",
            StorageVolumePaths.volumeRootFor("/storage/1A2B-3C4D/Music/周杰伦/晴天.mp3"),
        )
        assertEquals(
            "/storage/1A2B-3C4D",
            StorageVolumePaths.volumeRootFor("/storage/1A2B-3C4D"),
        )
    }

    @Test
    fun `主存储与 sdcard 归到主存储卷`() {
        assertEquals(
            StorageVolumePaths.PRIMARY_ROOT,
            StorageVolumePaths.volumeRootFor("/storage/emulated/0/Music/a.mp3"),
        )
        assertEquals(
            StorageVolumePaths.PRIMARY_ROOT,
            StorageVolumePaths.volumeRootFor("/sdcard/Music/a.mp3"),
        )
    }

    @Test
    fun `SAF 树 URI 解析出存储卷`() {
        assertEquals(
            "/storage/1A2B-3C4D",
            StorageVolumePaths.volumeRootFor(
                "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3AMusic/document/1A2B-3C4D%3AMusic%2Fa.mp3"
            ),
        )
        assertEquals(
            StorageVolumePaths.PRIMARY_ROOT,
            StorageVolumePaths.volumeRootFor(
                "content://com.android.externalstorage.documents/tree/primary%3AMusic"
            ),
        )
    }

    @Test
    fun `在线与虚拟卷不当作需要等待的存储`() {
        assertNull(StorageVolumePaths.volumeRootFor("online://netease/123"))
        assertNull(StorageVolumePaths.volumeRootFor("https://example.com/a.mp3"))
        assertNull(StorageVolumePaths.volumeRootFor("radio://stream/1"))
        assertNull(StorageVolumePaths.volumeRootFor(null))
        assertNull(
            StorageVolumePaths.volumeRootFor(
                "content://com.android.externalstorage.documents/tree/home%3Adownload"
            )
        )
    }

    @Test
    fun `扫描根里任一存储卷没挂载就判定为不完整`() {
        val mounted = setOf(StorageVolumePaths.PRIMARY_ROOT)
        val missing = ScanCompleteness.missingRoots(
            scanPaths = listOf("/storage/emulated/0/Music", "/storage/1A2B-3C4D/Music"),
            treeUris = listOf("content://com.android.externalstorage.documents/tree/2D3E-4F5A%3AMusic"),
            isVolumeMounted = { it in mounted },
        )
        assertEquals(listOf("/storage/1A2B-3C4D", "/storage/2D3E-4F5A"), missing)
    }

    @Test
    fun `所有扫描根都挂载时扫描完整`() {
        val missing = ScanCompleteness.missingRoots(
            scanPaths = listOf("/storage/emulated/0/Music"),
            treeUris = emptyList(),
            isVolumeMounted = { it == StorageVolumePaths.PRIMARY_ROOT },
        )
        assertTrue(missing.isEmpty())
    }
}
