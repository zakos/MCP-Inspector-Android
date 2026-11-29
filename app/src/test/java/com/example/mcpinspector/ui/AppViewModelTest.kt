package com.example.mcpinspector.ui

import androidx.test.core.app.ApplicationProvider
import com.example.mcpinspector.data.ServerProfile
import com.example.mcpinspector.mcp.McpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
            headers = headersOf(HttpHeaders.ContentType to "application/json"),
        )
    })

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
}
