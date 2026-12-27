package com.offlinechat

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val MAX_MODEL_BYTES = 1_200L * 1024L * 1024L

class MainActivity : ComponentActivity() {
    private lateinit var database: ChatDatabase
    private val preferences by lazy { getSharedPreferences("offline_chat", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        database = Room.databaseBuilder(applicationContext, ChatDatabase::class.java, "chat.db").build()
        setContent {
            MaterialTheme {
                OfflineChatApp(
                    database = database,
                    initialModelPath = preferences.getString("modelPath", null),
                    initialSettings = AppSettings.from(preferences),
                    importModel = ::importModel,
                    onSaveSettings = { it.store(preferences) }
                )
            }
        }
    }

    private fun importModel(uri: Uri): String {
        val name = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameColumn = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameColumn >= 0) cursor.getString(nameColumn) else null
        } ?: "model.gguf"
        if (!name.endsWith(".gguf", ignoreCase = true)) {
            throw IOException(getString(R.string.choose_gguf_error))
        }
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            if (descriptor.length > MAX_MODEL_BYTES) {
                throw IOException(getString(R.string.oversize_model_error))
            }
        }

        val target = File(filesDir, "model.gguf")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_MODEL_BYTES) {
                            throw IOException(getString(R.string.oversize_model_error))
                        }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: throw IOException(getString(R.string.read_model_error))
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        preferences.edit().putString("modelPath", target.absolutePath).apply()
        return target.absolutePath
    }

    override fun onDestroy() {
        if (::database.isInitialized) database.close()
        super.onDestroy()
    }
}

private enum class AppTab(val labelResource: Int) {
    Chat(R.string.tab_chat), Models(R.string.tab_models), Settings(R.string.tab_settings)
}

@Composable
private fun OfflineChatApp(
    database: ChatDatabase,
    initialModelPath: String?,
    initialSettings: AppSettings,
    importModel: (Uri) -> String,
    onSaveSettings: (AppSettings) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val messages = remember { mutableStateListOf<ChatMessage>() }
    var activeTab by remember { mutableStateOf(AppTab.Chat) }
    var modelPath by remember { mutableStateOf(initialModelPath) }
    var modelLoaded by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(initialSettings) }
    var generating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        messages.addAll(withContext(Dispatchers.IO) { database.messages().getAll() })
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        icon = {},
                        label = { Text(stringResource(tab.labelResource)) }
                    )
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp)) }
            when (activeTab) {
                AppTab.Chat -> ChatScreen(
                    messages = messages,
                    modelLoaded = modelLoaded,
                    generating = generating,
                    onSend = { text ->
                        if (!modelLoaded || generating) return@ChatScreen
                        generating = true
                        error = null
                        val userMessage = ChatMessage(role = "user", text = text)
                        val answer = ChatMessage(role = "assistant", text = "")
                        val history = messages.toList() + userMessage
                        messages.add(userMessage)
                        messages.add(answer)
                        val answerIndex = messages.lastIndex
                        var generatedText = ""
                        scope.launch {
                            try {
                                val assistantId = withContext(Dispatchers.IO) {
                                    database.messages().insert(userMessage)
                                    database.messages().insert(answer)
                                }
                                val prompt = buildString {
                                    append(if (settings.studyMode) {
                                        "You are a helpful study assistant. Explain clearly and simply."
                                    } else {
                                        "You are a helpful assistant."
                                    })
                                    history.forEach { append("\n${it.role}: ${it.text}") }
                                    append("\nassistant:")
                                }
                                val generationSucceeded = withContext(Dispatchers.IO) {
                                    LlamaNative.nativeGenerate(
                                        prompt, 256, settings.topK, settings.topP,
                                        settings.temperature, settings.repeatPenalty
                                    ) { token ->
                                        generatedText += token
                                        val currentText = generatedText
                                        scope.launch {
                                            if (answerIndex < messages.size) {
                                                messages[answerIndex] = answer.copy(text = currentText)
                                            }
                                        }
                                    }
                                }
                                val finalAnswer = answer.copy(text = generatedText)
                                withContext(Dispatchers.IO) { database.messages().update(finalAnswer.copy(id = assistantId)) }
                                if (!generationSucceeded) error = context.getString(R.string.generation_error)
                            } catch (exception: Exception) {
                                error = exception.message ?: context.getString(R.string.generation_error)
                            } finally {
                                generating = false
                            }
                        }
                    }
                )
                AppTab.Models -> ModelManagerScreen(
                    modelPath = modelPath,
                    loaded = modelLoaded,
                    onImport = { uri ->
                        modelLoaded = false
                        scope.launch {
                            try {
                                val importedPath = withContext(Dispatchers.IO) {
                                    LlamaNative.nativeUnloadModel()
                                    importModel(uri)
                                }
                                modelLoaded = false
                                modelPath = importedPath
                                error = null
                            } catch (exception: Exception) {
                                error = exception.message ?: context.getString(R.string.import_model_error)
                            }
                        }
                    },
                    onLoad = {
                        val path = modelPath
                        if (path == null) {
                            error = context.getString(R.string.import_first_error)
                        } else {
                            scope.launch {
                                modelLoaded = withContext(Dispatchers.IO) {
                                    LlamaNative.nativeLoadModel(path, settings.contextLength, settings.threads)
                                }
                                error = if (modelLoaded) null else context.getString(R.string.model_load_error)
                            }
                        }
                    },
                    onUnload = {
                        scope.launch(Dispatchers.IO) { LlamaNative.nativeUnloadModel() }
                        modelLoaded = false
                    }
                )
                AppTab.Settings -> SettingsScreen(
                    settings = settings,
                    onSettingsChange = {
                        settings = it
                        onSaveSettings(it)
                    }
                )
            }
        }
    }
}

