package com.mydeepdesign.phub

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.UUID

/** Opt-in integration test. No role assets or account credentials in the APK. */
class AvatarPackageTest {
    @Test fun exerciseDownloadedModel() {
        val args = InstrumentationRegistry.getArguments()
        val id = args.getString("avatarRole")
        assumeTrue(id != null)
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val library = RoleLibrary(context, UUID.randomUUID().toString())
        val binding = run {
            val local = args.getString("workbenchTest") == "true"
            val config = hostClientConfig
            val token = if (local) "owner-token" else {
                val auth = HostAuthClient(checkNotNull(config.authOrigin), config.authKey, HostSessionStore(context))
                checkNotNull(auth.restore()) { "Sign in to the test app first" }
                auth.requireSession().accessToken
            }
            val api = HostApiClient(if (local) "http://127.0.0.1:18764".toHttpUrl() else checkNotNull(config.releaseOrigin))
            var cursor: String? = null
            val roles = mutableListOf<HostCharacter>()
            do {
                val page = api.characterPage(token,cursor)
                roles.addAll(page.first)
                cursor = page.second
            } while (cursor != null)
            api.installAvatar(token,roles.single { it.id == id },library)
        }
        try {
            launchRuntimeFixture().use { scenario ->
                lateinit var mount: AvatarMount
                scenario.onActivity { a ->
                    mount = AvatarMount(a,"model-test",binding)
                    a.setContentView(mount)
                }
                inst.waitForIdleSync()
                lateinit var player: AvatarTexture
                scenario.onActivity { player = (mount.getChildAt(0) as AvatarLayer).player }
                fun cue(method: String, name: String) {
                    inst.runOnMainSync {
                        check(mount.sdk(method,name).getString("status") == "ok") { "$method $name" }
                    }
                }
                fun waitFor(condition: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime()+15000
                    while (!condition()) {
                        check(player.failure == null && SystemClock.elapsedRealtime()<end) { player.failure ?: "render timeout" }
                        SystemClock.sleep(40)
                    }
                }
                waitFor { player.frames > 3 }
                val native = player.motionIndices - avatarMotions.keys
                check(player.faces.size == args.getString("faces")!!.toInt())
                check(native.size == args.getString("motions")!!.toInt())
                cue("getState","")
                for ((name,face) in player.faces) {
                    cue("setExpression",name)
                    waitFor { player.activeExpression == face }
                    SystemClock.sleep(200)
                }
                cue("setExpression","neutral")
                for ((name,index) in player.motionIndices) {
                    cue("playMotion",name)
                    waitFor { player.lastMotion == index }
                    SystemClock.sleep(1050)
                }
                check(player.failure == null)
                android.util.Log.i("PhubAvatar","verified faces=${player.faces.size} motions=$native frames=${player.frames}")
            }
        } finally { library.discard(binding) }
    }
}
