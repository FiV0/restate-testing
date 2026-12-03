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
