package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Session-only view of an already verified v1 contract. Never coerce data with optString/optInt. */
internal class HostServiceValueValidator(api: ByteArray) {
    private val root = JSONObject(String(api, Charsets.UTF_8))
    private val methods = root.getJSONObject("methods")
    private val events = root.getJSONObject("events")
    fun input(name: String, raw: String) = check(methods.optJSONObject(name), "input", raw)
    fun output(name: String, raw: String) = check(methods.optJSONObject(name), "output", raw)
    fun event(name: String, raw: String) = check(events.optJSONObject(name), "payload", raw)

    private fun check(spec: JSONObject?, field: String, raw: String): Boolean {
        if (spec == null || HostServicePolicy.utf8Length(raw) > 65536) return false
        return runCatching {
            val value = JSONTokener(raw).nextValue()
            !spec.has(field) || ServiceSchemaValue.matches(spec.getJSONObject(field), value)
        }.getOrDefault(false)
    }
}

internal object ServiceSchemaValue {
    fun matches(schema: JSONObject, value: Any): Boolean {
        val choices = schema.optJSONArray("enum")
        if (choices != null && (0 until choices.length()).none { equal(choices.get(it), value) }) return false
        fun bounded(n: Number, lower: String, upper: String): Boolean =
            n.toDouble().isFinite() && (!schema.has(lower) || n.toDouble() >= schema.getDouble(lower)) &&
                (!schema.has(upper) || n.toDouble() <= schema.getDouble(upper))
        return when (schema.optString("type", "")) {
            "null" -> value === JSONObject.NULL
            "boolean" -> value is Boolean
            "integer", "number" -> value is Number && bounded(value, "minimum", "maximum") &&
                (schema.getString("type") != "integer" || value.toDouble() % 1.0 == 0.0)
            "string" -> value is String && bounded(value.codePointCount(0, value.length), "minLength", "maxLength")
            "object" -> {
                if (value !is JSONObject) return false
                val props = schema.optJSONObject("properties") ?: JSONObject()
                val required = schema.optJSONArray("required") ?: JSONArray()
                (0 until required.length()).all { value.has(required.getString(it)) } &&
                    value.keys().asSequence().all { props.has(it) && matches(props.getJSONObject(it), value.get(it)) }
            }
            "array" -> value is JSONArray && bounded(value.length(), "minItems", "maxItems") &&
                (!schema.has("items") || (0 until value.length()).all { matches(schema.getJSONObject("items"), value.get(it)) })
            "" -> true
            else -> false
        }
    }

    private fun equal(a: Any, b: Any): Boolean = when {
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        a is JSONObject && b is JSONObject -> a.length() == b.length() &&
            a.keys().asSequence().all { b.has(it) && equal(a.get(it), b.get(it)) }
        a is JSONArray && b is JSONArray -> a.length() == b.length() &&
            (0 until a.length()).all { equal(a.get(it), b.get(it)) }
        else -> a == b
    }
}

internal fun sessionJson(value: Any?): String = if (value is String) JSONObject.quote(value) else value?.toString() ?: "null"
