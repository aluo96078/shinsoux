package dev.shinsou.kmp.network.okhttp

import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink
import java.net.Proxy

/**
 * A request body that OkHttp may send **once**: `isOneShot()` is true, so neither the retry-and-follow-up logic (a `503` with `Retry-After: 0`, a `307`,
 * a connection that failed) nor anything else can send the same body a second time. One send of the refresh state machine is one POST on the wire.
 */
internal class OneShotRequestBody(private val delegate: RequestBody) : RequestBody() {
    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)

    override fun isOneShot(): Boolean = true
}

/** Wraps the body of every request in a [OneShotRequestBody]; an application interceptor, so it sits above the retry and follow-up logic. */
internal val oneShotBodies = Interceptor { chain ->
    val request = chain.request()
    val body = request.body
    chain.proceed(if (body == null) request else request.newBuilder().method(request.method, OneShotRequestBody(body)).build())
}

/** The OkHttp settings of the refresh transport: no retry on a failed connection, no redirects, bodies that are sent once, no ambient proxy. */
public fun configureRefreshOkHttp(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .followSslRedirects(false)
    .addInterceptor(oneShotBodies)
    .proxy(Proxy.NO_PROXY)
