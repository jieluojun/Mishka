package top.yukonga.mishka.service

import android.content.Context
import top.yukonga.mishka.platform.ProfileFileManager
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class AndroidProfileFileManager(private val context: Context) : ProfileFileManager {

    override fun savePendingConfig(uuid: String, content: String) {
        ProfileFileOps.savePendingConfig(context, uuid, content)
    }

    override fun releasePending(uuid: String) {
        ProfileFileOps.releasePending(context, uuid)
    }

    override fun getMihomoWorkDir(): String = ProfileFileOps.getWorkDir(context).path

    private fun managedFile(relativePath: String): File {
        val root = File(getMihomoWorkDir())
        val file = File(root, relativePath)
        require(relativePath.isNotBlank() && !File(relativePath).isAbsolute &&
            relativePath.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            generateSequence(file) { if (it == root) null else it.parentFile }
                .none { Files.isSymbolicLink(it.toPath()) }) { "Invalid managed file: $relativePath" }
        return file
    }

    override fun readMihomoFile(relativePath: String): String? {
        val file = managedFile(relativePath)
        return if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) null else file.readText()
    }

    override fun writeMihomoFile(relativePath: String, content: String) {
        val target = managedFile(relativePath)
        ProfileFileOps.writeAtomically(target, content)
    }

    override fun backupMihomoFile(relativePath: String) {
        val file = managedFile(relativePath)
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return
        val backup = managedFile("$relativePath.bak")
        Files.move(file.toPath(), backup.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    override fun getDirectoryLastModified(uuid: String, pending: Boolean): Long? {
        return ProfileFileOps.getProfileDirLastModified(context, uuid, pending)
    }

    override fun listImportedFiles(uuid: String): List<String> {
        return ProfileFileOps.listImportedFiles(context, uuid)
    }

    override fun readImportedFile(uuid: String, relativePath: String): String? {
        return ProfileFileOps.readImportedFile(context, uuid, relativePath)
    }

    override fun getImportedDir(uuid: String): java.io.File {
        return ProfileFileOps.getImportedDir(context, uuid)
    }

    override fun getRuntimeProfileDir(uuid: String): java.io.File? = runCatching {
        val imported = ProfileFileOps.getImportedDir(context, uuid)
        // .revision 与 current 必须同代：订阅更新后会话未重启时 current 还指向上一代，
        // 拿它读到的是旧配置的 provider 缓存，宁可退回 imported
        val revision = ProfileRevision.readRevisionId(imported)
        val cache = ProfileFileOps.profileDir(context, "profile-cache", uuid)
        val current = File(cache, "current")
        require(Files.isRegularFile(current.toPath(), NOFOLLOW_LINKS)) { "No active session: $current" }
        require(current.readText() == revision) { "Session profile out of date: $uuid" }
        File(cache, revision).takeIf { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
    }.getOrNull()

    override suspend fun deleteDirs(uuid: String) {
        ProfileFileOps.deleteProfileDirs(context, uuid)
    }

    override suspend fun deleteOrphanDirs(knownUuids: Set<String>): List<String> {
        return ProfileFileOps.deleteOrphanProfileDirs(context, knownUuids)
    }
}
