package com.nutomic.syncthingandroid.http.retrofit

import java.io.IOException
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException

/**
 * Executes [restCall] and falls back to [fallback] when the Syncthing REST API is unavailable.
 *
 * Error handling order:
 * 1. [CancellationException] — always rethrown to preserve structured concurrency.
 * 2. [HttpException] — first passed to [onHttpError]. If [onHttpError] returns a non-null [Result],
 *    that result is returned immediately without calling [shouldFallbackOnHttp] or [fallback]
 *    (for example, mapping HTTP 404 to `Result.success(null)`). If [onHttpError] returns `null`,
 *    [shouldFallbackOnHttp] decides whether to run [fallback] (`true`) or return
 *    `Result.failure(e)` (`false`).
 * 3. [IOException] — treated as an offline/connection error and routed to [fallback].
 * 4. Any other [Exception] — returned as `Result.failure(e)` without running [fallback].
 *
 * @param restCall Primary REST operation returning a [Result].
 * @param onHttpError Optional interceptor for specific HTTP statuses. Return a non-null [Result]
 *   to short-circuit and return it as-is, or `null` to defer to [shouldFallbackOnHttp].
 * @param shouldFallbackOnHttp Predicate evaluated for an unhandled [HttpException] to decide
 *   whether to invoke [fallback] (e.g., `500..599` for reads, `503` for writes).
 * @param fallback Offline/local fallback operation invoked only on [IOException] or when
 *   [shouldFallbackOnHttp] returns `true`.
 */
internal inline fun <T> runRestWithFallback(
    restCall: () -> Result<T>,
    onHttpError: (HttpException) -> Result<T>? = { null },
    shouldFallbackOnHttp: (HttpException) -> Boolean,
    canFallback: () -> Throwable? = { null },
    fallback: () -> Result<T>,
): Result<T> {
    try {
        return restCall()
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        onHttpError(e)?.let { return it }
        if (!shouldFallbackOnHttp(e)) return Result.failure(e)
    } catch (_: IOException) {
        // Expected when Syncthing core is offline; fall through to local fallback.
    } catch (e: Exception) {
        return Result.failure(e)
    }
    canFallback()?.let { return Result.failure(it) }
    return fallback()
}
