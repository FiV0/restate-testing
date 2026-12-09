package org.example.workload

import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.VirtualObject
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey
import kotlinx.serialization.Serializable

@Serializable
data class CasRequest(
  val expected: Int? = null,
  val newValue: Int,
)

/**
 * Jepsen-inspired linearizable CAS register virtual object.
 * Supports get, set, compare-and-set (throws 412 TerminalException on mismatch), and clear.
 */
@VirtualObject
class Register {
  companion object {
    private val VALUE = stateKey<Int>("value")
    private val UPDATES = stateKey<Long>("updates")
  }

  @Shared
  suspend fun get(): Int? = state().get(VALUE)

  @Handler
  suspend fun set(value: Int): Int {
    val s = state()
    s.set(VALUE, value)
    s.set(UPDATES, (s.get(UPDATES) ?: 0L) + 1L)
    return value
  }

  @Handler
  suspend fun cas(request: CasRequest): Int {
    val s = state()
    val current = s.get(VALUE)
    if (current == request.expected) {
      s.set(VALUE, request.newValue)
      s.set(UPDATES, (s.get(UPDATES) ?: 0L) + 1L)
      return request.newValue
    }
    throw TerminalException(
      412,
      "Precondition failed: expected=${request.expected}, actual=$current",
    )
  }

  @Handler
  suspend fun clear() {
    state().clearAll()
  }
}
