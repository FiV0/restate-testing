package org.example.workload

import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Name
import dev.restate.sdk.annotation.Service
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.runBlock
import dev.restate.sdk.kotlin.sleep
import dev.restate.sdk.kotlin.toService
import dev.restate.sdk.kotlin.virtualObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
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
    val attemptKey = "${request.key}:${request.value}:${request.failMode}"
    val attempts = attemptCounters.computeIfAbsent(attemptKey) { AtomicInteger(0) }.incrementAndGet()

    when (request.failMode) {
      "terminal" -> {
        throw TerminalException(
          400,
          "Terminal ingestion failure for key=${request.key}, value=${request.value}",
        )
      }
      "transient" -> {
        if (attempts <= 2) {
          throw IllegalStateException(
            "Transient ingestion error (attempt $attempts) for key=${request.key}",
          )
        }
      }
      "retry-forever" -> {
        throw IllegalStateException(
          "Downstream permanently unavailable (attempt $attempts) for key=${request.key}",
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
}
