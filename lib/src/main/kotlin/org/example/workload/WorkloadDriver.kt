package org.example.workload

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val json = Json { encodeDefaults = true }

private class RestateHttpCaller(
  private val ingressUrls: List<String>,
  private val adminUrl: String,
) {
  private val client = HttpClient.newBuilder()
    .executor(Executors.newVirtualThreadPerTaskExecutor())
    .connectTimeout(Duration.ofSeconds(5))
    .build()
  private val nextIdx = AtomicInteger(0)

  private fun nextIngress(): String {
    val i = Math.floorMod(nextIdx.getAndIncrement(), ingressUrls.size)
    return ingressUrls[i].trimEnd('/')
  }

  fun registerDeployment(endpointUri: String) {
    val body = """{"uri":"$endpointUri","force":true}"""
    val req = HttpRequest.newBuilder()
      .uri(URI.create("${adminUrl.trimEnd('/')}/deployments"))
      .header("Content-Type", "application/json")
      .timeout(Duration.ofSeconds(15))
      .POST(HttpRequest.BodyPublishers.ofString(body))
      .build()
    val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
    if (resp.statusCode() !in 200..299) {
      error("Failed to register deployment ($endpointUri): HTTP ${resp.statusCode()} ${resp.body()}")
    }
    println("Registered deployment $endpointUri (HTTP ${resp.statusCode()})")
  }

  fun post(path: String, body: String): Int {
    val url = "${nextIngress()}$path"
    val req = HttpRequest.newBuilder()
      .uri(URI.create(url))
      .header("Content-Type", "application/json")
      .timeout(Duration.ofSeconds(20))
      .POST(HttpRequest.BodyPublishers.ofString(body))
      .build()
    return try {
      client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()
    } catch (_: HttpTimeoutException) {
      -408
    } catch (_: IOException) {
      -599
    }
  }

  fun get(path: String): Int {
    val url = "${nextIngress()}$path"
    val req = HttpRequest.newBuilder()
      .uri(URI.create(url))
      .timeout(Duration.ofSeconds(20))
      .GET()
      .build()
    return try {
      client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()
    } catch (_: HttpTimeoutException) {
      -408
    } catch (_: IOException) {
      -599
    }
  }
}

private data class WorkloadStats(
  var succeeded: Int = 0,
  var expectedFailures: Int = 0,
  var asyncSubmitted: Int = 0,
  var clientTimeouts: Int = 0,
  var unexpectedErrors: Int = 0,
) {
  val total: Int
    get() = succeeded + expectedFailures + asyncSubmitted + clientTimeouts + unexpectedErrors

  fun record(statusCode: Int, isAsync: Boolean = false) {
    when {
      statusCode == -408 -> clientTimeouts++
      isAsync && statusCode in 200..299 -> asyncSubmitted++
      statusCode in 200..299 -> succeeded++
      statusCode in listOf(400, 408, 409, 412, 422) -> expectedFailures++
      else -> unexpectedErrors++
    }
  }

  operator fun plusAssign(other: WorkloadStats) {
    succeeded += other.succeeded
    expectedFailures += other.expectedFailures
    asyncSubmitted += other.asyncSubmitted
    clientTimeouts += other.clientTimeouts
    unexpectedErrors += other.unexpectedErrors
  }
}

internal fun parseWorkloadFactor(raw: String?): Double {
  if (raw.isNullOrBlank()) return 1.0
  val parsed = raw.trim().toDoubleOrNull()
  require(parsed != null && parsed.isFinite() && parsed > 0.0) {
    "WORKLOAD_FACTOR must be a positive number, got '$raw'"
  }
  return parsed
}

internal fun scaleCount(base: Int, factor: Double): Int =
  (base * factor).roundToInt().coerceAtLeast(1)

internal data class WorkloadCounts(
  val registerOps: Int,
  val setAdds: Int,
  val setKeys: Int,
  val greeterOps: Int,
  val ingestionOps: Int,
  val batchCount: Int,
  val timeoutOps: Int,
  val approvedWorkflows: Int,
  val rejectedWorkflows: Int,
  val pendingWorkflows: Int,
  val timeoutWorkflows: Int,
  val autoWorkflows: Int,
) {
  companion object {
    fun forFactor(factor: Double): WorkloadCounts {
      require(factor.isFinite() && factor > 0.0) {
        "WORKLOAD_FACTOR must be a positive number, got $factor"
      }
      return WorkloadCounts(
        registerOps = scaleCount(20, factor),
        setAdds = scaleCount(30, factor),
        setKeys = scaleCount(6, factor),
        greeterOps = scaleCount(6, factor),
        ingestionOps = scaleCount(12, factor),
        batchCount = scaleCount(1, factor),
        timeoutOps = scaleCount(1, factor),
        approvedWorkflows = scaleCount(4, factor),
        rejectedWorkflows = scaleCount(3, factor),
        pendingWorkflows = scaleCount(4, factor),
        timeoutWorkflows = scaleCount(2, factor),
        autoWorkflows = scaleCount(1, factor),
      )
    }
  }
}

