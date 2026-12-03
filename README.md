# clj-gradle

A Clojure/Java/Kotlin template targeting JDK 25.

Set `JAVA_HOME` to a JDK 25 installation, then build and run the Java, Kotlin,
and Clojure interop tests:

```bash
./gradlew clean build
```

The Gradle wrapper downloads Gradle 9.3.0 automatically. Java and Kotlin both
target JVM 25, so the compiled library requires Java 25 or later.

You should be able to just import this into IntelliJ IDEA and work on Java/Kotlin.
Set the project SDK and Gradle JVM to JDK 25.

To get a Clojure REPL you need to run
```bash
./gradlew clojureRepl
```
and then connect via your favourite editor. You can then import Java and Kotlin classes as needed. See [example.clj](lib/src/main/clojure/org/example.clj) for examples.

## Restate

This project includes the Kotlin flavour of the [Restate SDK](https://github.com/restatedev/sdk-java)
(`dev.restate:sdk-kotlin-http`, version 2.11.0) and the `Greeter` example from the SDK README:
[Greeter.kt](lib/src/main/kotlin/org/example/greeter/Greeter.kt) and
[GreeterApp.kt](lib/src/main/kotlin/org/example/greeter/GreeterApp.kt).

Start the Restate server:

```bash
docker run --name restate_dev --rm \
-p 8080:8080 -p 9070:9070 -p 9071:9071 \
--add-host=host.docker.internal:host-gateway \
docker.restate.dev/restatedev/restate:latest
```

Start the service endpoint (listens on port 9080):

```bash
./gradlew :lib:runGreeter
```

Register the endpoint with Restate and call the handler:

```bash
curl localhost:9070/deployments -H 'content-type: application/json' \
  -d '{"uri": "http://host.docker.internal:9080"}'

curl localhost:8080/Greeter/Alice/greet -H 'content-type: application/json' -d '"Sarah"'
# "Hello Sarah for the 0 time!"
```
