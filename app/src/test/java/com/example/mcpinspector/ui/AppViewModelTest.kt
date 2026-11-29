package com.example.mcpinspector.ui

import androidx.test.core.app.ApplicationProvider
import com.example.mcpinspector.data.ServerProfile
import com.example.mcpinspector.mcp.McpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests [AppViewModel]'s connection error handling and client lifecycle with
 * kotlinx-coroutines-test ([MainDispatcherRule]) and a scripted MockEngine HTTP layer.
 *
 * Depends on the small refactor that makes the client injectable: AppViewModel now takes a
 * `clientFactory: (ServerProfile) -> McpClient` parameter, and McpClient's `close()` is `open`
 * so tests can count closure of the previous client.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    /** Real McpClient wired to a scripted failing HTTP engine, with close() counting. */
    private class CloseTrackingClient(
        profile: ServerProfile,
        httpClient: HttpClient,
    ) : McpClient(profile, onExchange = {}, httpClient = httpClient) {
        var closeCount = 0
            private set
        override fun close() {
            closeCount++
            super.close()
        }
    }

    private fun failingHttp(): HttpClient = HttpClient(MockEngine { _ ->
        respond(
            content = "boom",
            status = HttpStatusCode.InternalServerError,
            headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
        )
    })

    /** Valid initialize + tools/list válaszok, hogy a connect sikeres legyen. */
    private val initJson =
        """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"t","version":"1"}}}"""

    private val toolsJson =
        """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"echo","description":"echoes","inputSchema":{"type":"object"}}]}}"""

    private fun okCall(id: Int, result: String): String =
        """{"jsonrpc":"2.0","id":$id,"result":$result}"""

    private fun connectSucceedingHttp(toolCallHandler: suspend (callCount: Int) -> String?): HttpClient {
        var callCount = 0
        return HttpClient(MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            when {
                body.contains("\"initialize\"") -> respond(
                    content = initJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                )
                body.contains("\"tools/list\"") -> respond(
                    content = toolsJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                )
                body.contains("\"tools/call\"") -> {
                    callCount++
                    val result = toolCallHandler(callCount)
                    if (result == null) throw IOException("call szállt el")
                    respond(
                        content = okCall(id = 2 + callCount, result = result),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                    )
                }
                else -> respond(
                    content = "{}",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                )
            }
        })
    }

    private fun viewModel(created: MutableList<CloseTrackingClient>): AppViewModel =
        AppViewModel(ApplicationProvider.getApplicationContext()) { profile ->
            CloseTrackingClient(profile, failingHttp()).also { created += it }
        }

    @Test
    fun `failed initialize surfaces ConnectionStatus_Error`() = runTest {
        val created = mutableListOf<CloseTrackingClient>()
        val vm = viewModel(created)

        vm.connect(ServerProfile(name = "failing", url = "https://failing.example/mcp"))
        // Wait until the connect coroutine left the Connecting state (HTTP 500 → JsonRpc error).
        vm.connection.first { it.status !is ConnectionStatus.Connecting }

        val status = vm.connection.value.status
        assertTrue(status is ConnectionStatus.Error)
        assertTrue((status as ConnectionStatus.Error).message.contains("500"))
        // a failed connect must not close the (still current) client
        assertEquals(0, created[0].closeCount)
    }

    @Test
    fun `second connect closes the previous client`() = runTest {
        val created = mutableListOf<CloseTrackingClient>()
        val vm = viewModel(created)

        vm.connect(ServerProfile(name = "a", url = "https://a.example/mcp"))
        vm.connect(ServerProfile(name = "b", url = "https://b.example/mcp"))
        vm.connection.first { it.status !is ConnectionStatus.Connecting }

        assertEquals(2, created.size)
        assertEquals(1, created[0].closeCount)
        assertEquals(0, created[1].closeCount)
        assertTrue(vm.connection.value.status is ConnectionStatus.Error)
    }

    @Test
    fun `connect transport error surfaces ConnectionStatus_Error`() = runTest {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext()) { profile ->
            McpClient(profile, onExchange = {}, httpClient = HttpClient(MockEngine { _ ->
                throw IOException("kapcsolat megszakadt")
            }))
        }

        vm.connect(ServerProfile(name = "net-fail", url = "https://net-fail.example/mcp"))
        vm.connection.first { it.status !is ConnectionStatus.Connecting }

        val status = vm.connection.value.status
        assertTrue(status is ConnectionStatus.Error)
        assertTrue((status as ConnectionStatus.Error).message.contains("Hálózati hiba"))
        assertTrue(status.message.contains("kapcsolat megszakadt"))
    }

    @Test
    fun `callTool transport error sets error field`() = runTest {
        val vm = AppViewModel(ApplicationProvider.getApplicationContext()) { profile ->
            McpClient(profile, onExchange = {}, httpClient = connectSucceedingHttp { _ -> null })
        }

        vm.connect(ServerProfile(name = "s", url = "https://s.example/mcp"))
        vm.connection.first { it.status is ConnectionStatus.Connected }

        vm.callTool("echo", kotlinx.serialization.json.JsonObject(emptyMap()))
        vm.toolCall.first { !it.isLoading }

        val state = vm.toolCall.value
        assertTrue(state.error!!.contains("Hálózati hiba"))
        assertNull(state.response)

        vm.clearToolCallError()
        assertNull(vm.toolCall.value.error)
    }

    @Test
    fun `stale tool call result does not overwrite a newer call`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val vm = AppViewModel(ApplicationProvider.getApplicationContext()) { profile ->
            McpClient(
                profile,
                onExchange = {},
                httpClient = connectSucceedingHttp { callCount ->
                    if (callCount == 1) {
                        gate.await()
                        "\"first\""
                    } else {
                        "\"second\""
                    }
                },
            )
        }

        vm.connect(ServerProfile(name = "s", url = "https://s.example/mcp"))
        vm.connection.first { it.status is ConnectionStatus.Connected }

        vm.callTool("echo", kotlinx.serialization.json.JsonObject(emptyMap()))
        vm.callTool("echo", kotlinx.serialization.json.JsonObject(emptyMap()))
        vm.toolCall.first { !it.isLoading }

        // A második (gyorsabb) hívás eredménye megérkezett, a lassabb első még a gate mögött vár.
        assertTrue(vm.toolCall.value.response!!.result!!.toString().contains("second"))

        // Az első hívás elengedése: a callGeneration-őr miatt nem írhatja felül a második eredményét.
        gate.complete(Unit)
        assertTrue(vm.toolCall.value.response!!.result!!.toString().contains("second"))
    }

    @Test
    fun `stale connect does not overwrite a newer connect state`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val vm = AppViewModel(ApplicationProvider.getApplicationContext()) { profile ->
            McpClient(
                profile,
                onExchange = {},
                httpClient = HttpClient(MockEngine { request ->
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    if (body.contains("\"initialize\"")) {
                        if (profile.name == "slow") {
                            gate.await()
                            respond(
                                content = initJson,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                            )
                        } else {
                            throw IOException("fast elszáll")
                        }
                    } else {
                        respond(
                            content = toolsJson,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                        )
                    }
                }),
            )
        }

        vm.connect(ServerProfile(name = "slow", url = "https://slow.example/mcp"))
        vm.connect(ServerProfile(name = "fast", url = "https://fast.example/mcp"))
        vm.connection.first { it.status !is ConnectionStatus.Connecting }

        // A fast connect elszállt (transport hiba), a slow a gate mögött vár.
        assertTrue(vm.connection.value.status is ConnectionStatus.Error)

        // A slow connect elengedése: a kliens-identitás-őr miatt nem írhatja felül az állapotot.
        gate.complete(Unit)
        assertTrue(vm.connection.value.status is ConnectionStatus.Error)
        assertTrue((vm.connection.value.status as ConnectionStatus.Error).message.contains("fast elszáll"))
    }

    @Test
    fun `networkErrorMessage maps exceptions to friendly text`() {
        assertTrue(networkErrorMessage(IOException("x")).startsWith("Hálózati hiba"))
        assertTrue(networkErrorMessage(UnknownHostException("y")).contains("nem található"))
        assertTrue(networkErrorMessage(ConnectException("z")).startsWith("Nem sikerült kapcsolódni"))
        assertTrue(
            networkErrorMessage(io.ktor.client.network.sockets.ConnectTimeoutException("t"))
                .contains("időtúllépés"),
        )
        assertTrue(
            networkErrorMessage(io.ktor.client.network.sockets.SocketTimeoutException("t"))
                .contains("nem válaszolt időben"),
        )
        assertTrue(networkErrorMessage(IllegalStateException("q")).startsWith("Váratlan hiba"))
    }
}
