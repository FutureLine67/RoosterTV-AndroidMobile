package com.nuvio.app.test

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import org.junit.Assume.assumeTrue

/** Capability checks for host tests that need POSIX file identity or symbolic links. */

private fun probe(block: (File) -> Unit): Boolean = runCatching {
    val dir = Files.createTempDirectory("nuvio-host-probe-").toFile()
    try {
        block(dir)
        true
    } finally {
        Files.walk(dir.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}.getOrDefault(false)

internal fun hostSupportsFileKeys(): Boolean = probe { dir ->
    val file = File(dir, "file").apply { writeBytes(byteArrayOf(1)) }
    check(Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey() != null)
}

internal fun hostSupportsSymbolicLinks(): Boolean = probe { dir ->
    val target = File(dir, "target").apply { writeBytes(byteArrayOf(1)) }
    Files.createSymbolicLink(File(dir, "link").toPath(), target.toPath())
}

internal fun assumePosixFileKeys() =
    assumeTrue("The host must provide file keys", hostSupportsFileKeys())

internal fun assumeSymbolicLinks() =
    assumeTrue("The host must support creating symbolic links", hostSupportsSymbolicLinks())

/** AndroidX FileProvider path roots use '/' separators, which fail on Windows canonical paths. */
internal fun assumePosixPaths() =
    assumeTrue("AndroidX FileProvider requires POSIX path separators", File.separatorChar == '/')

/** AndroidX AtomicFile replace relies on POSIX rename; finish a staged write on Windows hosts. */
internal fun promoteStagedAtomicFiles(directory: File) {
    if (File.separatorChar != '\\' || !directory.isDirectory) return
    directory.listFiles().orEmpty().filter { it.name.endsWith(".new") }.forEach { staged ->
        Files.move(staged.toPath(), File(staged.path.removeSuffix(".new")).toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}
