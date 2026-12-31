package com.mydeepdesign.phub

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Community debug only. Production SQLite, Keystore, file checks and installer, local HTTP responses. */
class ServiceInstallInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val account = "instrumentation-install"
    private val registry by lazy { HostServiceRegistry(context) }
    private val manifest by lazy {
        HostServiceManifestParser.parse(asset("manifest.json"), "https://apk.invalid",
            androidApi = android.os.Build.VERSION.SDK_INT)
    }
    private fun asset(name: String) = context.assets.open("example-service/$name").use { it.readBytes() }
    private val id get() = manifest.serviceId
    private val policy = HostServicePolicyMachine()
    private val downloads = AtomicInteger()
    private val paused = CountDownLatch(1)
    private val installer by lazy {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val file = manifest.files.single { it.url == request.url.toString() }
            if (downloads.incrementAndGet() == 2 && args.getString("installPhase") == "interrupt") {
                // Leave a partially populated temporary directory until the test process exits.
                paused.countDown()
                errorIfResumed()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(asset(file.path).toResponseBody()).build()
        }.build()
        HostServiceInstaller(context, registry, http, policy = policy)
    }
    private fun errorIfResumed(): Nothing {
        CountDownLatch(1).await(45, TimeUnit.SECONDS)
        error("interruption process did not exit")
    }
    private fun install() = installer.install(account, manifest, ServiceInstallExpectation(
        id, manifest.version, manifest.apiVersion, manifest.buildId, manifest.releaseId, HostPolicyAdmission.PUBLIC))
    private fun verify(owner: String = account): VerifiedServiceInstallation {
        policy.apply(owner, id, manifest.policy)
        return installer.verifyInstalled(owner, ServiceDependency(id, manifest.version, manifest.apiVersion,
            listOf("getState", "stop"), listOf("stateChanged"), manifest.file(manifest.apiFile)!!.sha256))
    }
    private fun denied(owner: String = account): String {
        try { verify(owner) } catch (e: HostServiceException) { return e.code }
        error("installation was accepted")
    }
    private fun clean() = installer.uninstall(account, id)
    private fun fresh(test: () -> Unit) {
        clean()
        try { test() } finally { clean() }
    }

    @org.junit.Before fun communityFixture() {
        val supported = context.packageName in setOf(
            "com.mydeepdesign.phub.community", "com.mydeepdesign.phub.community.minigametest",
            "com.mydeepdesign.phub.community.rigchat.minigametest"
        ) && android.os.Build.VERSION.SDK_INT >= 29
        if (args.containsKey("installPhase")) assertTrue(supported) else assumeTrue(supported)
    }

    // run-service-install.py starts each phase in a separate instrumentation invocation.
    private fun restartCase(phase: String, prepare: () -> Unit, verifyAfterRestart: () -> Unit) {
        val marker = File(context.filesDir, "install-test-$phase")
        val mode = args.getString("installPhase")
        assumeTrue(mode != null)
        assertTrue(mode == phase || mode == "verify")
        if (mode == phase) {
            clean()
            prepare()
            marker.writeText(Process.myPid().toString())
        } else {
            try {
                assertNotEquals(marker.readText(), Process.myPid().toString())
                verifyAfterRestart()
            } finally { marker.delete(); clean() }
        }
    }

    @Test fun sharedReleaseRejectsChangedOfferBeforeDownload() = fresh {
        val expected = ServiceInstallExpectation(id, "^1.0.0", manifest.apiVersion, manifest.buildId,
            manifest.releaseId, HostPolicyAdmission.PUBLIC, resolvedVersion = "1.0.1")
        val error = assertThrows(HostServiceException::class.java) {
            installer.install(account, manifest, expected)
        }
        assertEquals("version_mismatch",error.code)
        assertEquals(0,downloads.get())
        install()
        assertArrayEquals(asset(manifest.entrypoint),verify().code)
    }

    @Test fun revokedRequestRollsBackAfterSwap() = fresh {
        var checks = 0
        val error = runCatching {
            installer.install(account, manifest, ServiceInstallExpectation(id, manifest.version,
                manifest.apiVersion, manifest.buildId, manifest.releaseId, HostPolicyAdmission.PUBLIC),
                current = { ++checks < 3 })
        }.exceptionOrNull()
        assertEquals(3, checks)
        assertEquals("cancelled", (error as HostServiceException).code)
        assertTrue(registry.installed(account, id).isEmpty())
        assertFalse(registry.installDirectory(account, id, manifest.releaseId).exists())
        install()
        verify()
    }

    @Test fun install_commit_restart() = restartCase("commit", { install() }) {
        assertArrayEquals(asset(manifest.entrypoint), verify().code)
        assertEquals(0, downloads.get())
    }

    @Test fun interruption_no_installed() = restartCase("interrupt", {
        thread(isDaemon = true) { install() }
        assertTrue(paused.await(10, TimeUnit.SECONDS))
    }) {
        assertTrue(registry.installed(account, id).isEmpty())
        assertEquals("service_not_installed", denied())
    }

    @Test fun uninstall_open_race() = fresh {
        install()
        val ready = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val admitted = executor.submit<Boolean> {
                val proof = verify()
                ready.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                registry.generation(account, id, proof.releaseId) == proof.generation
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            clean()
            resume.countDown()
            assertFalse(admitted.get(10, TimeUnit.SECONDS))
            assertEquals("service_not_installed", denied())
        } finally { resume.countDown(); executor.shutdownNow() }
    }

    @Test fun tampered_file_open_fails() = fresh {
        install()
        val record = registry.installed(account, id).single()
        val code = File(record.directory, manifest.entrypoint)
        // Replace the directory entry, never modify a shared content-addressed blob in place.
        assertTrue(code.delete())
        code.writeBytes(ByteArray(record.codeBytes.toInt()))
        assertEquals("installation_invalid", denied())
    }

    @Test fun concurrent_install_dedup() = fresh {
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val results = List(2) { executor.submit<String> { start.await(); install().installationId } }
            start.countDown()
            val ids = results.map { it.get(15, TimeUnit.SECONDS) }
            assertEquals(listOf(registry.installed(account, id).single().installationId), ids.distinct())
            assertEquals(manifest.files.size, downloads.get())
        } finally { executor.shutdownNow() }
    }

    @Test fun other_account_cannot_verify() = fresh {
        install()
        assertEquals("service_not_installed", denied("$account-other"))
        assertEquals(account, verify().accountId)
    }
}
