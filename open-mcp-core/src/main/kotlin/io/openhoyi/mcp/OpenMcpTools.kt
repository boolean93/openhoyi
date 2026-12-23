package io.openhoyi.mcp

import org.json.JSONArray
import org.json.JSONObject

data class McpToolAnnotations(
    val readOnlyHint: Boolean,
    val destructiveHint: Boolean = false,
    val idempotentHint: Boolean = readOnlyHint,
    val openWorldHint: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("readOnlyHint", readOnlyHint)
        .put("destructiveHint", destructiveHint)
        .put("idempotentHint", idempotentHint)
        .put("openWorldHint", openWorldHint)
}

data class McpCallContext(
    val clientId: String,
    val clientName: String,
    val grantedScopes: Set<OpenMcpScope>,
)

data class McpToolResult(
    val contentText: String,
    val isError: Boolean = false,
)

data class McpToolDefinition(
    val name: String,
    val title: String,
    val description: String,
    val requiredScope: OpenMcpScope,
    val inputSchema: JSONObject,
    val annotations: McpToolAnnotations,
    val execute: (arguments: JSONObject, context: McpCallContext) -> McpToolResult,
) {
    fun toDescriptorJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("title", title)
        .put("description", description)
        .put("inputSchema", inputSchema)
        .put("annotations", annotations.toJson())
}

/**
 * Concise JSON Schema builder for MCP tool inputSchema declarations.
 */
object McpSchemaBuilder {
    fun obj(
        required: List<String> = emptyList(),
        additionalProperties: Boolean = false,
        properties: MutableMap<String, JSONObject>.() -> Unit = {},
    ): JSONObject {
        val propMap = LinkedHashMap<String, JSONObject>()
        propMap.properties()
        val propsJson = JSONObject()
        for ((k, v) in propMap) {
            propsJson.put(k, v)
        }
        return JSONObject()
            .put("type", "object")
            .put("properties", propsJson)
            .put("additionalProperties", additionalProperties)
            .apply {
                if (required.isNotEmpty()) {
                    put("required", JSONArray(required))
                }
            }
    }

    fun string(
        description: String,
        enum: List<String>? = null,
        maxLength: Int? = null,
    ): JSONObject = JSONObject()
        .put("type", "string")
        .put("description", description)
        .apply {
            if (!enum.isNullOrEmpty()) put("enum", JSONArray(enum))
            if (maxLength != null) put("maxLength", maxLength)
        }

    fun nullableString(
        description: String,
        enum: List<String>? = null,
        maxLength: Int? = null,
    ): JSONObject = JSONObject()
        .put("type", JSONArray(listOf("string", "null")))
        .put("description", description)
        .apply {
            if (!enum.isNullOrEmpty()) put("enum", JSONArray(enum))
            if (maxLength != null) put("maxLength", maxLength)
        }

    fun integer(
        description: String,
        minimum: Long? = null,
        maximum: Long? = null,
    ): JSONObject = JSONObject()
        .put("type", "integer")
        .put("description", description)
        .apply {
            if (minimum != null) put("minimum", minimum)
            if (maximum != null) put("maximum", maximum)
        }

    fun nullableInteger(
        description: String,
        minimum: Long? = null,
        maximum: Long? = null,
        enum: List<Int>? = null,
    ): JSONObject = JSONObject()
        .put("type", JSONArray(listOf("integer", "null")))
        .put("description", description)
        .apply {
            if (minimum != null) put("minimum", minimum)
            if (maximum != null) put("maximum", maximum)
            if (!enum.isNullOrEmpty()) put("enum", JSONArray(enum))
        }

    fun number(
        description: String,
        minimum: Double? = null,
        maximum: Double? = null,
    ): JSONObject = JSONObject()
        .put("type", "number")
        .put("description", description)
        .apply {
            if (minimum != null) put("minimum", minimum)
            if (maximum != null) put("maximum", maximum)
        }

    fun nullableNumber(
        description: String,
        minimum: Double? = null,
        maximum: Double? = null,
    ): JSONObject = JSONObject()
        .put("type", JSONArray(listOf("number", "null")))
        .put("description", description)
        .apply {
            if (minimum != null) put("minimum", minimum)
            if (maximum != null) put("maximum", maximum)
        }

    fun boolean(description: String): JSONObject = JSONObject()
        .put("type", "boolean")
        .put("description", description)

    fun rawObject(description: String): JSONObject = JSONObject()
        .put("type", "object")
        .put("description", description)
}
