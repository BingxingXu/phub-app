package com.mydeepdesign.phub

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionBindingTest {
    private val dir = File("../../../../shared/fixtures/android/example-service")
    private val raw = File(dir, "manifest.json").readBytes()
    private val manifest = HostServiceManifestParser.parse(raw, "https://apk.invalid", androidApi = 36)
    private val api = File(dir, "api.json").readBytes()
    private val id = manifest.serviceId
    private val dep = ServiceDependency(id, "1.0.0", 1, listOf("getState"), emptyList(), HostServicePolicy.sha256Hex(api))
    private val app = VerifiedAppContext(id, id, id, id, "scope-123", listOf(dep))
    private val installation = VerifiedServiceInstallation(
        id, id, id, manifest.releaseId, manifest.buildId, manifest.version, 1, 2,
        File(dir, "service.js").readBytes(), manifest.file("service.js")!!.sha256,
        HostServiceApiContractParser.parse(api), HostServiceDeviceProfileParser.NO_DEVICE_PROFILE,
        api, byteArrayOf(), "legacy", manifest.files.associate { it.path to it.sha256 },
        manifest.entrypoint, manifest.apiFile,
    )
    private fun grant() = JSONObject().put("appId", id).put("serviceId", id)
        .put("releaseId", manifest.releaseId).put("buildId", manifest.buildId)
        .put("version", manifest.version).put("apiVersion", 1).put("binding", "session")
        .put("schemaDigest", dep.digest).put("revision", 1)
        .put("methods", org.json.JSONArray().put("getState")).put("events", org.json.JSONArray())
        .put("expiresAt", "1970-01-01T00:01:30Z")

    @Test fun strictGrant() {
        fun parse(json: JSONObject) = HostSessionBinding.grant(app, installation, json, 0, 100)
        assertEquals(60100L, parse(grant()).expiresAtMs)
        for (bad in listOf(grant().put("deviceId", id), grant().put("releaseId", id),
            grant().put("schemaDigest", "b".repeat(64)), grant().apply { remove("binding") },
            grant().put("binding", "device"), grant().put("appId", "other"))) {
            assertThrows(HostServiceException::class.java) { parse(bad) }
        }
    }

    @Test fun rejectBridgeFieldsBeforeFiltering() {
        fun request() = JSONObject().put("requestId", id).put("protocolVersion", 1)
            .put("operation", "openSession").put("serviceId", id).put("versionRange", "1.0.0").put("apiVersion", 1)
        for (extra in listOf("deviceId", "actor", "scope", "sessionId", "accountId", "appReleaseId")) {
            val binding = bindServiceRequest(ServiceScopeState(id), "openSession", request().put(extra, JSONObject.NULL))
            assertTrue(binding is ServiceRequestBinding.Rejected)
        }
        val page = ServiceScopeState(id)
        val opening = bindServiceRequest(page, "openSession", request()) as ServiceRequestBinding.Bound
        val cancel = JSONObject().put("requestId", "cancel-1").put("targetRequestId", id).put("sessionId", "")
        val bound = bindServiceRequest(page, "cancel", cancel) as ServiceRequestBinding.Bound
        assertNotEquals(id, opening.hostRequestId)
        assertEquals(opening.hostRequestId, bound.targetHostRequestId)
        assertTrue(bindServiceRequest(ServiceScopeState("other"), "cancel", cancel) is ServiceRequestBinding.Rejected)
    }

    @Test fun cannotRenewExpiredOrReducedGrant() {
        val first = HostSessionBinding.grant(app, installation, grant(), 0, 0)
        assertNull(first.renew(first.copy(methods = emptySet(), expiresAtMs = 65000), 55000))
        assertNull(first.renew(first.copy(expiresAtMs = 90000), 60000))
        assertThrows(HostServiceException::class.java) {
            HostSessionBinding.grant(app, installation, grant(), 90000, 0)
        }
    }

    @Test fun requiresFreshProof() {
        HostSessionBinding.verifyManifest(installation, manifest)
        for (bad in listOf(manifest.copy(deviceProfileFile = "device-profile.json"),
            manifest.copy(files = manifest.files.dropLast(1)), manifest.copy(buildId = id))) {
            assertThrows(HostServiceException::class.java) { HostSessionBinding.verifyManifest(installation, bad) }
        }
        val shell = JSONObject(String(raw)).put("capabilities", JSONObject().put("ble", JSONObject()
            .put("serviceUuids", org.json.JSONArray()).put("readUuids", org.json.JSONArray())
            .put("writeUuids", org.json.JSONArray()).put("notifyUuids", org.json.JSONArray())))
        assertThrows(HostServiceException::class.java) {
            HostServiceManifestParser.parse(shell.toString().toByteArray(), "https://apk.invalid", androidApi = 36)
        }
    }

    @Test fun sessionDoesNotSelectSingleDevice() {
        var addressReads = 0
        var gattConnects = 0
        var starts = 0
        val devices = mapOf(id to "01:02:03:04:05:06")
        fun route(operation: String, account: String) = routeServiceOpen(operation, device = {
            addressReads++
            assertEquals("01:02:03:04:05:06", devices.values.single())
            gattConnects++
        }, session = {
            HostSessionBinding.requireAccount(app, account)
            HostSessionBinding.verifyManifest(installation, manifest)
            HostSessionBinding.grant(app, installation, grant(), 0, 0)
            starts++
        })
        route("openSession", id)
        assertThrows(HostServiceException::class.java) { route("openSession", "other") }
        assertEquals(1, starts)
        assertEquals(0, addressReads)
        assertEquals(0, gattConnects)
        route("open", id)
        assertEquals(1, gattConnects)
    }
}
