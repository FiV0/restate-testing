package org.example.workload

import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Name
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.VirtualObject
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey

/**
 * Jepsen-inspired grow-only set virtual object (exposed as "Set").
 * Appends unique integer elements into durable state.
 */
@VirtualObject
@Name("Set")
class SetObject {
  companion object {
    private val VALUE = stateKey<List<Int>>("value")
  }

  @Shared
  suspend fun get(): List<Int> = state().get(VALUE) ?: emptyList()

  @Handler
  suspend fun add(value: Int): Int {
    val s = state()
    val stored = (s.get(VALUE) ?: emptyList()).toMutableList()
    if (value !in stored) {
      stored.add(value)
      s.set(VALUE, stored)
    }
    return stored.size
  }

  @Handler
  suspend fun clear() {
    state().clear(VALUE)
  }
}
