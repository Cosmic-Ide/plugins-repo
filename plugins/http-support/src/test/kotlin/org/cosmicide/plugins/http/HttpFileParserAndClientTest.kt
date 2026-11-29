package org.cosmicide.plugins.http

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.cosmicide.plugins.http.engine.HttpClientExecutor
import org.cosmicide.plugins.http.model.HttpAuthConfig
import org.cosmicide.plugins.http.model.HttpAuthType
import org.cosmicide.plugins.http.model.HttpBodyType
import org.cosmicide.plugins.http.model.HttpMethod
import org.cosmicide.plugins.http.parser.HttpFileParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpFileParserAndClientTest {

    @Test
    fun `parses file variables and multiple requests in http file`() {
        val sampleHttp = """
            @baseUrl = https://api.cosmicide.org
            @token = secret-jwt-123

            ### Get Current User
            GET {{baseUrl}}/v1/me
            Authorization: Bearer {{token}}
            Accept: application/json

            ### Create Project
            POST {{baseUrl}}/v1/projects HTTP/1.1
            Content-Type: application/json

            {
              "name": "Cosmic REST",
              "public": true
            }
        """.trimIndent()

        val doc = HttpFileParser.parse(sampleHttp)

        assertEquals(2, doc.fileVariables.size)
        assertEquals("https://api.cosmicide.org", doc.fileVariables["baseUrl"])
        assertEquals("secret-jwt-123", doc.fileVariables["token"])

        assertEquals(2, doc.requests.size)

        val getReq = doc.requests[0]
        assertEquals("Get Current User", getReq.name)
        assertEquals(HttpMethod.GET, getReq.method)
        assertEquals("{{baseUrl}}/v1/me", getReq.url)
        assertEquals(2, getReq.headers.size)

        val postReq = doc.requests[1]
        assertEquals("Create Project", postReq.name)
        assertEquals(HttpMethod.POST, postReq.method)
        assertEquals("{{baseUrl}}/v1/projects", postReq.url)
        assertEquals(HttpBodyType.JSON, postReq.bodyType)
        assertTrue(postReq.body.contains("\"name\": \"Cosmic REST\""))

        val foundAtLine =
            doc.requests.firstOrNull { (postReq.requestLine + 2) in it.headerStartLine..it.endLine }
        assertNotNull(foundAtLine)
        assertEquals("Create Project", foundAtLine?.name)
    }

    @Test
    fun `executes request via Ktor client with variable interpolation and formats JSON`() =
        runBlocking {
            val mockEngine = MockEngine { request ->
                assertEquals(
                    "https://api.cosmicide.org/v1/users?active=true",
                    request.url.toString()
                )
                assertEquals("Bearer my-token-99", request.headers[HttpHeaders.Authorization])

                respond(
                    content = """{"status":"ok","count":2,"items":["a","b"]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                        HttpHeaders.SetCookie to listOf("session=xyz; Path=/; HttpOnly")
                    )
                )
            }
            val mockClient = HttpClient(mockEngine)

            val doc = HttpFileParser.parse(
                """
            @host = https://api.cosmicide.org
            ### Fetch Active Users
            GET {{host}}/v1/users?active=true
            """.trimIndent()
            )
            val spec = doc.requests.first().copy(
                auth = HttpAuthConfig(type = HttpAuthType.BEARER, bearerToken = "{{token}}")
            )

            val result = HttpClientExecutor.execute(
                spec = spec,
                envVariables = mapOf("token" to "my-token-99"),
                fileVariables = doc.fileVariables,
                clientOverride = mockClient
            )

            assertEquals(200, result.statusCode)
            assertTrue(result.isSuccess)
            assertTrue(result.isJson)
            assertTrue(result.prettyBody.contains("  \"status\": \"ok\""))
            assertEquals(1, result.cookies.size)
            assertEquals("session", result.cookies.first().name)
            assertEquals("xyz", result.cookies.first().value)
        }
}
