package org.example.greeter

import dev.restate.sdk.annotation.*
import dev.restate.sdk.kotlin.*

@VirtualObject
class Greeter {
  companion object {
    private val COUNT = stateKey<Long>("total")
  }

  @Handler
  suspend fun greet(name: String): String {
    val state = state()
    val count = state.get(COUNT) ?: 0L
    state.set(COUNT, count + 1)
    return "Hello $name for the $count time!"
  }
}
