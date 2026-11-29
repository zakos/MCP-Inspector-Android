package com.example.mcpinspector.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.mcpinspector.data.ProfileStore
import com.example.mcpinspector.data.ServerProfile
import com.example.mcpinspector.log.LogStore
import com.example.mcpinspector.mcp.JsonRpcResponse
import com.example.mcpinspector.mcp.McpClient
import com.example.mcpinspector.mcp.ToolDescriptor
import com.example.mcpinspector.mcp.ToolsListOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed interface ConnectionStatus {
    data object Idle : ConnectionStatus
    data object Connecting : ConnectionStatus
    data object Connected : ConnectionStatus
    data class Error(val message: String) : ConnectionStatus
}

data class ConnectionUiState(
    val status: ConnectionStatus = ConnectionStatus.Idle,
    val capabilities: JsonObject? = null,
    val serverInfo: JsonObject? = null,
    val tools: List<ToolDescriptor> = emptyList(),
)

data class ToolCallUiState(
    val isLoading: Boolean = false,
    val response: JsonRpcResponse? = null,
    /** Transport-level error (network failure); protocol-level errors arrive as [response]. */
    val error: String? = null,
)

/** Maps a Ktor/Java network exception to a user-facing Hungarian message. */
internal fun networkErrorMessage(t: Throwable): String = when (t) {
    is io.ktor.client.network.sockets.ConnectTimeoutException -> "Nem sikerült kapcsolódni: időtúllépés. Ellenőrizd a címet és a hálózatot."
    is io.ktor.client.network.sockets.SocketTimeoutException -> "A szerver nem válaszolt időben."
    is io.ktor.client.plugins.HttpRequestTimeoutException -> "A kérés túllépte az időlimitet."
    is java.net.UnknownHostException -> "A kiszolgáló nem található: ellenőrizd a címet."
    is java.net.ConnectException -> "Nem sikerült kapcsolódni: ${t.message ?: "ismeretlen hiba"}"
    is java.io.IOException -> "Hálózati hiba: ${t.message ?: "ismeretlen hiba"}"
    else -> "Váratlan hiba: ${t.message ?: t.javaClass.simpleName}"
}

class AppViewModel(
    application: Application,
    /** Test seam: lets tests inject a McpClient backed by a scripted HTTP engine. */
    private val clientFactory: (ServerProfile) -> McpClient = { profile ->
        McpClient(profile) { exchange -> LogStore.record(profile.name, exchange) }
    },
) : AndroidViewModel(application) {

    private val profileStore = ProfileStore(application)

    val profiles: StateFlow<List<ServerProfile>> = profileStore.profiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val logEntries = LogStore.entries

    private var client: McpClient? = null
    private var toolCallJob: Job? = null

    private val _connection = MutableStateFlow(ConnectionUiState())
    val connection: StateFlow<ConnectionUiState> = _connection

    private val _toolCall = MutableStateFlow(ToolCallUiState())
    val toolCall: StateFlow<ToolCallUiState> = _toolCall

    fun saveProfile(profile: ServerProfile) {
        viewModelScope.launch { profileStore.upsert(profile) }
    }

    fun deleteProfile(id: String) {
        viewModelScope.launch { profileStore.delete(id) }
    }

    fun connect(profile: ServerProfile) {
        // A régi in-flight tool-hívás leállítása, mielőtt a klienst lezárjuk:
        // cancel után a coroutine CancellationException-t dob, nem írja felül az állapotot.
        toolCallJob?.cancel()
        client?.close()
        _toolCall.value = ToolCallUiState()
        _connection.value = ConnectionUiState(status = ConnectionStatus.Connecting)

        val newClient = clientFactory(profile)
        client = newClient

        viewModelScope.launch {
            val initResponse = try {
                newClient.initialize()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _connection.value = ConnectionUiState(status = ConnectionStatus.Error(networkErrorMessage(e)))
                return@launch
            }
            val initError = initResponse.error
            if (initError != null) {
                _connection.value = ConnectionUiState(status = ConnectionStatus.Error(initError.message))
                return@launch
            }

            val outcome = try {
                newClient.listTools()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ToolsListOutcome.Error(JsonRpcError(code = -1, message = networkErrorMessage(e)))
            }
            when (outcome) {
                is ToolsListOutcome.Success -> _connection.value = ConnectionUiState(
                    status = ConnectionStatus.Connected,
                    capabilities = newClient.capabilities,
                    serverInfo = newClient.serverInfo,
                    tools = outcome.tools,
                )

                is ToolsListOutcome.Error -> _connection.value = ConnectionUiState(
                    status = ConnectionStatus.Error(outcome.error.message),
                    capabilities = newClient.capabilities,
                    serverInfo = newClient.serverInfo,
                )
            }
        }
    }

    fun callTool(name: String, arguments: JsonObject) {
        val activeClient = client ?: return
        _toolCall.value = ToolCallUiState(isLoading = true)
        toolCallJob = viewModelScope.launch {
            val response = try {
                activeClient.callTool(name, arguments)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JsonRpcResponse(
                    id = JsonPrimitive(0),
                    error = JsonRpcError(code = -1, message = networkErrorMessage(e)),
                )
            }
            // Ha közben más profilhoz csatlakoztunk (connect lezárta a klienst),
            // az elavult választ eldobjuk - nem írhatja felül az új állapotot.
            if (client !== activeClient) return@launch
            _toolCall.value = ToolCallUiState(isLoading = false, response = response)
        }
    }

    fun clearLog() = LogStore.clear()

    override fun onCleared() {
        client?.close()
    }
}
