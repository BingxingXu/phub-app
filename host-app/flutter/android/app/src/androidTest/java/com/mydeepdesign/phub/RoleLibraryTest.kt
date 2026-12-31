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

    @Test fun failedRefreshDoesNotPublishMediaOrChangeTheBoundVersion() {
        val owner = UUID.randomUUID().toString()
        val library = RoleLibrary(context,owner)
        val prefs = context.getSharedPreferences("home_role_profiles",0)
        val bytes = "portrait".toByteArray()
        val hash = HostServicePolicy.sha256Hex(bytes)
        val first = HostCharacter("role", "甲", "", "prompt", "", "natural", true,
            portraitHash = hash, marketVersion = "v1")
        try {
            RoleMedia.install(context,owner,first, { library.saveMarket(it,first,RoleAvatar(null)) }) { _, _ -> bytes }
            val replacement = first.copy(marketVersion = "v2", portraitHash = null)
            assertTrue(runCatching {
                RoleMedia.install(context,owner,replacement, { error("account changed") }) { _, _ -> error("unexpected") }
            }.isFailure)
            val saved = library.cards().single()
            assertEquals("v1",saved.marketVersion)
            assertEquals(hash,RoleMedia.portrait(context,owner,first.id))
            assertArrayEquals(bytes,RoleMedia.read(context,owner,first.id,hash))
            val row = PublicReplay("g","局",1L,JSONArray(),JSONObject(),false,
                bindings = JSONObject().put("A",JSONObject().put("id","role").put("version","v1")))
            assertEquals(1,row.memoryPlan(listOf(saved),emptyMap<String,Any>()).getJSONArray("offers").length())
        } finally {
            prefs.edit().also { library.remove(it,first.id) }.commit()
            RoleMedia.remove(context,owner,first.id)
        }
    }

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

    @Test fun editsAndPrivateScenesStayInTheSelectedAccount() {
        val owner = UUID.randomUUID().toString()
        val profiles = context.getSharedPreferences("home_role_profiles", 0)
        val library = RoleLibrary(context, owner)
        val card = HostCharacter("saved", "本机伙伴", "描述", "原设", "私人开场", "natural", true,
            scenario = "私人场景", scenarioEdit = "私人修改")
        val key = "prompt:$owner:saved"
        try {
            library.keepIfMissing(card)
            profiles.edit().putString(key, "我的设定").apply()
            val saved = library.cards().single()
            val home = saved.chatRoleData(rolePromptEdit(context, owner, card.id))
            assertEquals("我的设定", home["prompt"])
            assertEquals("原设", home["original"])
            assertEquals("私人修改", home["scenarioEdit"])
            val game = gameRequest(PromptRole.load(context, owner, saved), "开始")
            assertEquals("我的设定", game.getString("override"))
            assertEquals("原设", game.getString("persona"))
            assertFalse(game.toString().contains("私人"))
            assertNull(rolePromptEdit(context, "$owner-other", card.id))
            assertTrue(RoleLibrary(context, "$owner-other").cards().isEmpty())
        } finally {
            profiles.edit().remove(key).also { library.remove(it, card.id) }.apply()
        }
    }

    @Test fun ownedPortraitUsesBearerAndKeepsLocalSettingsOnUpdate() {
        val photo = "private picture".toByteArray()
        val hash = HostServicePolicy.sha256Hex(photo)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer ticket",request.header("Authorization"))
            val body = when (request.url.encodedPath) {
                "/api/host/characters" -> {
                    assertEquals("1",request.url.queryParameter("privateMedia"))
                    JSONObject().put("characters", JSONArray().put(JSONObject().put("id","draft")
                        .put("name","First").put("private",true).put("actionVersion","v1")
                        .put("portraitHash",hash).put("androidVoice","TINY_FEMALE"))).toString().toResponseBody()
                }
                "/api/host/characters/draft/private-portrait" -> {
                    assertEquals(hash,request.url.queryParameter("sha256"))
                    photo.toResponseBody()
                }
                else -> error("unexpected public request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }.build()
        val api = HostApiClient("https://market.invalid/".toHttpUrl(),http)
        val role = api.characterPage("ticket",null).first.single()
        assertTrue(role.privateMedia)
        assertArrayEquals(photo,api.roleMedia(role.id,hash,"ticket",privateMedia=true,audio=false))
        val owner = UUID.randomUUID().toString()
        val library = RoleLibrary(context,owner)
        val prefs = context.getSharedPreferences("home_role_profiles",0)
        val avatar = RoleAvatar(null)
        try {
            prefs.edit().also { library.saveMarket(it,role,avatar) }.commit()
            assertFalse(library.hasUpdate(role))
            assertEquals(VoiceStyle.TINY_FEMALE, VoiceChoice.role(context,owner,role.id)?.mode)
            prefs.edit().putString("melo:$owner:draft","CHAT").commit()
            val local = role.copy(name="custom",scenarioEdit="my scene")
            prefs.edit().also { library.save(it,local,avatar) }.commit()
            val update = role.copy(marketVersion="v2",name="new",greeting="hello")
            assertTrue(library.hasUpdate(update))
            prefs.edit().also { library.saveMarket(it,update,avatar) }.commit()
            assertFalse(library.hasUpdate(update))
            assertEquals(VoiceStyle.NEUTTS, VoiceChoice.role(context,owner,role.id)?.mode)
            val saved = library.cards().single()
            assertEquals("v2", saved.marketVersion)
            assertEquals("custom",saved.name)
            assertEquals("hello",saved.greeting)
            assertEquals("my scene",saved.scenarioEdit)
        } finally {
            prefs.edit().remove("melo:$owner:draft").also { library.remove(it,role.id) }.commit()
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
