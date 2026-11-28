package io.legado.app.service

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.BookSourceCheckRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.help.source.SourceHelp
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.StringReader
import kotlin.coroutines.coroutineContext

/** Runs only while the foreground WebService is alive. */
internal class AutoBookSourceValidator(
    private val context: Context,
    private val bookSourceRepository: BookSourceRepository,
    private val bookSourceCheckRepository: BookSourceCheckRepository,
    private val otherSettingsGateway: OtherSettingsGateway,
) {
    private val observedFiles = mutableMapOf<String, StableFile>()

    suspend fun run(): Unit = coroutineScope {
        log("自动书源处理已启动")
        launch {
            repeatWhileRunning {
                if (otherSettingsGateway.currentSettings.autoBookSourceCheck) scanDropFolder()
                else observedFiles.clear()
            }
        }
        launch {
            repeatWhileRunning {
                if (otherSettingsGateway.currentSettings.autoBookSourceCheck) checkExistingSourcesIfDue()
            }
        }
    }

    private suspend fun repeatWhileRunning(action: suspend () -> Unit) {
        while (coroutineContext.isActive) {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("自动处理异常: ${error.javaClass.simpleName}")
            }
            delay(SCAN_INTERVAL_MILLIS)
        }
    }

    private suspend fun scanDropFolder() {
        val uri = otherSettingsGateway.currentSettings.autoBookSourceFolderUri
            ?.takeIf(String::isNotBlank)
            ?.let(Uri::parse)
            ?: return
        val root = DocumentFile.fromTreeUri(context, uri)
        if (root == null || !root.isDirectory || !root.canRead() || !root.canWrite()) {
            log("自动校验文件夹不可访问，请在其他设置中重新授权")
            return
        }
        val now = System.currentTimeMillis()
        val files = root.listFiles().filter {
            it.isFile && it.name.orEmpty().endsWith(".json", ignoreCase = true)
        }
        val present = files.map { it.uri.toString() }.toSet()
        observedFiles.keys.retainAll(present)
        for (file in files) {
            if (!coroutineContext.isActive) return
            val id = file.uri.toString()
            val stat = file.length() to file.lastModified()
            val old = observedFiles[id]
            if (old == null || old.size != stat.first || old.modified != stat.second) {
                observedFiles[id] = StableFile(stat.first, stat.second, now)
                continue
            }
            if (now - old.firstSeenAt < FILE_SETTLE_DELAY_MILLIS) continue
            observedFiles.remove(id)
            try {
                processCandidate(root, file, uri.toString())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("无法处理 ${file.name}: ${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun processCandidate(root: DocumentFile, file: DocumentFile, folderUri: String) {
        val bytes = readSourceFile(file)
        var archive: DocumentFile? = null
        var installed = false
        try {
            val candidates = parseAutoSourceJson(bytes.toString(Charsets.UTF_8))
            require(candidates.none { SourceHelp.is18Plus(it.bookSourceUrl) }) {
                "候选文件含被禁止导入的源地址"
            }
            val expected = candidates.associate { candidate ->
                candidate.bookSourceUrl to bookSourceRepository.getBookSource(candidate.bookSourceUrl)
                    ?.let { GSON.toJson(it) }
            }
            val validated = candidates.map { candidate ->
                val result = bookSourceCheckRepository.checkCandidate(candidate)
                check(result.passed) { "${candidate.bookSourceName} 校验失败: ${result.detail.orEmpty()}" }
                result.source
            }
            if (!stillCurrent(file, bytes, folderUri)) return
            val passed = archiveCopy(root, file, "已通过", bytes)
            archive = passed
            try {
                bookSourceRepository.installValidatedSources(validated, expected)
                installed = true
            } catch (error: CancellationException) {
                // Room may already have committed; keep the copy and never delete the input.
                throw error
            }
            if (stillCurrent(file, bytes, folderUri) && file.delete()) {
                cleanupOldFiles(root, validated.map { it.bookSourceUrl }.toSet(), passed.uri)
            } else {
                log("已导入，但投递文件已变化或无法移除: ${file.name}")
            }
            log("校验通过并导入 ${candidates.size} 个书源: ${file.name}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (installed) {
                log("已导入，但整理文件失败: ${file.name}")
                return
            }
            archive?.delete()
            log("候选校验或导入失败，未覆盖旧源: ${file.name} (${error.javaClass.simpleName})")
            if (stillCurrent(file, bytes, folderUri)) {
                archiveCopy(root, file, "失败", bytes)
                if (stillCurrent(file, bytes, folderUri)) file.delete()
            }
        }
    }

    private suspend fun checkExistingSourcesIfDue() {
        val now = System.currentTimeMillis()
        if (!isAutoSourceCheckDue(now, otherSettingsGateway.currentSettings.lastAutoBookSourceCheckAt)) return
        val sources = bookSourceRepository.getAllEnabled()
        var passed = 0
        var failed = 0
        var skipped = 0
        for (source in sources) {
            if (!otherSettingsGateway.currentSettings.autoBookSourceCheck) return
            if (source.searchUrl.isNullOrBlank() && source.exploreUrl.isNullOrBlank()) {
                skipped++
                continue
            }
            try {
                val result = bookSourceCheckRepository.checkCandidate(source)
                if (result.passed) passed++ else failed++
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed++
                log("定期校验失败: ${source.bookSourceName} (${error.javaClass.simpleName})")
            }
            delay(150L)
        }
        otherSettingsGateway.update { it.copy(lastAutoBookSourceCheckAt = System.currentTimeMillis()) }
        log("定期校验完成: 成功=$passed，失败=$failed，跳过=$skipped；未修改已安装书源")
    }

    private fun stillCurrent(file: DocumentFile, bytes: ByteArray, folderUri: String): Boolean {
        val settings = otherSettingsGateway.currentSettings
        return settings.autoBookSourceCheck && settings.autoBookSourceFolderUri == folderUri &&
            runCatching { readSourceFile(file).contentEquals(bytes) }.getOrDefault(false)
    }

    private fun readSourceFile(file: DocumentFile): ByteArray =
        checkNotNull(context.contentResolver.openInputStream(file.uri)).use { input ->
            input.readNBytesCompat(MAX_FILE_BYTES + 1).also {
                require(it.size <= MAX_FILE_BYTES) { "书源文件超过大小限制" }
            }
        }

    private fun archiveCopy(root: DocumentFile, source: DocumentFile, directoryName: String, bytes: ByteArray): DocumentFile {
        val directory = root.findFile(directoryName) ?: root.createDirectory(directoryName)
            ?: error("无法创建 $directoryName 目录")
        val stem = source.name.orEmpty().dropLast(5).take(100).ifBlank { "书源" }
        val target = directory.createFile("application/json", "$stem-${java.util.UUID.randomUUID()}.json")
            ?: error("无法创建归档文件")
        try {
            checkNotNull(context.contentResolver.openOutputStream(target.uri, "wt")).use { it.write(bytes) }
            check(readSourceFile(target).contentEquals(bytes)) { "归档内容不完整" }
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        return target
    }

    private fun cleanupOldFiles(root: DocumentFile, urls: Set<String>, keepUri: Uri) {
        root.findFile("已通过")?.listFiles()?.filter {
            it.isFile && it.uri != keepUri && it.name.orEmpty().endsWith(".json", true)
        }?.forEach { oldFile ->
            val oldUrls = runCatching {
                parseAutoSourceJson(readSourceFile(oldFile).toString(Charsets.UTF_8))
                    .map { it.bookSourceUrl }.toSet()
            }.getOrNull()
            if (oldUrls != null && oldUrls.isNotEmpty() && urls.containsAll(oldUrls)) oldFile.delete()
        }
    }

    private fun log(message: String) {
        AppLog.put("AutoBookSourceValidator: $message")
    }

    private data class StableFile(val size: Long, val modified: Long, val firstSeenAt: Long)

    private companion object {
        const val MAX_FILE_BYTES = 16 * 1024 * 1024
        const val FILE_SETTLE_DELAY_MILLIS = 2_000L
        const val SCAN_INTERVAL_MILLIS = 15_000L
    }
}

internal fun isAutoSourceCheckDue(now: Long, previous: Long): Boolean =
    previous <= 0L || now < previous || now - previous >= 24L * 60 * 60 * 1000

internal fun parseAutoSourceJson(json: String): List<BookSource> {
    JsonReader(StringReader(json.removePrefix("\uFEFF"))).apply { strictness = Strictness.STRICT }.use { reader ->
        val adapter = GSON.getAdapter(BookSource::class.java)
        val sources = when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> listOf(checkNotNull(adapter.read(reader)))
            JsonToken.BEGIN_ARRAY -> buildList {
                reader.beginArray()
                while (reader.hasNext()) add(checkNotNull(adapter.read(reader)))
                reader.endArray()
            }
            else -> error("不是 JSON 书源对象或数组")
        }
        require(reader.peek() == JsonToken.END_DOCUMENT && sources.isNotEmpty())
        require(sources.all { it.bookSourceUrl.isNotBlank() && it.bookSourceName.isNotBlank() })
        require(sources.map { it.bookSourceUrl }.toSet().size == sources.size)
        return sources
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (output.size() < limit) {
        val count = read(buffer, 0, minOf(buffer.size, limit - output.size()))
        if (count <= 0) break
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
