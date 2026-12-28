package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.json.JSONObject

class RoleLibraryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun companionReadsSavedRolesAndHonorsRemovalWithRetainedProfiles() {
        val owner = UUID.randomUUID().toString()
        val library = RoleLibrary(context, owner)
        val settings = context.getSharedPreferences("chat-settings", 0)
        val profiles = context.getSharedPreferences("home_role_profiles", 0)
        val card = HostCharacter("saved", "本机伙伴", "", "", "", "natural", true,
            scenario = "书店", scenarioEdit = "雨夜")
        val route = CompanionRoute(CompanionRuntime.LYNX, owner, owner, { error("cloud inference") })
        fun choices() = route.cards({ savedRoleCards(context, it) })
        try {
            library.keepIfMissing(card)
            settings.edit().putStringSet("roles-$owner", setOf(card.id)).apply()
            val builtin = BuiltinRole.card(context)
            assertEquals(listOf(builtin,card), choices())
            assertEquals(listOf(builtin), savedRoleCards(context, "$owner-other"))
            settings.edit().putStringSet("removed-$owner", setOf(card.id)).apply()
            assertEquals(listOf(builtin), choices())
            assertEquals(listOf(card), library.cards())
        } finally {
            settings.edit().remove("roles-$owner").remove("removed-$owner").apply()
            profiles.edit().also { library.remove(it, card.id) }.apply()
        }
    }

    @Test fun installIsScopedAndVerifiesArchiveBeforeBinding() {
        val source = File(context.filesDir,"avatar-p0")
        assumeTrue(File(source,"SlimeModel.model3.json").isFile)
        val account = UUID.randomUUID().toString()
        val library = RoleLibrary(context,account)
        val prefs = context.getSharedPreferences("home_role_profiles",0)
        val card = HostCharacter("local:"+UUID.randomUUID(),"本地伙伴","","","欢迎","natural",false)
        val file = File.createTempFile("avatar", ".zip",context.cacheDir)
        val defaults = AvatarDefaults(1.15f,.75f,.2f,.8f)
        var installed: RoleAvatar? = null
        try {
            ZipOutputStream(file.outputStream()).use { out ->
                source.walkTopDown().filter { it.isFile }.forEach { entry ->
                    out.putNextEntry(ZipEntry("nested/"+entry.relativeTo(source).path))
                    entry.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            val sha = HostServicePolicy.sha256Hex(file.readBytes())
            val metadata = defaults.json().put("sha256",sha)
            val item = JSONObject().put("id","market-pet").put("name","Pet").put("avatar",metadata).put("scenario","雨夜")
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("Bearer test-ticket",request.header("Authorization"))
                val body = when (request.url.encodedPath) {
                    "/api/host/characters" -> JSONObject().put("characters",JSONArray().put(item)).toString().toResponseBody()
                    "/api/host/characters/market-pet/avatar" -> {
                        assertEquals(sha,request.url.queryParameter("sha256"))
                        file.readBytes().toResponseBody()
                    }
                    else -> error("unexpected request")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
            }.build()
            val api = HostApiClient("https://market.invalid/".toHttpUrl(),http)
            val selected = api.characterPage("test-ticket",null).first.single()
            assertEquals("雨夜", selected.scenario)
            assertEquals(MarketAvatar(sha,defaults),selected.avatar)
            val model = api.installAvatar("test-ticket",selected,library)
            assertEquals(defaults,model.defaults)
            installed = model
            val refs = JSONObject(checkNotNull(model.manifest).readText()).getJSONObject("FileReferences")
            assertEquals(4,refs.getJSONArray("Expressions").length())
            val edit = prefs.edit()
            library.save(edit,card,model)
            assertTrue(library.cards().isEmpty())
            assertTrue(edit.commit())
            val reopened = RoleLibrary(context,account)
            assertEquals(card,reopened.cards().single())
            assertEquals(model,reopened.avatar(card.id))
            assertEquals(model, reopened.visibleAvatar(card.id))
            reopened.activate(card.id)
            reopened.setLiveEnabled(card.id, false)
            assertNull(library.visibleAvatar(card.id).manifest)
            assertNull(library.active().manifest)
            assertEquals(model, library.avatar(card.id))
            assertTrue(library.liveEnabled("other"))
            assertTrue(RoleLibrary(context,account+"-other").liveEnabled(card.id))
            library.setLiveEnabled(card.id, true)
            assertEquals(model, reopened.active())
            assertTrue(RoleLibrary(context,account+"-other").cards().isEmpty())
            assertTrue(runCatching {
                file.inputStream().use { library.unpack(it,MarketAvatar("0".repeat(64),defaults)) }
            }.isFailure)
            assertEquals(model,library.avatar(card.id))
            assertTrue(model.manifest.isFile)
        } finally {
            prefs.edit().also { library.remove(it,card.id) }.commit()
            installed?.let(library::discard)
            file.delete()
        }
        assertTrue(library.cards().isEmpty())
    }
}
