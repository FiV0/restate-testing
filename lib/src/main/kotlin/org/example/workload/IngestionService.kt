package org.example.workload

import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Name
import dev.restate.sdk.annotation.Service
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.runBlock
import dev.restate.sdk.kotlin.sleep
import dev.restate.sdk.kotlin.toService
import dev.restate.sdk.kotlin.virtualObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.Serializable

@Serializable
data class IngestRequest(
  val key: String,
  val value: Int,
  val setKey: String = "default-set",
  /**
   * Failure injection mode:
   * - "none": normal ingestion
   * - "terminal": fails immediately with 400 TerminalException
   * - "transient": fails the first 2 attempts with a retryable exception, then succeeds
   * - "retry-forever": always throws a retryable exception (keeps invocation backing-off)
   */
  val failMode: String = "none",
  val delayMs: Long = 0L,
)

@Serializable
data class IngestResult(
  val key: String,
  val value: Int,
  val setSize: Int,
  val attempts: Int,
)

@Serializable
data class TimedIngestRequest(
  val key: String,
  val value: Int,
  val setKey: String = "timeout-set",
  val downstreamDelayMs: Long = 5000L,
  val timeoutMs: Long = 500L,
)

@Serializable
data class SlowIngestRequest(
  val key: String,
  val value: Int,
  val setKey: String = "slow-set",
  /** Non-durable delay inside handler to trigger Restate inactivity/abort timeout. */
  val stallMs: Long = 5000L,
  /** If > 0, stalls only for the first N attempts and succeeds on attempt N+1. If 0, always stalls. */
  val stallFirstAttempts: Int = 0,
)

/**
 * Basic stateless Restate service that ingests records, injects configurable terminal or
 * transient failures, optionally sleeps (creating timers), and fans out to Register and Set.
 */
@Service
@Name("Ingestion")
class IngestionService {
  companion object {
    private val attemptCounters = ConcurrentHashMap<String, AtomicInteger>()
  }

  @Handler
  suspend fun ingest(request: IngestRequest): IngestResult {
    var attempts = 1
    when (request.failMode) {
      "terminal" -> {
        throw TerminalException(
          400,
          "Terminal ingestion failure for key=${request.key}, value=${request.value}",
        )
      }
      "transient" -> {
        val attemptKey = "${request.key}:${request.value}:transient"
        attempts = attemptCounters.computeIfAbsent(attemptKey) { AtomicInteger(0) }.incrementAndGet()
        if (attempts <= 2) {
          throw IllegalStateException(
            "Transient ingestion error (attempt $attempts) for key=${request.key}",
          )
        }
        attemptCounters.remove(attemptKey)
      }
      "retry-forever" -> {
        throw IllegalStateException(
          "Downstream permanently unavailable for key=${request.key}",
        )
      }
    }

    val normalizedValue = runBlock("normalize") {
      if (request.value < 0) {
        throw TerminalException(400, "Negative value not allowed: ${request.value}")
      }
      request.value
    }

    if (request.delayMs > 0L) {
      sleep(request.delayMs.milliseconds)
    }

    val stored = virtualObject<Register>(request.key).set(normalizedValue)
    val setSize = virtualObject<SetObject>(request.setKey).add(normalizedValue)

    return IngestResult(
      key = request.key,
      value = stored,
      setSize = setSize,
      attempts = attempts,
    )
  }

  @Handler
  suspend fun batchIngest(items: List<IngestRequest>): Int {
    for (item in items) {
      toService<IngestionService>().request { ingest(item) }.send()
    }
    return items.size
  }

  /**
   * Calls `ingest` with a durable call timeout (throws 408 TimeoutException when exceeded).
   */
  @Handler
  suspend fun ingestWithTimeout(request: TimedIngestRequest): IngestResult {
    val downstream = IngestRequest(
      key = request.key,
      value = request.value,
      setKey = request.setKey,
      delayMs = request.downstreamDelayMs,
    )
    return toService<IngestionService>()
      .request { ingest(downstream) }
      .call()
      .await(request.timeoutMs.milliseconds)
  }

  /**
   * Handler configured with short Restate inactivity/abort timeouts (2s) and maxAttempts=3 (PAUSE).
   * Uses non-durable `delay(...)` to stall the handler and exercise Restate's server-side timeouts.
   */
  @Handler
  suspend fun slowIngest(request: SlowIngestRequest): IngestResult {
    var attempts = 1
    val shouldStall = if (request.stallFirstAttempts == 0) {
      true
    } else {
      val attemptKey = "slow:${request.key}:${request.value}:${request.stallFirstAttempts}"
      attempts = attemptCounters.computeIfAbsent(attemptKey) { AtomicInteger(0) }.incrementAndGet()
      if (attempts <= request.stallFirstAttempts) {
        true
      } else {
        attemptCounters.remove(attemptKey)
        false
      }
    }

    if (shouldStall) {
      suspendCoroutine<Unit> { cont ->
        CompletableFuture.delayedExecutor(request.stallMs, TimeUnit.MILLISECONDS).execute {
          cont.resume(Unit)
        }
      }
    }

    val stored = virtualObject<Register>(request.key).set(request.value)
    val setSize = virtualObject<SetObject>(request.setKey).add(request.value)
    return IngestResult(
      key = request.key,
      value = stored,
      setSize = setSize,
      attempts = attempts,
    )
  }
}
