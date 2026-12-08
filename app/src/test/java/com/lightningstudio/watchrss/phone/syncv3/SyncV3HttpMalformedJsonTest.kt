package com.lightningstudio.watchrss.phone.syncv3

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncV3HttpMalformedJsonTest {

    private fun httpReturning(body: String, contentType: String = "application/json"): SyncV3Http =
        SyncV3Http(
            baseUrl = "https://sync.example.com",
            device = "phone-test-device"
        ) { builder ->
            Response.Builder()
                .request(builder.build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(contentType.toMediaType()))
                .build()
        }

    @Test
    fun malformed200HtmlBodyConvertsToTypedSyncV3Error() = runBlocking {
        val http = httpReturning("<html><body>Captive Portal</body></html>", "text/html")
        try {
            http.status()
            fail("Expected SyncV3Error for malformed 200 JSON body")
        } catch (error: SyncV3Error) {
            assertEquals("client_response_invalid", error.code)
            assertTrue(error.cause is org.json.JSONException)
        }
    }

    @Test
    fun empty200BodyConvertsToTypedSyncV3Error() = runBlocking {
        val http = httpReturning("")
        try {
            http.status()
            fail("Expected SyncV3Error for empty 200 JSON body")
        } catch (error: SyncV3Error) {
            assertEquals("client_response_invalid", error.code)
        }
    }

    @Test
    fun truncated200JsonBodyConvertsToTypedSyncV3Error() = runBlocking {
        val http = httpReturning("{\"libraryId\":\"lib-1\"")
        try {
            http.status()
            fail("Expected SyncV3Error for truncated 200 JSON body")
        } catch (error: SyncV3Error) {
            assertEquals("client_response_invalid", error.code)
            assertTrue(error.cause is org.json.JSONException)
        }
    }
}
