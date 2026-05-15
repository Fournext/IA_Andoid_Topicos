package com.example.llama

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.gguf.GgufMetadata
import com.arm.aichat.InferenceEngine
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val TAG = "MainActivity"
    private val PREFS_NAME = "AiStudioPrefs"
    private val KEY_LAST_URI = "last_model_uri"
    private val KEY_LAST_META = "last_model_metadata"

    private lateinit var engine: InferenceEngine
    private lateinit var ggufTv: TextView
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton
    private lateinit var loadingIndicator: LinearProgressIndicator

    private val messages = mutableListOf<Message>()
    private var lastAssistantMsg = StringBuilder()
    private val messageAdapter = MessageAdapter(messages)
    private lateinit var toolManager: ToolManager
    private var generationJob: Job? = null
    
    private var isModelReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback { Log.w(TAG, "Ignore back press for simplicity") }

        toolManager = ToolManager(this)

        // Find views
        ggufTv = findViewById(R.id.gguf)
        messagesRv = findViewById(R.id.messages)
        messagesRv.layoutManager = LinearLayoutManager(this).apply {
            reverseLayout = true
            stackFromEnd = false
        }
        messagesRv.adapter = messageAdapter
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)
        loadingIndicator = findViewById(R.id.loading_indicator)

        // Upon CTA button tapped
        userActionFab.setOnClickListener {
            if (isModelReady) {
                handleUserInput()
            } else {
                getFolder.launch(null)
            }
        }

        // Initialize engine
        lifecycleScope.launch(Dispatchers.Default) {
            engine = AiChat.getInferenceEngine(applicationContext)
            
            // Auto-load logic
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val lastUriStr = prefs.getString(KEY_LAST_URI, null)
            if (lastUriStr != null) {
                val lastUri = Uri.parse(lastUriStr)
                withContext(Dispatchers.Main) {
                    loadingIndicator.visibility = LinearProgressIndicator.VISIBLE
                    ggufTv.text = "Restoring last model..."
                }
                // If it's a folder URI, scan it. If it's a file URI, load it.
                if (lastUriStr.contains("primary%3A")) { // Simple heuristic for folder URIs
                     scanFolderForModels(lastUri)
                } else {
                     handleSelectedModel(lastUri)
                }
            }
        }
    }

    private fun handleUserInput() {
        val text = userInputEt.text.toString().trim()
        if (text.isEmpty()) return

        userInputEt.text.clear()
        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        messages.add(0, Message(UUID.randomUUID().toString(), text, true))
        messageAdapter.notifyItemInserted(0)
        messagesRv.scrollToPosition(0)

        processMessage(text)
    }

    private fun processMessage(prompt: String) {
        lastAssistantMsg = StringBuilder()
        messages.add(0, Message(UUID.randomUUID().toString(), "", false))
        messageAdapter.notifyItemInserted(0)
        messagesRv.scrollToPosition(0)

        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            val responseBuilder = StringBuilder()
            try {
                engine.sendUserPrompt(prompt)
                    .onCompletion {
                        val fullResponse = responseBuilder.toString()
                        val toolCalls = toolManager.detectToolCalls(fullResponse)
                        withContext(Dispatchers.Main) {
                            if (toolCalls.isNotEmpty()) {
                                executeToolsAndContinue(toolCalls)
                            } else {
                                userInputEt.isEnabled = true
                                userActionFab.isEnabled = true
                                userActionFab.setImageResource(android.R.drawable.ic_menu_send)
                            }
                        }
                    }
                    .collect { token ->
                        responseBuilder.append(token)
                        withContext(Dispatchers.Main) {
                            if (messages.isNotEmpty() && !messages[0].isUser) {
                                lastAssistantMsg.append(token)
                                messages[0] = messages[0].copy(content = lastAssistantMsg.toString())
                                messageAdapter.notifyItemChanged(0)
                            }
                        }
                    }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    messages.add(0, Message(UUID.randomUUID().toString(), "❌ Error de generación: ${e.message}", false))
                    messageAdapter.notifyItemInserted(0)
                    userInputEt.isEnabled = true
                    userActionFab.isEnabled = true
                }
            }
        }
    }

    private suspend fun executeToolsAndContinue(calls: List<org.json.JSONObject>) {
        val allResults = StringBuilder()
        for (call in calls) {
            val toolId = call.optString("call_tool")
            val params = call.optJSONObject("params") ?: org.json.JSONObject()
            
            withContext(Dispatchers.Main) {
                messages.add(0, Message(UUID.randomUUID().toString(), "⚙️ Ejecutando $toolId...", false))
                messageAdapter.notifyItemInserted(0)
                messagesRv.scrollToPosition(0)
            }

            val result = toolManager.executeToolCall(toolId, params)
            allResults.append("Tool $toolId result: $result\n")
            
            withContext(Dispatchers.Main) {
                messages.add(0, Message(UUID.randomUUID().toString(), "📡 Resultado: $result", false))
                messageAdapter.notifyItemInserted(0)
                messagesRv.scrollToPosition(0)
            }
        }
        
        // Final feedback to AI
        withContext(Dispatchers.Main) {
            val toolResponsePrompt = "Resultados de la ejecución de herramientas:\n$allResults\nExplica estos resultados al usuario en español."
            processMessage(toolResponsePrompt)
        }
    }

    private val getFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { 
            // Persist folder permission
            try {
                contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_LAST_URI, it.toString()).apply()
            } catch (e: Exception) { Log.e(TAG, "Failed to persist folder permission", e) }
            scanFolderForModels(it) 
        }
    }

    private fun scanFolderForModels(treeUri: Uri) {
        val root = DocumentFile.fromTreeUri(this, treeUri)
        val ggufFile = root?.listFiles()?.find { it.name?.endsWith(".gguf") == true }

        if (ggufFile != null) {
            handleSelectedModel(ggufFile.uri)
        } else {
            Toast.makeText(this, "No .gguf file found in this folder.", Toast.LENGTH_SHORT).show()
            loadingIndicator.visibility = LinearProgressIndicator.GONE
        }
    }

    private fun handleSelectedModel(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val modelName = DocumentFile.fromSingleUri(this@MainActivity, uri)?.name ?: "model.gguf"
                
                withContext(Dispatchers.Main) {
                    loadingIndicator.visibility = LinearProgressIndicator.VISIBLE
                    ggufTv.text = "Opening $modelName..."
                }

                contentResolver.openInputStream(uri)?.use { input ->
                    val file = File(cacheDir, modelName)
                    FileOutputStream(file).use { output -> input.copyTo(output) }
                    
                    engine.loadModel(file.absolutePath)
                    engine.setSystemPrompt(toolManager.getToolsSystemPrompt())

                    isModelReady = true
                    withContext(Dispatchers.Main) {
                        loadingIndicator.visibility = LinearProgressIndicator.GONE
                        ggufTv.text = "Model: $modelName\n(Ready with Tools)"
                        userActionFab.setImageResource(android.R.drawable.ic_menu_send)
                        userActionFab.isEnabled = true
                        userInputEt.isEnabled = true
                        userInputEt.requestFocus()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading model", e)
                withContext(Dispatchers.Main) {
                    loadingIndicator.visibility = LinearProgressIndicator.GONE
                    ggufTv.text = "Error loading model: ${e.message}"
                }
            }
        }
    }
}

fun GgufMetadata.filename() = when {
    basic.name != null -> basic.name + (basic.sizeLabel?.let { "-$it" } ?: "")
    architecture?.architecture != null -> architecture?.architecture + "-" + (basic.uuid ?: System.currentTimeMillis())
    else -> "model-${System.currentTimeMillis()}"
}
