package com.mydeepdesign.phub

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalAppRootTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun systemAliasWorksInBothProcessesButPackageLinksAndWrongPathsFail() {
        val data = temp.newFolder("data").canonicalFile
        val alias = Files.createSymbolicLink(File(temp.root, "user").toPath(), data.toPath()).toFile()
        val files = File(alias, "files")
        val install = File(files, "phub-local-v1/account/app")
        check(install.mkdirs())
        assertEquals(install.canonicalFile, localAppRoot(files, "account", "app", install.absolutePath))
        assertEquals(install.canonicalFile, localAppRoot(files, "account", "app"))
        assertThrows(IllegalArgumentException::class.java) {
            localAppRoot(files, "account", "app", files.absolutePath)
        }
        val linked = File(install.parentFile, "link")
        Files.createSymbolicLink(linked.toPath(), install.toPath())
        assertThrows(IllegalArgumentException::class.java) {
            localAppRoot(files, "account", "link", linked.absolutePath)
        }
    }
}
