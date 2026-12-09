package org.example.workload

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val json = Json { encodeDefaults = true }

private class RestateHttpCaller(
  private val ingressUrls: List<String>,
  private val adminUrl: String,
) {
  private val client = HttpClient.newBuilder()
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

  fun post(path: String, body: String): HttpResponse<String> {
    val url = "${nextIngress()}$path"
    val req = HttpRequest.newBuilder()
      .uri(URI.create(url))
      .header("Content-Type", "application/json")
      .timeout(Duration.ofSeconds(20))
      .POST(HttpRequest.BodyPublishers.ofString(body))
      .build()
    return client.send(req, HttpResponse.BodyHandlers.ofString())
  }

  fun get(path: String): HttpResponse<String> {
    val url = "${nextIngress()}$path"
    val req = HttpRequest.newBuilder()
      .uri(URI.create(url))
      .timeout(Duration.ofSeconds(20))
      .GET()
      .build()
    return client.send(req, HttpResponse.BodyHandlers.ofString())
  }
}

private data class WorkloadStats(
  var succeeded: Int = 0,
  var expectedFailures: Int = 0,
  var asyncSubmitted: Int = 0,
  var unexpectedErrors: Int = 0,
) {
  fun record(statusCode: Int, isAsync: Boolean = false) {
    when {
      isAsync && statusCode in 200..299 -> asyncSubmitted++
      statusCode in 200..299 -> succeeded++
      statusCode in listOf(400, 412, 422) -> expectedFailures++
      else -> unexpectedErrors++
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
  val intervalMs = System.getenv("WORKLOAD_INTERVAL_MS")?.toLongOrNull() ?: 5000L
  val runId = System.getenv("RUN_ID") ?: (System.currentTimeMillis() / 1000L).toString()

  val caller = RestateHttpCaller(ingressUrls, adminUrl)
  caller.registerDeployment(serviceEndpoint)

  val rng = Random(runId.hashCode())
  var round = 1
  while (continuous || round <= rounds) {
    val stats = runRound(caller, rng, "$runId-r$round")
    println(
      "Round $round finished: succeeded=${stats.succeeded}, " +
        "expectedFailures=${stats.expectedFailures}, " +
        "asyncSubmitted=${stats.asyncSubmitted}, " +
        "unexpectedErrors=${stats.unexpectedErrors}",
    )
    round++
    if (continuous || round <= rounds) {
      Thread.sleep(intervalMs)
    }
  }
}

private fun runRound(caller: RestateHttpCaller, rng: Random, prefix: String): WorkloadStats {
  val stats = WorkloadStats()

  // 1. Jepsen-inspired Register workload: set, get, and CAS (with intentional 412 conflicts)
  for (i in 0 until 20) {
    val key = "reg-$i"
    val initial = rng.nextInt(0, 5)
    stats.record(caller.post("/Register/$key/set", initial.toString()).statusCode())
    stats.record(caller.get("/Register/$key/get").statusCode())

    // One CAS likely to match and one likely to mismatch (412 Precondition failed)
    val matchCas = CasRequest(expected = initial, newValue = (initial + 1) % 5)
    stats.record(caller.post("/Register/$key/cas", json.encodeToString(matchCas)).statusCode())

    val conflictCas = CasRequest(expected = (initial + 3) % 5, newValue = rng.nextInt(0, 5))
    stats.record(caller.post("/Register/$key/cas", json.encodeToString(conflictCas)).statusCode())
  }

  // 2. Jepsen-inspired Set workload: grow-only sets distributed across multiple keys
  for (i in 0 until 30) {
    val setKey = "jepsen-set-${i % 6}"
    stats.record(caller.post("/Set/$setKey/add", i.toString()).statusCode())
  }
  for (s in 0 until 6) {
    stats.record(caller.get("/Set/jepsen-set-$s/get").statusCode())
  }

  // 3. Existing Greeter virtual object
  for (person in listOf("Alice", "Bob", "Charlie", "Dana", "Eve", "Frank")) {
    stats.record(caller.post("/Greeter/$person/greet", """"Restate-$prefix"""").statusCode())
  }

  // 4. Basic Service (Ingestion): normal, terminal failures, transient retries, and async fan-out
  for (i in 0 until 12) {
    val req = IngestRequest(
      key = "ing-$i",
      value = i * 10,
      setKey = "ingest-set-${i % 3}",
      failMode = when {
        i % 4 == 1 -> "terminal" // fails with 400 TerminalException
        i % 4 == 2 -> "transient" // fails twice, retries, then succeeds
        else -> "none"
      },
      delayMs = if (i % 4 == 3) 250L else 0L,
    )
    stats.record(caller.post("/Ingestion/ingest", json.encodeToString(req)).statusCode())
  }

  // Async batch fan-out: includes normal items, delayed timers (suspended), terminal failure,
  // and retry-forever items (backing-off / retrying in SQL)
  val batch = listOf(
    IngestRequest(key = "batch-ok-1", value = 101, setKey = "batch-set-0"),
    IngestRequest(key = "batch-ok-2", value = 102, setKey = "batch-set-1"),
    IngestRequest(key = "batch-term-1", value = 103, setKey = "batch-set-0", failMode = "terminal"),
    IngestRequest(key = "batch-flaky-1", value = 104, setKey = "batch-set-2", failMode = "transient"),
    IngestRequest(key = "batch-sleep-1", value = 105, setKey = "batch-set-1", delayMs = 300_000L),
    IngestRequest(key = "batch-sleep-2", value = 106, setKey = "batch-set-2", delayMs = 300_000L),
    IngestRequest(key = "batch-retry-1", value = 107, setKey = "batch-set-0", failMode = "retry-forever"),
    IngestRequest(key = "batch-retry-2", value = 108, setKey = "batch-set-1", failMode = "retry-forever"),
  )
  stats.record(caller.post("/Ingestion/batchIngest", json.encodeToString(batch)).statusCode())

  // 5. Workflows (IngestWorkflow): approved, rejected, pending (unresolved promise),
  // transient-retry, terminal validation failure, and downstream CAS failure
  // 5a. Approved workflows (resolved promises)
  for (i in 0 until 4) {
    val wfId = "wf-$prefix-approved-$i"
    val req = WorkflowRequest(
      registerKey = "wf-reg-$i",
      newValue = 200 + i,
      setKey = "wf-set-${i % 2}",
      waitForApproval = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)).statusCode(),
      isAsync = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/approve", """"approved-by-driver"""").statusCode(),
    )
  }

  // 5b. Rejected workflows (rejected promises -> failed workflow)
  for (i in 0 until 3) {
    val wfId = "wf-$prefix-rejected-$i"
    val req = WorkflowRequest(
      registerKey = "wf-reg-rej-$i",
      newValue = 300 + i,
      setKey = "wf-set-rej",
      waitForApproval = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)).statusCode(),
      isAsync = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/reject", """"policy-violation-$i"""").statusCode(),
    )
  }

  // 5c. Pending workflows (left suspended awaiting promise -> visible in sys_promise & suspended)
  for (i in 0 until 4) {
    val wfId = "wf-$prefix-pending-$i"
    val req = WorkflowRequest(
      registerKey = "wf-reg-pending-$i",
      newValue = 400 + i,
      setKey = "wf-set-pending",
      waitForApproval = true,
    )
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run/send", json.encodeToString(req)).statusCode(),
      isAsync = true,
    )
  }

  // 5d. Auto-approved workflows: transient retry, terminal validation failure, CAS mismatch
  val specialWorkflows = listOf(
    "wf-$prefix-transient" to WorkflowRequest(
      registerKey = "wf-reg-transient",
      newValue = 501,
      waitForApproval = false,
      failMode = "transient",
    ),
    "wf-$prefix-terminal" to WorkflowRequest(
      registerKey = "wf-reg-terminal",
      newValue = 502,
      waitForApproval = false,
      failMode = "terminal",
    ),
    "wf-$prefix-cas-fail" to WorkflowRequest(
      registerKey = "reg-0",
      expected = 9999, // guaranteed CAS mismatch -> 412 from Register
      newValue = 503,
      waitForApproval = false,
    ),
  )
  for ((wfId, req) in specialWorkflows) {
    stats.record(
      caller.post("/IngestWorkflow/$wfId/run", json.encodeToString(req)).statusCode(),
    )
  }

  return stats
}