@Composable
private fun ChatScreen(
    messages: List<ChatMessage>,
    modelLoaded: Boolean,
    generating: Boolean,
    onSend: (String) -> Unit
) {
    var draft by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text(stringResource(if (modelLoaded) R.string.offline_ready else R.string.load_model_to_begin))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages) { message ->
                Surface(
                    color = if (message.role == "user") MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        stringResource(
                            R.string.message_bubble,
                            message.role.replaceFirstChar(Char::uppercase),
                            message.text
                        ),
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.weight(1f),
                label = { Text(stringResource(R.string.message_label)) },
                enabled = modelLoaded && !generating
            )
            Button(
                enabled = draft.isNotBlank() && modelLoaded && !generating,
                onClick = {
                    val text = draft.trim()
                    draft = ""
                    onSend(text)
                }
            ) { Text(stringResource(R.string.send)) }
        }
    }
}

@Composable
private fun ModelManagerScreen(
    modelPath: String?,
    loaded: Boolean,
    onImport: (Uri) -> Unit,
    onLoad: () -> Unit,
    onUnload: () -> Unit
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImport(uri)
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.recommended_models), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.smollm_recommendation))
        Text(stringResource(R.string.qwen_recommendation))
        Text(stringResource(R.string.model_size_warning))
        Spacer(Modifier.height(8.dp))
        Text(modelPath?.substringAfterLast('/') ?: stringResource(R.string.no_model_imported))
        Text(stringResource(if (loaded) R.string.model_loaded_cpu else R.string.model_not_loaded))
        Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_gguf)) }
        Button(onClick = onLoad, enabled = modelPath != null && !loaded) { Text(stringResource(R.string.load_model)) }
        Button(onClick = onUnload, enabled = loaded) { Text(stringResource(R.string.unload_model)) }
    }
}

@Composable
private fun SettingsScreen(settings: AppSettings, onSettingsChange: (AppSettings) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(stringResource(R.string.inference_settings), style = MaterialTheme.typography.titleLarge)
        SettingField(stringResource(R.string.context_length), settings.contextLength.toString()) {
            it.toIntOrNull()?.let { value -> onSettingsChange(settings.copy(contextLength = value.coerceIn(256, 4096))) }
        }
        SettingField(stringResource(R.string.cpu_threads), settings.threads.toString()) {
            it.toIntOrNull()?.let { value -> onSettingsChange(settings.copy(threads = value.coerceIn(1, 8))) }
        }
        SettingField(stringResource(R.string.temperature), settings.temperature.toString()) {
            it.toFloatOrNull()?.let { value -> onSettingsChange(settings.copy(temperature = value.coerceIn(0.1f, 2f))) }
        }
        SettingField(stringResource(R.string.top_k), settings.topK.toString()) {
            it.toIntOrNull()?.let { value -> onSettingsChange(settings.copy(topK = value.coerceIn(1, 100))) }
        }
        SettingField(stringResource(R.string.top_p), settings.topP.toString()) {
            it.toFloatOrNull()?.let { value -> onSettingsChange(settings.copy(topP = value.coerceIn(0.1f, 1f))) }
        }
        SettingField(stringResource(R.string.repeat_penalty), settings.repeatPenalty.toString()) {
            it.toFloatOrNull()?.let { value -> onSettingsChange(settings.copy(repeatPenalty = value.coerceIn(1f, 2f))) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.study_mode), modifier = Modifier.weight(1f))
            Switch(
                checked = settings.studyMode,
                onCheckedChange = { onSettingsChange(settings.copy(studyMode = it)) }
            )
        }
        Text(stringResource(R.string.settings_reload_note), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SettingField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
    )
}
