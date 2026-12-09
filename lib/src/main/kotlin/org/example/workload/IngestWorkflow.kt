package org.example.workload

import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.Workflow
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.common.TimeoutException
import dev.restate.sdk.kotlin.durablePromiseKey
import dev.restate.sdk.kotlin.promise
import dev.restate.sdk.kotlin.promiseHandle
import dev.restate.sdk.kotlin.runBlock
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey
import dev.restate.sdk.kotlin.virtualObject
import dev.restate.sdk.kotlin.workflowKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.Serializable

@Serializable
data class WorkflowRequest(
  val registerKey: String,
  val expected: Int? = null,
  val newValue: Int,
  val setKey: String = "workflow-set",
  val waitForApproval: Boolean = true,
  /** Optional durable timeout while waiting for the approval promise (triggers 408 TimeoutException). */
  val approvalTimeoutMs: Long? = null,
  /**
   * Failure injection mode:
   * - "none": normal workflow execution
   * - "terminal": fails terminally during validation (422)
   * - "transient": fails first attempt with a retryable exception, then succeeds
   */
  val failMode: String = "none",
)

@Serializable
data class WorkflowResult(
  val workflowId: String,
  val registerKey: String,
  val value: Int,
  val setSize: Int,
  val decision: String,
)

/**
 * Durable workflow combining state, a durable promise (sys_promise), failure injection,
 * and cross-object calls to Register (set or CAS) and Set.
 */
@Workflow
class IngestWorkflow {
  companion object {
    private val STATUS = stateKey<String>("status")
    private val INPUT = stateKey<WorkflowRequest>("input")
    private val DECISION = stateKey<String>("decision")
    private val APPROVAL_PROMISE = durablePromiseKey<String>("approval")
    private val attemptCounters = ConcurrentHashMap<String, AtomicInteger>()
  }

  @Workflow
  suspend fun run(request: WorkflowRequest): WorkflowResult {
    val id = workflowKey()
    val s = state()
    s.set(INPUT, request)
    s.set(STATUS, "started")

    if (request.failMode == "transient") {
      val attempts = attemptCounters.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
      if (attempts == 1) {
        throw IllegalStateException("Transient workflow failure (attempt 1) for workflow=$id")
      }
      attemptCounters.remove(id)
    }

    if (request.failMode == "terminal") {
      s.set(STATUS, "failed")
      throw TerminalException(422, "Workflow validation failed for workflow=$id")
    }

    val decision = if (request.waitForApproval) {
      s.set(STATUS, "awaiting_approval")
      try {
        val approvalFuture = promise(APPROVAL_PROMISE).future()
        if (request.approvalTimeoutMs != null) {
          approvalFuture.await(request.approvalTimeoutMs.milliseconds)
        } else {
          approvalFuture.await()
        }
      } catch (e: TimeoutException) {
        s.set(STATUS, "timed_out")
        s.set(DECISION, "timed_out: ${e.message}")
        throw e
      } catch (e: TerminalException) {
        s.set(STATUS, "rejected")
        s.set(DECISION, "rejected: ${e.message}")
        throw e
      }
    } else {
      runBlock("auto-approve") { "auto-approved" }
    }

    s.set(DECISION, decision)
    s.set(STATUS, "applying")

    val stored = try {
      if (request.expected != null) {
        virtualObject<Register>(request.registerKey)
          .cas(CasRequest(expected = request.expected, newValue = request.newValue))
      } else {
        virtualObject<Register>(request.registerKey).set(request.newValue)
      }
    } catch (e: TerminalException) {
      s.set(STATUS, "failed")
      throw e
    }

    val setSize = virtualObject<SetObject>(request.setKey).add(request.newValue)
    s.set(STATUS, "completed")

    return WorkflowResult(
      workflowId = id,
      registerKey = request.registerKey,
      value = stored,
      setSize = setSize,
      decision = decision,
    )
  }

  @Shared
  suspend fun approve(decision: String) {
    promiseHandle(APPROVAL_PROMISE).resolve(decision)
  }

  @Shared
  suspend fun reject(reason: String) {
    promiseHandle(APPROVAL_PROMISE).reject(reason)
  }

  @Shared
  suspend fun status(): String = state().get(STATUS) ?: "unknown"
}
