# ASM Impact Analyzer

Minimal JVM bytecode impact analyzer (OW2 ASM) that builds a reverse call graph across all `sandbox` modules (`libs:*`, `services:*`, `main` + `test`) and supports:

- **Source diff impact** (`--git-diff <ref>`): maps module-scoped changed lines via bytecode `LineNumberTable` and auto-detects updated dependencies in `gradle.lockfile`.
- **Target simulation** (`--target <pattern>`): traces callers of any class or method.
- **Third-party dependency impact** (`--dep <group:artifact[:version]>`): inspects the dependency JAR from the Gradle cache (including `META-INF/spring/*.imports`, `META-INF/spring.factories`, and `META-INF/services/*` SPI detection) and traces direct callers to impacted services, REST/gRPC/scheduled endpoints, and tests.

## Architecture

- `Models.kt` — Value types (`ClassFileInput`, `MethodSignature`, `MethodId`, `EndpointKind`, `MethodMetadata`, `DependencyArtifact`, `ImpactRequest`, `ImpactReport`)
- `ModuleClassScanner.kt` — Deterministic discovery of compiled `main` and `test` `.class` files across `libs/*` and `services/*`
- `ImpactRules.kt` — Endpoint classification (`REST`, `gRPC`, `Scheduled/Event`) and global config/schema fallback patterns
- `GitDiffParser.kt` — Unified diff parser with module-scoped source matching, lockfile update extraction, and `GitDiffExecutor` abstraction
- `DependencyInspector.kt` — Lockfile coordinate resolver and JAR class/AutoConfig/SPI metadata inspector
- `CallGraph.kt` — ASM `CallGraphBuilder` (`ClassCallVisitor`, `MethodCallVisitor`) and reverse `CallGraph` with supertype override linking
- `AsmImpactAnalyzer.kt` — Seed collection and reverse BFS reachability analyzer
- `CliRunner.kt` / `Main.kt` — CLI option parser (`ImpactCliOptions`), report formatter (`ImpactReportFormatter`), and runner (`ImpactCliRunner`)

## Usage

```bash
# 1. Compile main and test classes
./gradlew classes testClasses

# 2. Analyze impact from a git diff (source + gradle.lockfile updates)
./gradlew -p tools/impact-analyzer run --args="$(pwd) --git-diff origin/main"

# 3. Simulate third-party library update impact
./gradlew -p tools/impact-analyzer run --args="$(pwd) --dep io.jsonwebtoken:jjwt-api"

# 4. Simulate class/method change impact
./gradlew -p tools/impact-analyzer run --args="$(pwd) --target TodoRepositoryAdapter.save"

# 5. Run unit tests, Detekt static analysis, and JaCoCo coverage verification
./gradlew -p tools/impact-analyzer check
```
