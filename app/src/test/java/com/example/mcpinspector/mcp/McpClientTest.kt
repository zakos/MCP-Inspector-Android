package com.example.mcpinspector.mcp

import com.example.mcpinspector.data.ServerProfile
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.HttpRequestData
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests [McpClient]'s response handling against a scripted [MockEngine] HTTP layer
 * (no real network involved).
 *
 * Depends on the small refactor that makes the HttpClient injectable: the [McpClient]
 * constructor now takes an optional `httpClient` parameter and falls back to `HttpClient(CIO)`.
 */
class McpClientTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun requestBody(request: HttpRequestData): String =
        (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun requestIdOf(request: HttpRequestData): String =
        json.parseToJsonElement(requestBody(request)).jsonObject["id"]!!.toString()

    @Test
    fun `sse response selects the event matching the request id and propagates the session id`() = runBlocking {
        val requests = mutableListOf<HttpRequestData>()
        val engine = MockEngine { request ->
            requests += request
            val body = requestBody(request)
            val id = requestIdOf(request)
            if (body.contains("\"initialize\"")) {
                // The matching event comes FIRST, a bogus event for a different id LAST: a naive
                // "always take the last payload" parser would pick the wrong one here.
                respond(
                    content = buildString {
                        append("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"serverInfo\":{\"name\":\"fake-server\",\"version\":\"1.0\"}}}\n\n")
                        append("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":999999,\"result\":{\"bogus\":true}}\n\n")
                    },
                    status = HttpStatusCode.OK,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("text/event-stream"),
                        "Mcp-Session-Id" to listOf("sess-123"),
                    ),
                )
            } else {
                respond(
                    content = """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"echo","description":"echoes"}]}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
                )
            }
        }

        val client = McpClient(
            profile = ServerProfile(name = "test", url = "https://fake.example/mcp"),
            httpClient = HttpClient(engine),
        )
        try {
            val initResponse = client.initialize()

            // id matching: the event for OUR request id was picked, not the trailing bogus one
            assertNull(initResponse.error)
            assertEquals(json.parseToJsonElement(requestBody(requests[0])).jsonObject["id"], initResponse.id)
            assertEquals("fake-server", client.serverInfo?.get("name")?.jsonPrimitive?.content)

            val outcome = client.listTools()
            assertTrue(outcome is ToolsListOutcome.Success)
            assertEquals("echo", (outcome as ToolsListOutcome.Success).tools.single().name)

            // session id propagation: the second request carries the session id from the first response
            assertEquals("sess-123", requests[1].headers["Mcp-Session-Id"])
            assertEquals(2, requests.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun `http error with a json-rpc error body is surfaced as a jsonrpc error`() = runBlocking {
        var callCount = 0
        val engine = MockEngine { request ->
            callCount++
            val id = requestIdOf(request)
            respond(
                content = """{"jsonrpc":"2.0","id":$id,"error":{"code":404,"message":"not found"}}""",
                status = HttpStatusCode.NotFound,
                headers = headersOf(HttpHeaders.ContentType to listOf("application/json")),
            )
        }

        val client = McpClient(
            profile = ServerProfile(name = "test", url = "https://fake.example/mcp"),
            httpClient = HttpClient(engine),
        )
        try {
            val response = client.initialize()

            assertEquals(404, response.error?.code)
            assertEquals("not found", response.error?.message)
            // a failed initialize must not trigger the notifications/initialized follow-up
            assertEquals(1, callCount)
        } finally {
            client.close()
        }
    }
}
