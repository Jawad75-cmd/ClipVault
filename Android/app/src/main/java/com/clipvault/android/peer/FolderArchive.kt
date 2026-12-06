package com.clipvault.android.peer

import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object FolderArchive {
    /** Relative directory entries preserve empty children; an empty root produces an empty ZIP. */
    fun zip(directory: File, target: File, maxBytes: Long = 5L*1024*1024*1024) {
        require(maxBytes >= 0)
        val source = directory.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(source) || !Files.isDirectory(source,LinkOption.NOFOLLOW_LINKS)) throw IOException("Invalid archive directory")
        val root = source.toRealPath()
        val destination = target.toPath().toAbsolutePath().normalize()
        val realDestination = destination.parent.toRealPath().resolve(destination.fileName)
        if (realDestination.startsWith(root) || Files.isSymbolicLink(destination)) throw IOException("Unsafe archive destination")
        var created = false
        try {
            val output = Files.newOutputStream(destination,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)
            created = true
            ZipOutputStream(BoundedOutput(output,maxBytes)).use { zip ->
                fun name(path: Path): String {
                    if (Files.isSymbolicLink(path) || !path.toRealPath().startsWith(root)) throw IOException("Symbolic links and escaped archive paths are forbidden")
                    val relative = root.relativize(path.toRealPath()).joinToString("/") { it.toString() }
                    if (relative.split('/').any { it == ".." || it.contains('\\') || it.contains(':') }) throw IOException("Unsafe archive path")
                    return relative
                }
                Files.walkFileTree(root,object: SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val entryName = name(dir)
                        if (entryName.isNotEmpty()) { zip.putNextEntry(ZipEntry("$entryName/")); zip.closeEntry() }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val entryName = name(file)
                        if (!attrs.isRegularFile) throw IOException("Only regular files can be archived")
                        zip.putNextEntry(ZipEntry(entryName))
                        Channels.newInputStream(Files.newByteChannel(file,setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS))).use { it.copyTo(zip) }
                        zip.closeEntry()
                        return FileVisitResult.CONTINUE
                    }
                })
            }
        } catch (e: Exception) {
            if (created) target.delete()
            throw e
        }
    }

    private class BoundedOutput(output: OutputStream, private val limit: Long): FilterOutputStream(output) {
        private var count = 0L
        override fun write(value: Int) {
            reserve(1); out.write(value); count++
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            reserve(length); out.write(bytes,offset,length); count += length
        }
        private fun reserve(length: Int) { if (length.toLong() > limit-count) throw IOException("Folder archive exceeds size limit") }
    }
}
