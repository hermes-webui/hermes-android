package com.hermeswebui.android

import com.hermeswebui.android.background.ApprovalClient
import com.hermeswebui.android.data.HermesApiClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class HermesApiClientEndpointTest {
    @Test
    fun statusRequestsKeepTheConfiguredAppPath() {
        for (suffix in listOf("/webui", "/webui/", "/webapp", "", "/")) {
            val statusPath = "${suffix.trimEnd('/')}/api/status"
            Server(mapOf(statusPath to status)).use { server ->
                val base = server.origin + suffix
                val readiness = runBlocking { HermesApiClient.checkServerReadiness(base) }
                assertEquals(listOf(statusPath), server.requests.toList())
                assertTrue(readiness.isReady)
                assertTrue(readiness.diagnostics.orEmpty().contains("Probed: ${server.origin}$statusPath"))
                assertTrue(runBlocking { HermesApiClient.isServerReachable(base) })
                assertEquals(listOf(statusPath, statusPath), server.requests.toList())
            }
        }
    }

    @Test
    fun readinessFallsBackToTheAppLandingPageAfter401() {
        Server(mapOf(
            "/webui/api/status" to Reply(401, "application/json", """{"error":"Authentication required"}"""),
            "/webui/" to Reply(200, "text/html", "<title>Hermes WebUI</title>")
        )).use { server ->
            val result = runBlocking { HermesApiClient.checkServerReadiness("${server.origin}/webui") }
            assertEquals(listOf("/webui/api/status", "/webui/"), server.requests.toList())
            assertTrue(result.isReady)
            assertTrue(result.diagnostics.orEmpty().contains("HTTP: 401"))
        }
    }

    @Test
    fun sseProbesKeepThePrefixAndGatewayQuery() {
        val gateway = "/webapp/api/sessions/gateway/stream?probe=1"
        val reconnect = "/webapp/api/sessions/events"
        Server(mapOf(
            "/webapp/api/status" to Reply(200, "application/json", """{"sse_enabled":false}"""),
            gateway to Reply(404, "application/json", """{"enabled":false}"""),
            reconnect to Reply(200, "text/event-stream", ": ready\n\n")
        )).use { server ->
            val capability = runBlocking { HermesApiClient.detectSseCapability("${server.origin}/webapp/") }
            assertEquals(listOf("/webapp/api/status", gateway, reconnect), server.requests.toList())
            assertEquals(HermesApiClient.SseCapability.RECONNECT_STREAM_AVAILABLE, capability)
        }
    }

    @Test
    fun approvalRequestsKeepThePrefixAndEncodedSessionId() {
        val pending = "/webui/api/approval/pending?session_id=id%2Fpart%252F%2B"
        val respond = "/webui/api/approval/respond"
        Server(mapOf(
            pending to Reply(200, "application/json", """{"approval_id":"approval-1"}"""),
            respond to Reply(200, "application/json", """{"ok":true}""")
        )).use { server ->
            val base = "${server.origin}/webui"
            val sessionId = "id/part%2F+"
            val approval = ApprovalClient.fetchPendingApproval(base, sessionId, null)
            assertEquals(listOf(pending), server.requests.toList())
            assertEquals("approval-1", approval?.approvalId)
            assertTrue(ApprovalClient.submitApprovalResponse(base, sessionId, "approval-1", "once", null))
            assertEquals(listOf(pending, respond), server.requests.toList())
        }
    }

    private data class Reply(val code: Int, val type: String, val body: String)

    private class Server(replies: Map<String, Reply>) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    val target = it.requestURI.toString()
                    requests.add(target)
                    it.requestBody.readBytes()
                    val reply = replies[target] ?: Reply(404, "text/plain", "Not found")
                    val body = reply.body.toByteArray(Charsets.UTF_8)
                    it.responseHeaders.set("Content-Type", reply.type)
                    it.sendResponseHeaders(reply.code, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private companion object {
        val status = Reply(200, "application/json", """{"version":"test","initialized":true}""")
    }
}
