package com.ikeyai.keyboard.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One shared OkHttp client for the whole process (keyboard + settings screen).
 * Derive variants with [OkHttpClient.newBuilder] so connection pool and threads are shared.
 */
object Http {

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Short calls: text AI actions (20 s total). */
    val textClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
    }

    /** Next-word prediction: must be fast or not at all (4 s total). */
    val predictionClient: OkHttpClient by lazy {
        client.newBuilder().connectTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS).build()
    }

    /** Audio upload for transcription (60 s total). */
    val uploadClient: OkHttpClient by lazy {
        client.newBuilder().readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS).build()
    }

    /** Image downloads (stickers). */
    val mediaClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
    }

    const val USER_AGENT = "iKeyAI-Android"
}

/**
 * Cancellable await: cancelling the coroutine cancels the HTTP call, so debounced / abandoned
 * requests stop consuming the user's free quota. The caller must close the returned [Response].
 */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, value, _ -> value.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
}

/** Re-throws coroutine cancellation; use in generic catch blocks. */
fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}
