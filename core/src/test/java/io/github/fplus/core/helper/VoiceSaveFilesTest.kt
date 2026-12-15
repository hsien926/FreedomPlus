// Kotlin · VoiceSaveFilesTest.kt · JUnit 4 / JVM 11 · 文件冲突、任务隔离与失败清理
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class VoiceSaveFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun existing_target_is_preserved_and_new_save_gets_a_unique_name() {
        val parent = temporary.newFolder("audio")
        val existing = File(parent, "voice.mp3").apply { writeText("original") }
        val saved = VoiceSaveFiles.save(parent, "voice") { stage -> stage.apply { writeText("ID3audio-new") } }
        assertEquals("original", existing.readText())
        assertEquals("voice-1.mp3", saved.name)
        assertEquals("ID3audio-new", saved.readText())
        assertEquals(setOf(existing.name, saved.name), parent.list()!!.toSet())
    }

    @Test fun a_failed_download_only_removes_its_own_task_directory() {
        val parent = temporary.newFolder("audio")
        val existing = File(parent, "voice.mp3").apply { writeText("original") }
        val other_task = File(parent, ".voice-other-task").apply { mkdir() }
        val other_partial = File(other_task, "payload.mp3").apply { writeText("other-task") }
        try {
            VoiceSaveFiles.save(parent, "voice") { stage ->
                stage.writeText("partial")
                throw IOException("模拟网络中断")
            }
            fail("中断应保存失败")
        } catch (_: IOException) {
            assertEquals("original", existing.readText())
            assertEquals("other-task", other_partial.readText())
            assertEquals(setOf(existing.name, other_task.name), parent.list()!!.toSet())
        }
    }

    @Test fun null_or_empty_download_does_not_publish_a_target() {
        val parent = temporary.newFolder("audio")
        for (empty in listOf(false, true)) {
            try {
                VoiceSaveFiles.save(parent, "voice") { stage -> if (empty) stage.apply { createNewFile() } else null }
                fail("无内容时应保存失败")
            } catch (_: IOException) {
                assertTrue(parent.list()!!.isEmpty())
            }
        }
    }

    @Test fun external_downloader_result_is_rejected_and_never_deleted() {
        val parent = temporary.newFolder("audio")
        val external = temporary.newFile("existing.mp3").apply { writeText("external") }
        try {
            VoiceSaveFiles.save(parent, "voice") { external }
            fail("下载器不得返回其它任务文件")
        } catch (_: IOException) {
            assertEquals("external", external.readText())
            assertTrue(parent.list()!!.isEmpty())
        }
    }

    @Test fun downloader_changed_extension_stays_inside_its_task() {
        val parent = temporary.newFolder("audio")
        val saved = VoiceSaveFiles.save(parent, "../bad/name") { stage ->
            File(stage.parentFile, "payload.m4a").apply { writeBytes(byteArrayOf(0, 0, 0, 16) + "ftypM4A audio".toByteArray()) }
        }
        assertEquals(parent.canonicalFile, saved.canonicalFile.parentFile)
        assertEquals("m4a", saved.extension)
        assertEquals(listOf(saved.name), parent.list()!!.toList())
    }

    @Test fun concurrent_same_name_saves_preserve_every_payload() {
        val parent = temporary.newFolder("audio")
        val executor = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..12).map { id -> Callable {
                VoiceSaveFiles.save(parent, "voice") { stage -> stage.apply { writeText("ID3audio-$id") } }
            } }
            val saved = executor.invokeAll(jobs).map { it.get() }
            assertEquals(12, saved.map { it.name }.toSet().size)
            assertEquals((1..12).map { "ID3audio-$it" }.toSet(), saved.map { it.readText() }.toSet())
            assertEquals(12, parent.list()!!.size)
        } finally {
            executor.shutdownNow()
        }
    }
}
