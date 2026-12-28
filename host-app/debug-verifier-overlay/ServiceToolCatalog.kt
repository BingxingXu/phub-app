package __PACKAGE__

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class ReviewedTool(
    val serviceId: String,
    val releaseId: String,
    val schemaDigest: String,
    val method: String,
    val access: String,
    val toolName: String,
    val description: String,
    val resultFields: Set<String>,
    val appReleaseId: String,
    val policyRevision: Long,
)

// Only the host supplies verified contract metadata and the current session's grant snapshot.
internal data class ToolApi(
    val serviceId: String,
    val releaseId: String,
    val schemaDigest: String,
    val binding: String,
    val document: JSONObject,
)

internal data class ToolPrincipal(
    val account: String,
    val appReleaseId: String,
    val scope: String,
    val instance: String,
    val agentRun: String,
)

internal data class ToolGrants(
    val principal: ToolPrincipal,
    val serviceId: String,
    val releaseId: String,
    val schemaDigest: String,
    val policyRevision: Long,
    val generation: Long,
    val serverMethods: Set<String>,
    val userMethods: Set<String>,
    val agentMethods: Set<String>,
    val readEnabled: Boolean = false,
    val writeEnabled: Boolean = false,
)

internal data class ToolCatalogKey(
    val principal: ToolPrincipal,
    val serviceId: String,
    val releaseId: String,
    val schemaDigest: String,
    val policyRevision: Long,
    val generation: Long,
)

internal class ToolBinding(
    val key: ToolCatalogKey,
    val review: ReviewedTool,
    private val publicJson: String,
) {
    val definition: JSONObject get() = JSONObject(publicJson)
}

internal fun interface ToolCatalog {
    fun list(principal: ToolPrincipal): List<ToolBinding>
}

private val toolNamePattern = Regex("[a-z][a-z0-9_]{0,63}")
private val emptyCatalog = ToolCatalog { emptyList() }

/** One snapshot only. Reproject from live grants before dispatch, even on a matching cache key. */
internal fun projectTools(api: ToolApi, review: List<ReviewedTool>, grants: ToolGrants): ToolCatalog {
    if (!grants.readEnabled || api.binding != "session" || api.document.opt("schemaVersion") != 1 ||
        api.serviceId != grants.serviceId || api.releaseId != grants.releaseId || api.schemaDigest != grants.schemaDigest ||
        review.size !in 1..8 || review.distinctBy { it.toolName }.size != review.size ||
        review.distinctBy { it.method }.size != review.size
    ) return emptyCatalog

    val key = ToolCatalogKey(grants.principal, api.serviceId, api.releaseId, api.schemaDigest,
        grants.policyRevision, grants.generation)
    val methods = api.document.optJSONObject("methods") ?: return emptyCatalog
    val bindings = try {
        review.sortedBy { it.toolName }.map { tool ->
            require(tool.serviceId == key.serviceId && tool.releaseId == key.releaseId &&
                tool.schemaDigest == key.schemaDigest && tool.appReleaseId == key.principal.appReleaseId &&
                tool.policyRevision == key.policyRevision)
            require(toolNamePattern.matches(tool.toolName) && tool.description.isNotBlank())
            val method = methods.getJSONObject(tool.method)
            require(tool.method != "stop" && tool.access in setOf("read", "control") && method.opt("access") == tool.access)
            val input = method.getJSONObject("input")
            val output = method.getJSONObject("output")
            require(input.opt("type") == "object" && output.opt("type") == "object")
            checkToolSchema(input, avatarFaces = tool.serviceId == AVATAR_SERVICE_ID && tool.method == "setExpression")
            checkToolSchema(output)
            val definition = JSONObject().put("name", tool.toolName).put("description", tool.description)
                .put("inputSchema", input).put("outputSchema", projectOutput(output, tool.resultFields))
            ToolBinding(key, tool.copy(resultFields = tool.resultFields.toSet()), definition.toString())
        }
    } catch (_: JSONException) {
        return emptyCatalog
    } catch (_: IllegalArgumentException) {
        return emptyCatalog
    }
    val allowed = bindings.filter { binding ->
        val tool = binding.review
        (tool.access == "read" || grants.writeEnabled) && tool.method in grants.serverMethods &&
            tool.method in grants.userMethods && tool.method in grants.agentMethods
    }
    return ToolCatalog { if (it == key.principal) allowed.toList() else emptyList() }
}

