package com.example.llama

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.Yaml
import java.io.InputStream
import java.util.concurrent.TimeUnit

class ToolManager(private val context: Context) {

    private val TAG = "ToolManager"
    private val BASE_URL = "https://serverlest-topicos-gateway-8zoia048.uc.gateway.dev"
    private var toolsDescription: String = ""
    
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val endpointMapping = mutableMapOf<String, Map<String, String>>()

    init {
        loadToolsFromAssets()
    }

    private fun loadToolsFromAssets() {
        try {
            val fileName = if (context.assets.list("")?.contains("openapi.yaml") == true) {
                "openapi.yaml"
            } else {
                "openapi.json"
            }

            Log.i(TAG, "Loading tools from $fileName")
            val inputStream: InputStream = context.assets.open(fileName)
            
            val yaml = Yaml()
            val obj = yaml.load<Map<String, Any>>(inputStream)
            parseOpenApiMap(obj)
            
            inputStream.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error loading openapi file: ${e.message}")
            toolsDescription = "No tools available."
        }
    }

    private fun parseOpenApiMap(root: Map<String, Any>) {
        val paths = root["paths"] as? Map<String, Any> ?: return
        val components = root["components"] as? Map<String, Any>
        val schemas = components?.get("schemas") as? Map<String, Any>
        val toolsArray = JSONArray()

        for ((path, methods) in paths) {
            if (methods is Map<*, *>) {
                for ((method, details) in methods) {
                    if (details is Map<*, *>) {
                        val operationId = details["operationId"]?.toString() ?: continue
                        val summary = details["summary"]?.toString() ?: ""
                        
                        endpointMapping[operationId] = mapOf(
                            "method" to method.toString().uppercase(),
                            "url" to path
                        )

                        val toolObj = JSONObject()
                        toolObj.put("type", "function")
                        val functionObj = JSONObject()
                        functionObj.put("name", operationId)
                        functionObj.put("description", summary)
                        
                        val requestBody = details["requestBody"] as? Map<*, *>
                        val content = requestBody?.get("content") as? Map<*, *>
                        val jsonContent = content?.get("application/json") as? Map<*, *>
                        val schema = jsonContent?.get("schema") as? Map<*, *>

                        if (schema != null) {
                            val parameters = resolveSchema(schema, schemas)
                            functionObj.put("parameters", parameters)
                        }

                        toolObj.put("function", functionObj)
                        toolsArray.put(toolObj)
                    }
                }
            }
        }

        val sb = StringBuilder()
        sb.append("Eres un asistente de inventario experto. Responde SIEMPRE en español.\n")
        sb.append("Utiliza las herramientas disponibles cuando el usuario te pida realizar acciones.\n")
        sb.append("Herramientas disponibles:\n")
        sb.append(toolsArray.toString(2))
        sb.append("\n\nPara llamar a una herramienta, DEBES usar este formato JSON EXACTO:\n")
        sb.append("{\"call_tool\": \"operationId\", \"params\": { ... }}\n")
        toolsDescription = sb.toString()
    }

    /**
     * Recursively resolves an OpenAPI schema into a JSON structure for AI tools.
     */
    private fun resolveSchema(schema: Map<*, *>, allSchemas: Map<String, Any>?): JSONObject {
        val result = JSONObject()
        
        // Handle $ref
        val ref = schema["\$ref"]?.toString()
        if (ref != null) {
            val schemaName = ref.substringAfterLast("/")
            val resolved = allSchemas?.get(schemaName) as? Map<*, *>
            return if (resolved != null) resolveSchema(resolved, allSchemas) else result
        }

        val type = schema["type"]?.toString() ?: "object"
        result.put("type", type)

        if (type == "object") {
            val properties = JSONObject()
            val props = schema["properties"] as? Map<*, *>
            props?.forEach { (key, value) ->
                if (value is Map<*, *>) {
                    properties.put(key.toString(), resolveSchema(value, allSchemas))
                }
            }
            result.put("properties", properties)
            
            val requiredList = schema["required"] as? List<*>
            if (requiredList != null) {
                val requiredArray = JSONArray()
                requiredList.forEach { requiredArray.put(it.toString()) }
                result.put("required", requiredArray)
            }
        } else if (type == "array") {
            val items = schema["items"] as? Map<*, *>
            if (items != null) {
                result.put("items", resolveSchema(items, allSchemas))
            }
        }

        // Add description if available
        schema["description"]?.let { result.put("description", it.toString()) }

        return result
    }

    suspend fun executeToolCall(operationId: String, params: JSONObject): String = withContext(Dispatchers.IO) {
        val mapping = endpointMapping[operationId] ?: return@withContext "Error: Tool $operationId not found."
        val url = "$BASE_URL${mapping["url"]}"
        val method = mapping["method"] ?: "POST"

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val body = params.toString().toRequestBody(mediaType)

        val request = Request.Builder()
            .url(url)
            .method(method, body)
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val responseBody = response.body?.string() ?: "Empty response"
                if (response.isSuccessful) "Success: $responseBody" else "Error ${response.code}: $responseBody"
            }
        } catch (e: Exception) {
            "Network Error: ${e.message}"
        }
    }

    fun getToolsSystemPrompt(): String {
        return toolsDescription
    }

    fun detectToolCalls(response: String): List<JSONObject> {
        val calls = mutableListOf<JSONObject>()
        var i = 0
        while (i < response.length) {
            // Buscamos {"call_tool" pero permitiendo espacios: \{\s*"call_tool"
            val matchStart = Regex("\\{\\s*\"call_tool\"").find(response, i)
            if (matchStart == null) break
            
            val startIdx = matchStart.range.first
            var braceCount = 0
            var endIdx = -1
            for (j in startIdx until response.length) {
                if (response[j] == '{') braceCount++
                else if (response[j] == '}') {
                    braceCount--
                    if (braceCount == 0) {
                        endIdx = j
                        break
                    }
                }
            }

            if (endIdx != -1) {
                try {
                    val jsonStr = response.substring(startIdx, endIdx + 1)
                    calls.add(JSONObject(jsonStr))
                    i = endIdx + 1
                } catch (e: Exception) {
                    i = startIdx + 1
                }
            } else {
                break
            }
        }
        return calls
    }
}
