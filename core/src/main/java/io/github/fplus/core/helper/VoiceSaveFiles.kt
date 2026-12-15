// Kotlin · VoiceSaveFiles.kt · JVM 11 / Android 7+ · 语音保存任务的独占临时目录和不覆盖发布
package io.github.fplus.core.helper

import java.io.File
import java.io.IOException
import java.util.UUID

object VoiceSaveFiles {
    /** 下载器可改扩展名，但返回文件必须仍在本任务创建的目录内。 */
    fun save(parent: File, filename: String, download: (File) -> File?): File {
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("语音保存目录不可创建")
        val task_dir = create_task_directory(parent)
        var created_target: File? = null
        var succeeded = false
        try {
            val stage = download(File(task_dir, "payload.mp3")) ?: throw IOException("语音下载未完成")
            if (stage.canonicalFile.parentFile != task_dir.canonicalFile || !stage.isFile || stage.length() == 0L) {
                throw IOException("语音下载结果无效")
            }
            val extension = audio_extension(stage)
            val target = reserve_target(parent, safe_name(filename), extension)
            created_target = target
            val expected = stage.length()
            stage.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
            if (target.length() != expected) throw IOException("语音保存长度不完整")
            succeeded = true
            return target
        } finally {
            if (!succeeded) created_target?.delete()
            // 目录由本任务 mkdir 成功后独占；不清理父目录、既有目标或下载器返回的外部文件。
            task_dir.deleteRecursively()
        }
    }

    fun unique_name(vid: String): String = "voice_${safe_name(vid).take(40)}_${System.currentTimeMillis()}_${UUID.randomUUID()}"

    internal fun safe_name(value: String): String = value.map {
        if (it.isISOControl() || it in "\\/:*?\"<>|") '_' else it
    }.joinToString("").trim().trim('.').take(120).ifBlank { "voice" }

    private fun create_task_directory(parent: File): File {
        repeat(32) {
            val directory = File(parent, ".voice-${UUID.randomUUID()}")
            if (directory.mkdir()) return directory
        }
        throw IOException("语音临时目录不可创建")
    }

    private fun reserve_target(parent: File, name: String, extension: String): File {
        for (index in 0..9999) {
            val suffix = if (index == 0) "" else "-$index"
            val target = File(parent, "$name$suffix.$extension")
            if (target.createNewFile()) return target
        }
        throw IOException("语音文件名持续冲突")
    }

    private fun audio_extension(file: File): String {
        val head = ByteArray(16)
        val count = file.inputStream().use { it.read(head) }
        if (count >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp") return "m4a"
        if (count >= 3 && String(head, 0, 3, Charsets.ISO_8859_1) == "ID3") return "mp3"
        if (count >= 2 && (head[0].toInt() and 0xff) == 0xff) {
            val second = head[1].toInt() and 0xff
            if (second and 0xf6 == 0xf0) return "aac"
            if (second and 0xe0 == 0xe0) return "mp3"
        }
        return file.extension.lowercase().takeIf { it in setOf("mp3", "m4a", "mp4", "aac", "ogg", "wav") } ?: "mp3"
    }
}
