# agent-memory-bench

Benchmark: the same Claude agent with three memory strategies (none / full / smart), driven through
multi-session scenarios. Measures tokens, cost, latency, pass rate and context completeness.

## Build and test on this machine
- `java` on PATH is 17, but the project needs 21+. Build with JDK 24:
  `JAVA_HOME=/opt/homebrew/opt/openjdk@24/libexec/openjdk.jdk/Contents/Home mvn test`
- `~/.m2/settings.xml` mirrors everything through the corporate Nexus, which is unreachable off-VPN
  ("unknown host" on the Spring Boot parent). Off-VPN, pass `-s` with a settings file that has no
  mirror (an empty `<settings/>` is enough) so Maven goes straight to Maven Central.

## Conventions
- Every new regex check needs golden good and bad answers in `ScenarioPatternsTest`;
  `scoredTurnCounts` pins how many scored turns each scenario has.
- Commits end with the Co-Authored-By trailer.

## Gotchas
- Spring AI 1.1.8 always sends a temperature; Claude 5.5 models reject non-default values with
  HTTP 400, so `temperature: 1.0` is pinned in both application.yml files.
- Claude 5.5 thinks by default and Spring AI returns the empty thinking block as its own generation:
  read answers with `ResponseText.of` / `Evaluator.text`, never `getResult()`.