private fun projectOutput(schema: JSONObject, fields: Set<String>): JSONObject {
    val source = schema.getJSONObject("properties")
    val properties = JSONObject()
    fields.forEach { properties.put(it, source.getJSONObject(it)) }
    val required = JSONArray()
    for (field in requiredFields(schema)) if (field in fields) required.put(field)
    return JSONObject().put("type", "object").put("additionalProperties", false)
        .put("properties", properties).put("required", required)
}

private fun requiredFields(schema: JSONObject): List<String> {
    if (!schema.has("required")) return emptyList()
    val items = schema.getJSONArray("required")
    require(items.length() <= 64)
    return List(items.length()) { requireNotNull(items.get(it) as? String) }
}

// Narrow v1 for public tools. Container enums could disclose unprojected object fields.
private fun checkToolSchema(node: JSONObject, depth: Int = 1, avatarFaces: Boolean = false) {
    require(depth <= HostServiceManifestPolicy.MAX_SCHEMA_DEPTH)
    val type = node.opt("type")
    val keys = when (type) {
        "object" -> {
            require(node.opt("additionalProperties") == false)
            val properties = node.getJSONObject("properties")
            val required = requiredFields(node)
            require(required.distinct().size == required.size && required.all(properties::has))
            properties.keys().forEach { checkToolSchema(properties.getJSONObject(it), depth + 1, avatarFaces && it == "name") }
            setOf("type", "properties", "required", "additionalProperties")
        }
        "array" -> {
            checkToolSchema(node.getJSONObject("items"), depth + 1)
            checkBounds(node, "minItems", "maxItems")
            setOf("type", "items", "minItems", "maxItems")
        }
        "number", "integer" -> {
            checkBounds(node, "minimum", "maximum", count = false)
            setOf("type", "enum", "minimum", "maximum")
        }
        "string" -> {
            checkBounds(node, "minLength", "maxLength")
            setOf("type", "enum", "minLength", "maxLength")
        }
        "boolean", "null" -> setOf("type", "enum")
        else -> throw IllegalArgumentException()
    }
    require(node.keys().asSequence().all { it in keys })
    if (node.has("enum")) {
        val choices = node.getJSONArray("enum")
        require(choices.length() in 1..64 ||
                (avatarFaces && choices.length() == MAX_AVATAR_EXPRESSIONS + 1 && choices.optString(0) == "neutral"))
        val distinct = mutableSetOf<Any>()
        for (index in 0 until choices.length()) {
            val value = choices.get(index)
            require(when (type) {
                "number", "integer" -> value is Number && value.toDouble().isFinite() &&
                    (type == "number" || value.toDouble() % 1.0 == 0.0)
                "boolean" -> value is Boolean
                "string" -> value is String
                "null" -> value === JSONObject.NULL
                else -> false
            })
            require(distinct.add(if (value is Number) value.toDouble() else value))
        }
    }
}

private fun checkBounds(node: JSONObject, lower: String, upper: String, count: Boolean = true) {
    fun bound(key: String, default: Double): Double {
        if (!node.has(key)) return default
        val number = requireNotNull(node.get(key) as? Number).toDouble()
        require(number.isFinite() && (!count || (number >= 0 && number % 1.0 == 0.0)))
        return number
    }
    require(bound(lower, Double.NEGATIVE_INFINITY) <= bound(upper, Double.POSITIVE_INFINITY))
}
