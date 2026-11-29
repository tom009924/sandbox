# ASM Production Dead-Code Analyzer

Minimal Spring Bean-aware JVM bytecode analyzer (OW2 ASM) that scans `libs/*/build/classes/{kotlin,java}/main` and `services/*/build/classes/{kotlin,java}/main` to detect production dead code while excluding test references.

## Architecture

- `Models.kt` — Value types (`ClassInput`, `MethodSignature`, `MethodId`, `DeadCodeFinding`, `AnalysisReport`)
- `ProductionClassScanner.kt` — Deterministic discovery of compiled `main` `.class` files across `libs/*` and `services/*`
- `AnalysisRules.kt` — Configurable Spring/Kotlin/framework entry-point and boilerplate classification rules
- `BytecodeTypeExtractor.kt` — Descriptor, generic signature, and annotation type reference extraction via ASM
- `ClassBytecodeScanner.kt` — ASM `ClassVisitor` / `FieldVisitor` / `MethodVisitor` bytecode scanner
- `ReferenceGraph.kt` — Reachability resolution (DI bean subtype propagation, `@Bean` return-type liveness, polymorphic call propagation)
- `AsmDeadCodeAnalyzer.kt` — High-level analyzer facade
- `Baseline.kt` — Baseline file parser, writer, and diff calculator
- `CliRunner.kt` / `Main.kt` — CLI option parser and runner

## Usage

```bash
# 1. Compile production sources
./gradlew classes

# 2. Check against baseline (fails CI on new dead code)
./gradlew -p tools/dead-code-analyzer run --args="$(pwd) --baseline $(pwd)/tools/dead-code-analyzer/baseline.txt"

# 3. Regenerate baseline after cleaning up dead code
./gradlew -p tools/dead-code-analyzer run --args="$(pwd) --update-baseline $(pwd)/tools/dead-code-analyzer/baseline.txt"

# 4. Run unit tests, Detekt static analysis, and JaCoCo coverage verification
./gradlew -p tools/dead-code-analyzer check
```
