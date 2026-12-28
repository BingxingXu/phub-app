package __PACKAGE__

import org.json.JSONObject
import java.time.Instant

internal data class VerifiedSessionBinding(
    val installation: VerifiedServiceInstallation,
    val grant: HostServiceSessionGrant,
    val scopeGeneration: Long,
)

internal interface SessionHandle {
    val sessionId: String
    val instanceId: String
    val version: String
    fun close()
}

internal inline fun routeServiceOpen(operation: String, device: () -> Unit, session: () -> Unit) {
    when (operation) {
        "openSession" -> session()
        "open" -> device()
        else -> throw HostServiceException("invalid_params", "invalid open operation")
    }
}

internal object HostSessionBinding {
    private fun denied(): Nothing = throw HostServiceException("permission_denied", "invalid session authorization")

    fun requireAccount(app: VerifiedAppContext, signedIn: String?) {
        if (signedIn != app.accountId) denied()
    }

    // Reconcile the canonical response with the bytes re-hashed by verifyInstalled.
    // A historic record alone cannot distinguish omitted fields from empty arrays.
    fun verifyManifest(service: VerifiedServiceInstallation, manifest: ServiceManifest) {
        if (service.profileJson.isNotEmpty() || service.profile.profileId.isNotEmpty() ||
            manifest.deviceProfileFile.isNotEmpty() || manifest.serviceId != service.serviceId ||
            manifest.releaseId != service.releaseId || manifest.buildId != service.buildId ||
            manifest.version != service.version || manifest.apiVersion != service.apiVersion ||
            manifest.entrypoint != service.entrypoint || manifest.apiFile != service.apiFile ||
            manifest.files.associate { it.path to it.sha256 } != service.fileDigests ||
            manifest.file(service.apiFile)?.sha256 != HostServicePolicy.sha256Hex(service.apiJson) ||
            manifest.file(service.entrypoint)?.sha256 != service.codeSha256
        ) throw HostServiceException("installation_invalid", "canonical session manifest mismatch")
    }

    fun grant(
        app: VerifiedAppContext, service: VerifiedServiceInstallation, result: JSONObject,
        wallNow: Long, elapsedNow: Long, minimumRevision: Long = 1,
        validUntilEpochMs: Long? = null,
    ): HostServiceSessionGrant {
        requireAccount(app, service.accountId)
        val dependency = app.dependencyFor(service.serviceId) ?: denied()
        val revision = result.opt("revision")
        if (result.opt("binding") != "session" || result.has("deviceId") ||
            result.opt("appId") != app.appId || result.opt("serviceId") != service.serviceId ||
            result.opt("releaseId") != service.releaseId || result.opt("buildId") != service.buildId ||
            result.opt("version") != service.version || result.opt("apiVersion") != service.apiVersion ||
            result.opt("schemaDigest") != dependency.digest || service.profileJson.isNotEmpty() ||
            HostServicePolicy.sha256Hex(service.apiJson) != dependency.digest ||
            (revision !is Int && revision !is Long) || (revision as Number).toLong() < minimumRevision
        ) denied()
        val expiry = minOf(validUntilEpochMs ?: Long.MAX_VALUE,
            runCatching { Instant.parse(result.getString("expiresAt")).toEpochMilli() }.getOrElse { denied() })
        if (expiry <= wallNow) throw HostServiceException("policy_expired", "session grant expired")
        fun names(field: String, declared: List<String>, installed: Set<String>): Set<String> {
            val array = result.optJSONArray(field) ?: denied()
            val allowed = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val name = array.opt(i) as? String ?: denied()
                if (name !in declared || name !in installed || !allowed.add(name)) denied()
            }
            return allowed
        }
        val methods = names("methods", dependency.methods, service.api.methods.keys)
        return HostServiceSessionGrant(
            app.grantedMethods?.let { methods.intersect(it) } ?: methods,
            names("events", dependency.events, service.api.events),
            elapsedNow + minOf(expiry - wallNow, 60_000L),
        )
    }
}