fun main() {
  val ingressUrls = (System.getenv("INGRESS_URLS")
    ?: "http://localhost:8080,http://localhost:8081,http://localhost:8082")
    .split(",")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
  val adminUrl = System.getenv("ADMIN_URL") ?: "http://localhost:9070"
  val serviceEndpoint = System.getenv("SERVICE_ENDPOINT") ?: "http://host.docker.internal:9080"
  val rounds = System.getenv("WORKLOAD_ROUNDS")?.toIntOrNull() ?: 1
  val continuous = System.getenv("WORKLOAD_CONTINUOUS")?.toBoolean() ?: false
  val concurrency = (System.getenv("WORKLOAD_CONCURRENCY")?.toIntOrNull() ?: 100).coerceAtLeast(1)
  val workloadFactor = parseWorkloadFactor(System.getenv("WORKLOAD_FACTOR"))
  val counts = WorkloadCounts.forFactor(workloadFactor)
  val intervalMs = (System.getenv("WORKLOAD_INTERVAL_MS")?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
  val runId = System.getenv("RUN_ID") ?: (System.currentTimeMillis() / 1000L).toString()

  val caller = RestateHttpCaller(ingressUrls, adminUrl)
  caller.registerDeployment(serviceEndpoint)
  println(
    "Starting workload driver: concurrency=$concurrency, factor=$workloadFactor, " +
      "intervalMs=$intervalMs, continuous=$continuous",
  )

  Executors.newVirtualThreadPerTaskExecutor().use { executor ->
    var round = 1
    while (continuous || round <= rounds) {
      val startNanos = System.nanoTime()
      val currentRound = round
      val futures = (0 until concurrency).map { workerId ->
        executor.submit(
          Callable {
            val workerRng = Random(runId.hashCode() * 31 + currentRound * 17 + workerId)
            runWorkerRound(caller, workerRng, workerId, "$runId-r$currentRound-w$workerId", counts)
          },
        )
      }

      val roundStats = WorkloadStats()
      for (f in futures) {
        roundStats += f.get()
      }
      val elapsedSec = ((System.nanoTime() - startNanos) / 1_000_000_000.0).coerceAtLeast(0.001)
      val rate = roundStats.total / elapsedSec

      println(
        "Round $round finished in %.2fs (%.1f req/s across %d workers): ".format(
          elapsedSec,
          rate,
          concurrency,
        ) +
          "succeeded=${roundStats.succeeded}, " +
          "expectedFailures=${roundStats.expectedFailures}, " +
          "asyncSubmitted=${roundStats.asyncSubmitted}, " +
          "clientTimeouts=${roundStats.clientTimeouts}, " +
          "unexpectedErrors=${roundStats.unexpectedErrors}",
      )
      round++
      if ((continuous || round <= rounds) && intervalMs > 0L) {
        Thread.sleep(intervalMs)
      }
    }
  }
}

private fun runWorkerRound(
  caller: RestateHttpCaller,
  rng: Random,
  workerId: Int,
  prefix: String,
  counts: WorkloadCounts,
): WorkloadStats {
  val stats = WorkloadStats()
  val emitBackgroundNoise = (workerId % 10 == 0)

  // 1. Jepsen-inspired Register workload: set, get, and CAS (with intentional 412 conflicts).
  // Partition most keys by worker for high parallelism and share a few hot keys for lock contention.
  for (i in 0 until counts.registerOps) {
    val key = if (i < 2) "reg-shared-${workerId % 8}-$i" else "reg-w$workerId-$i"
    val initial = rng.nextInt(0, 5)
    stats.record(caller.post("/Register/$key/set", initial.toString()))
    stats.record(caller.get("/Register/$key/get"))

    // One CAS likely to match and one likely to mismatch (412 Precondition failed)
    val matchCas = CasRequest(expected = initial, newValue = (initial + 1) % 5)
    stats.record(caller.post("/Register/$key/cas", json.encodeToString(matchCas)))

    val conflictCas = CasRequest(expected = (initial + 3) % 5, newValue = rng.nextInt(0, 5))
    stats.record(caller.post("/Register/$key/cas", json.encodeToString(conflictCas)))
  }

  // 2. Jepsen-inspired Set workload: grow-only sets distributed across multiple keys
  for (i in 0 until counts.setAdds) {
    val setKey = "jepsen-set-w$workerId-${i % counts.setKeys}"
    stats.record(caller.post("/Set/$setKey/add", i.toString()))
  }
  for (s in 0 until counts.setKeys) {
    stats.record(caller.get("/Set/jepsen-set-w$workerId-$s/get"))
  }

  // 3. Existing Greeter virtual object
  val greeterNames = listOf("Alice", "Bob", "Charlie", "Dana", "Eve", "Frank")
  for (i in 0 until counts.greeterOps) {
    val person = greeterNames[i % greeterNames.size]
    val key = if (i < greeterNames.size) "$person-w$workerId" else "$person-w$workerId-${i / greeterNames.size}"
    stats.record(caller.post("/Greeter/$key/greet", """"Restate-$prefix""""))
  }

  // 4. Basic Service (Ingestion): normal, terminal failures, transient retries, and async fan-out.
  // Use async /send for transient & delayed items so worker threads keep high throughput.
  for (i in 0 until counts.ingestionOps) {
    val failMode = when {
      i % 4 == 1 -> "terminal" // fails with 400 TerminalException
      i % 4 == 2 -> "transient" // fails twice, retries, then succeeds
      else -> "none"
    }
    val delayMs = if (i % 4 == 3) 250L else 0L
    val req = IngestRequest(
      key = "ing-$prefix-$i",
      value = i * 10,
      setKey = "ingest-set-w$workerId-${i % 3}",
      failMode = failMode,
      delayMs = delayMs,
    )
    if (failMode == "transient" || delayMs > 0L) {
      stats.record(caller.post("/Ingestion/ingest/send", json.encodeToString(req)), isAsync = true)
    } else {
      stats.record(caller.post("/Ingestion/ingest", json.encodeToString(req)))
    }
  }

  // Async batch fan-out: high-volume normal/terminal/flaky items on every worker;
  // long-sleeping timers and infinite-retry items throttled to 1/10th of workers to avoid retry storms.
  for (b in 0 until counts.batchCount) {
    val batchSuffix = if (b == 0) "" else "-b$b"
    val batch = buildList {
      add(IngestRequest(key = "batch-ok-$prefix$batchSuffix-1", value = 101, setKey = "batch-set-w$workerId-0"))
      add(IngestRequest(key = "batch-ok-$prefix$batchSuffix-2", value = 102, setKey = "batch-set-w$workerId-1"))
      add(IngestRequest(key = "batch-term-$prefix$batchSuffix-1", value = 103, setKey = "batch-set-w$workerId-0", failMode = "terminal"))
      add(IngestRequest(key = "batch-flaky-$prefix$batchSuffix-1", value = 104, setKey = "batch-set-w$workerId-2", failMode = "transient"))
      if (emitBackgroundNoise) {
        add(IngestRequest(key = "batch-sleep-$prefix$batchSuffix-1", value = 105, setKey = "batch-set-w$workerId-1", delayMs = 300_000L))
        add(IngestRequest(key = "batch-sleep-$prefix$batchSuffix-2", value = 106, setKey = "batch-set-w$workerId-2", delayMs = 300_000L))
        add(IngestRequest(key = "batch-retry-$prefix$batchSuffix-1", value = 107, setKey = "batch-set-w$workerId-0", failMode = "retry-forever"))
        add(IngestRequest(key = "batch-retry-$prefix$batchSuffix-2", value = 108, setKey = "batch-set-w$workerId-1", failMode = "retry-forever"))
      }
    }
    stats.record(caller.post("/Ingestion/batchIngest", json.encodeToString(batch)))
  }

  // 4b. Timeout scenarios on Ingestion service:
  for (i in 0 until counts.timeoutOps) {
    val suffix = if (i == 0) "" else "-$i"
    // - Durable call timeout (409 TimeoutException after 500ms waiting on a 5s downstream sleep)
    stats.record(
      caller.post(
        "/Ingestion/ingestWithTimeout/send",
        json.encodeToString(
          TimedIngestRequest(
            key = "timed-call-$prefix$suffix",
            value = 700 + i,
            setKey = "timeout-set-w$workerId",
            downstreamDelayMs = 5_000L,
            timeoutMs = 500L,
          ),
        ),
      ),
      isAsync = true,
    )
    if (emitBackgroundNoise) {
      // - Restate inactivity/abort timeout (2s) that recovers on retry
      stats.record(
        caller.post(
          "/Ingestion/slowIngest/send",
          json.encodeToString(
            SlowIngestRequest(
              key = "slow-recover-$prefix$suffix",
              value = 701 + i,
              setKey = "slow-set-w$workerId",
              stallMs = 5_000L,
              stallFirstAttempts = 1,
            ),
          ),
        ),
        isAsync = true,
      )
      // - Restate inactivity/abort timeout (2s) that exhausts maxAttempts=3 and pauses
      stats.record(
        caller.post(
          "/Ingestion/slowIngest/send",
          json.encodeToString(
            SlowIngestRequest(
              key = "slow-pause-$prefix$suffix",
              value = 702 + i,
              setKey = "slow-set-w$workerId",
              stallMs = 5_000L,
              stallFirstAttempts = 0,
            ),
          ),
        ),
        isAsync = true,
      )
    }
  }

  // 5. Workflows (IngestWorkflow): approved, rejected, pending (unresolved promise),
  // promise timeout (409), transient-retry, terminal validation failure, and downstream CAS failure
  // 5a. Approved workflows (resolved promises)
  for (i in 0 until counts.approvedWorkflows) {
    val wfId = "wf-$prefix-approved-$i"
    val req = WorkflowRequest(
      registerKey = "wf-reg-w$workerId-$i",
      newValue = 200 + i,
      setKey = "wf-set-w$workerId-${i % 2}",
      waitForApproval = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)),
      isAsync = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/approve", """"approved-by-driver""""),
    )
  }

  // 5b. Rejected workflows (rejected promises -> failed workflow)
  for (i in 0 until counts.rejectedWorkflows) {
    val wfId = "wf-$prefix-rejected-$i"
    val req = WorkflowRequest(
      registerKey = "wf-reg-rej-w$workerId-$i",
      newValue = 300 + i,
      setKey = "wf-set-rej-w$workerId",
      waitForApproval = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)),
      isAsync = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/reject", """"policy-violation-$i""""),
    )
  }

  // 5c. Pending workflows (left suspended awaiting promise -> visible in sys_promise & suspended)
  if (emitBackgroundNoise) {
    for (i in 0 until counts.pendingWorkflows) {
      val wfId = "wf-$prefix-pending-$i"
      val req = WorkflowRequest(
        registerKey = "wf-reg-pending-w$workerId-$i",
        newValue = 400 + i,
        setKey = "wf-set-pending-w$workerId",
        waitForApproval = true,
      )
      stats.record(
        caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)),
        isAsync = true,
      )
    }
  }

  // 5d. Promise-timeout workflows (durable 1.5s timeout -> 409 TimeoutException)
  for (i in 0 until counts.timeoutWorkflows) {
    val wfId = "wf-$prefix-timeout-$i"
    val req = WorkflowRequest(
      registerKey = "wf-reg-timeout-w$workerId-$i",
      newValue = 450 + i,
      setKey = "wf-set-timeout-w$workerId",
      waitForApproval = true,
      approvalTimeoutMs = 1_500L,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)),
      isAsync = true,
    )
  }

  // 5e. Auto-approved workflows: transient retry, terminal validation failure, CAS mismatch
  for (i in 0 until counts.autoWorkflows) {
    val suffix = if (i == 0) "" else "-$i"
    stats.record(
      caller.post(
        "/IngestWorkflow/wf-$prefix-transient$suffix/run/send",
        json.encodeToString(
          WorkflowRequest(
            registerKey = "wf-reg-transient-w$workerId$suffix",
            newValue = 501 + i,
            setKey = "wf-set-w$workerId-0",
            waitForApproval = false,
            failMode = "transient",
          ),
        ),
      ),
      isAsync = true,
    )
    val syncWorkflows = listOf(
      "wf-$prefix-terminal$suffix" to WorkflowRequest(
        registerKey = "wf-reg-terminal-w$workerId$suffix",
        newValue = 502 + i,
        setKey = "wf-set-w$workerId-0",
        waitForApproval = false,
        failMode = "terminal",
      ),
      "wf-$prefix-cas-fail$suffix" to WorkflowRequest(
        registerKey = "reg-w$workerId-4",
        expected = 9999, // guaranteed CAS mismatch -> 412 from Register
        newValue = 503 + i,
        setKey = "wf-set-w$workerId-0",
        waitForApproval = false,
      ),
    )
    for ((wfId, req) in syncWorkflows) {
      stats.record(
        caller.post("/IngestWorkflow/$wfId/run", json.encodeToString(req)),
      )
    }
  }

  return stats
}
