package com.kevintcoughlin.smodr.network

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

private class FakeApiService(
    var nextResponse: Response<String>,
) : ApiService {
    override suspend fun getEpisode(id: String): Response<String> = nextResponse
}

class NetworkRepositoryTest {

    @Test
    fun `fetchEpisode returns Success on 200`() = runTest {
        val repo = NetworkRepository(FakeApiService(Response.success("ok")))
        val result = repo.fetchEpisode("123")
        assertTrue(result is NetworkResult.Success)
        result as NetworkResult.Success
        assertEquals("ok", result.data)
        assertEquals(200, result.code)
    }

    @Test
    fun `fetchEpisode returns HttpError on 404`() = runTest {
        val body = "not found".toResponseBody("text/plain".toMediaType())
        val repo = NetworkRepository(FakeApiService(Response.error(404, body)))
        val result = repo.fetchEpisode("404")
        assertTrue(result is NetworkResult.HttpError)
        result as NetworkResult.HttpError
        assertEquals(404, result.code)
        assertEquals("not found", result.body)
    }

    @Test
    fun `fetchEpisode returns SerializationError when body null`() = runTest {
        val response = Response.success<String>(null)
        val repo = NetworkRepository(FakeApiService(response))
        val result = repo.fetchEpisode("null")
        assertTrue(result is NetworkResult.SerializationError)
    }

    @Test
    fun `ACCEPT_HEADER includes RSS and XML media types`() {
        val header = RetrofitClient.ACCEPT_HEADER
        assertTrue("ACCEPT_HEADER must include application/rss+xml", header.contains("application/rss+xml"))
        assertTrue("ACCEPT_HEADER must include application/xml", header.contains("application/xml"))
        assertTrue("ACCEPT_HEADER must include text/xml", header.contains("text/xml"))
    }
}



class NetworkRepositoryFailureTest {

    private class ThrowingApiService(private val error: () -> Nothing) : ApiService {
        override suspend fun getEpisode(id: String): Response<String> = error()
    }

    @Test
    fun `an I-O failure is a NetworkError, not a crash`() = runTest {
        val failure = java.io.IOException("connection reset")
        val result = NetworkRepository(ThrowingApiService { throw failure }).fetchEpisode("1")
        assertTrue(result is NetworkResult.NetworkError)
        assertEquals(failure, (result as NetworkResult.NetworkError).throwable)
    }

    @Test
    fun `an HTTP error with an empty body keeps the code`() = runTest {
        val body = "".toResponseBody("text/plain".toMediaType())
        val result = NetworkRepository(FakeApiService(Response.error(503, body))).fetchEpisode("1")
        assertEquals(NetworkResult.HttpError(503, "Response.error()", ""), result)
    }

    @Test
    fun `cancelling the caller cancels the request instead of returning an error`() = runTest {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val api = object : ApiService {
            override suspend fun getEpisode(id: String): Response<String> {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        var outcome: NetworkResult<String>? = null
        val job = launch { outcome = NetworkRepository(api).fetchEpisode("1") }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(null, outcome)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `a CancellationException from the API call propagates instead of becoming NetworkError`() = runTest {
        NetworkRepository(ThrowingApiService { throw kotlinx.coroutines.CancellationException("cancelled") })
            .fetchEpisode("1")
    }
}
