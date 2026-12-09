package org.example.workload

import dev.restate.sdk.http.vertx.RestateHttpServer
import dev.restate.sdk.kotlin.endpoint.endpoint
import org.example.greeter.Greeter

fun main() {
  val port = System.getenv("SERVICES_PORT")?.toIntOrNull() ?: 9080
  println("Starting Restate services endpoint on port $port...")
  RestateHttpServer.listen(
    endpoint {
      bind(Greeter())
      bind(Register())
      bind(SetObject())
      bind(IngestionService())
      bind(IngestWorkflow())
    },
    port,
  )
}
