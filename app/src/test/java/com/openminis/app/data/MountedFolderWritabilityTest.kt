package com.ai.assistance.quro.data

import android.app.Application
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MountedFolderWritabilityTest {
    @Test
    fun refreshReflectsActualFolderAndPreservesUserLock() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.filesDir, "novel-writability")
        val other = File(context.filesDir, "other-writability").apply { mkdirs() }
        val config = File(context.filesDir, "minis-config/mounted-folders.json")
        config.parentFile!!.mkdirs()
        val novel = MountedFoldersStore.Entry(
            id = "novel", name = "novel", sourceDisplayName = "novel",
            treeUri = "content://test/novel", resolvedHostPath = dir.absolutePath,
            isWritable = true, userAllowWrite = false,
        )
        val untouched = novel.copy(id = "other", name = "other", resolvedHostPath = other.absolutePath, isWritable = false)
        config.writeText(Json.encodeToString(listOf(novel, untouched)))
        val store = MountedFoldersStore(context)
        fun state() = store.entries.value.first { it.id == "novel" }

        store.refreshWritability("novel")
        assertFalse(state().isWritable)
        assertFalse(state().effectiveWritable)
        assertTrue(dir.mkdirs())
        val manuscript = File(dir, "chapter.txt").apply { writeText("unchanged") }
        store.refreshWritability("novel")
        assertTrue(state().isWritable)
        assertFalse(state().userAllowWrite)
        assertFalse(state().effectiveWritable)
        assertFalse(store.entries.value.first { it.id == "other" }.isWritable)
        assertEquals(listOf("chapter.txt"), dir.list()!!.toList())
        assertEquals("unchanged", manuscript.readText())

        store.setUserAllowWrite("novel", true)
        assertTrue(state().effectiveWritable)
        assertTrue(manuscript.delete())
        assertTrue(dir.delete())
        store.refreshWritability("novel")
        assertFalse(state().effectiveWritable)
        assertTrue(state().userAllowWrite)
        assertFalse(MountedFoldersStore(context).entries.value.first { it.id == "novel" }.effectiveWritable)
    }
}
