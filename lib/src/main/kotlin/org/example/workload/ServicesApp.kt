package org.example.workload

import dev.restate.sdk.endpoint.definition.InvocationRetryPolicy
import dev.restate.sdk.http.vertx.RestateHttpServer
import dev.restate.sdk.kotlin.endpoint.abortTimeout
import dev.restate.sdk.kotlin.endpoint.endpoint
import dev.restate.sdk.kotlin.endpoint.inactivityTimeout
import dev.restate.sdk.kotlin.endpoint.initialInterval
import dev.restate.sdk.kotlin.endpoint.invocationRetryPolicy
import dev.restate.sdk.kotlin.endpoint.maxAttempts
import dev.restate.sdk.kotlin.endpoint.onMaxAttempts
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.example.greeter.Greeter

fun main() {
  val port = System.getenv("SERVICES_PORT")?.toIntOrNull() ?: 9080
  println("Starting Restate services endpoint on port $port...")
  RestateHttpServer.listen(
    endpoint {
      bind(Greeter())
      bind(Register())
      bind(SetObject())
      bind(IngestionService()) { service ->
        service.configureHandler("slowIngest") { handler ->
          handler.inactivityTimeout = 2.seconds
          handler.abortTimeout = 2.seconds
          handler.invocationRetryPolicy = invocationRetryPolicy {
            initialInterval = 500.milliseconds
            maxAttempts = 3
            onMaxAttempts = InvocationRetryPolicy.OnMaxAttempts.PAUSE
          }
        }
      }
      bind(IngestWorkflow())
    },
    port,
  )
}
