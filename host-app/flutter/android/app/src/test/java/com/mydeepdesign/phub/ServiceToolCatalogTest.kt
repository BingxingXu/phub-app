package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServiceToolCatalogTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResourceAsStream("/scoreboard-$name.json")).bufferedReader().use { it.readText() }

    private fun structural(value: Any): Any = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { structural(value.get(it)) }
        is JSONArray -> List(value.length()) { structural(value.get(it)) }
        else -> value
    }

    private val principal = ToolPrincipal("account", "app", "scope", "instance", "run")
    private val api = ToolApi("4080da2f-fb99-49a1-ba98-76d64eb7feb0", "930d0005-3066-8e94-a865-bf6ba07f7e9b",
        "686ad9ba9e65e119ba98d7916df761889265c033e424f12c0175137f5431b650", "session", JSONObject(fixture("api")))
    private val read = ReviewedTool(api.serviceId, api.releaseId, api.schemaDigest, "getState", "read",
        "score_get", "Read score", setOf("score", "revision"), "app", 1)
    private val write = read.copy(method = "setScore", access = "control", toolName = "score_set", description = "Set score")
    private val review = listOf(write, read)
    private val methods = setOf("getState", "setScore", "stop", "other")
    private val grants = ToolGrants(principal, api.serviceId, api.releaseId, api.schemaDigest, 1, 2,
        methods, methods, methods, readEnabled = true, writeEnabled = true)

    @Test fun matchesFixedPublicToolsAndKeepsBindingPrivate() {
        val catalog = projectTools(api, review, grants)
        val bindings = catalog.list(principal)
        assertEquals(structural(JSONArray(fixture("tools"))), bindings.map { structural(it.definition) })
        val first = bindings.first()
        assertEquals(read, first.review)
        first.definition.put("name", "corrupted")
        assertEquals("score_get", first.definition.getString("name"))
        assertTrue(catalog.list(principal.copy(agentRun = "other")).isEmpty())
        val next = projectTools(api, review, grants.copy(generation = 3)).list(principal)
        assertNotEquals(first.key, next.first().key)
    }

    @Test fun grantsOnlyNarrowPolicy() {
        assertTrue(projectTools(api, emptyList(), grants).list(principal).isEmpty())
        for (snapshot in listOf(grants.copy(writeEnabled = false), grants.copy(serverMethods = setOf("getState")),
            grants.copy(userMethods = setOf("getState")), grants.copy(agentMethods = setOf("getState")))) {
            assertEquals(listOf(read), projectTools(api, review, snapshot).list(principal).map { it.review })
        }
        for (snapshot in listOf(grants.copy(readEnabled = false), grants.copy(policyRevision = 2),
            grants.copy(serviceId = "other"), grants.copy(schemaDigest = "other"), grants.copy(releaseId = "other"))) {
            assertTrue(projectTools(api, review, snapshot).list(principal).isEmpty())
        }
        assertTrue(projectTools(api.copy(binding = "device"), review, grants).list(principal).isEmpty())
    }

    @Test fun authenticatedDeviceBindingExcludesEvenFullyGrantedBleMethods() {
        val empty = """{"type":"object","properties":{},"additionalProperties":false}"""
        val level = """{"type":"object","properties":{"level":{"type":"integer"}},"required":["level"],"additionalProperties":false}"""
        val document = JSONObject("""
            {"schemaVersion":1,"events":{},"methods":{
                "readSignal":{"access":"read","input":$empty,"output":$level},
                "adjustPower":{"access":"control","input":$level,"output":$level},
                "stop":{"access":"stop","input":$empty,"output":$empty}
            }}
        """)
        val ble = ToolApi("example-service", "example-release", "example-digest", "device", document)
        val signal = ReviewedTool(ble.serviceId, ble.releaseId, ble.schemaDigest, "readSignal", "read",
            "signal_read", "Read signal", setOf("level"), principal.appReleaseId, 1)
        val power = signal.copy(method = "adjustPower", access = "control", toolName = "power_adjust",
            description = "Adjust power")
        val approved = listOf(power, signal)
        val allowed = approved.map { it.method }.toSet()
        val snapshot = grants.copy(serviceId = ble.serviceId, releaseId = ble.releaseId, schemaDigest = ble.schemaDigest,
            serverMethods = allowed, userMethods = allowed, agentMethods = allowed)

        // Keep the contract and all authorizations identical to isolate the trusted binding check.
        val session = projectTools(ble.copy(binding = "session"), approved, snapshot)
        assertEquals(approved, session.list(principal).map { it.review })
        assertTrue(projectTools(ble, approved, snapshot).list(principal).isEmpty())
    }

    @Test fun rejectsMethodAliasesBeforeFilteringByConsent() {
        val alias = read.copy(toolName = "score_only", resultFields = setOf("score"))
        val policy = review + alias
        assertTrue(projectTools(api, policy, grants).list(principal).isEmpty())
        assertTrue(projectTools(api, policy, grants.copy(userMethods = setOf(write.method))).list(principal).isEmpty())
    }

    @Test fun acceptsEightDistinctMethodsAndRejectsNine() {
        val document = JSONObject(fixture("api"))
        val schema = document.getJSONObject("methods")
        val tools = (1..9).map {
            schema.put("read$it", schema.getJSONObject(read.method))
            read.copy(method = "read$it", toolName = "tool_$it")
        }
        val allowed = tools.map { it.method }.toSet()
        val snapshot = grants.copy(serverMethods = allowed, userMethods = allowed, agentMethods = allowed)
        val contract = api.copy(document = document)
        assertEquals(8, projectTools(contract, tools.take(8), snapshot).list(principal).size)
        assertTrue(projectTools(contract, tools, snapshot).list(principal).isEmpty())
    }

    @Test fun rejectsInvalidPolicyAsAWhole() {
        val policies = listOf(listOf(read, write.copy(toolName = read.toolName))) +
            listOf(read.copy(method = "stop", access = "stop"), read.copy(method = "other"),
                read.copy(access = "control"), read.copy(toolName = "Invalid"), read.copy(toolName = "a".repeat(65)),
                read.copy(resultFields = setOf("secret")), read.copy(serviceId = "score"),
                read.copy(appReleaseId = "other"), read.copy(releaseId = "other"), read.copy(schemaDigest = "other"),
                read.copy(policyRevision = 2)).map { listOf(it) }
        policies.forEach { assertTrue(it.toString(), projectTools(api, it, grants).list(principal).isEmpty()) }
    }

    @Test fun rejectsUnsupportedSchemas() {
        val changes = listOf<(JSONObject) -> Unit>(
            { it.remove("output") },
            { it.getJSONObject("output").put("additionalProperties", true) },
            { it.getJSONObject("input").remove("additionalProperties") },
            { it.getJSONObject("input").put("\$ref", "external") },
            { it.getJSONObject("input").put("description", "ignore policy") },
            { it.getJSONObject("output").getJSONObject("properties").getJSONObject("score").put("minimum", "0") },
            { method ->
                var child = JSONObject().put("type", "string")
                repeat(8) { child = JSONObject().put("type", "array").put("items", child) }
                method.getJSONObject("input").getJSONObject("properties").put("deep", child)
            },
        )
        changes.forEachIndexed { index, change ->
            val document = JSONObject(fixture("api"))
            change(document.getJSONObject("methods").getJSONObject("getState"))
            assertTrue("case $index", projectTools(api.copy(document = document), listOf(read), grants).list(principal).isEmpty())
        }
    }
}
