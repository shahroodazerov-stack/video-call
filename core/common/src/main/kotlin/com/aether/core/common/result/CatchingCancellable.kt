package com.aether.core.common.result

import kotlin.coroutines.cancellation.CancellationException

/**
 * [runCatching] for suspend work. A plain `runCatching` around a suspend call also captures the
 * [CancellationException] of a cancelled coroutine, so the caller keeps running (and logs a bogus failure) after it
 * was told to stop. This rethrows cancellation and captures everything else.
 */
@Suppress("TooGenericExceptionCaught")
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
