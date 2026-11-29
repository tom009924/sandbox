# JDK 25 Class-File API Production Dead-Code Analyzer (Kotlin)

Kotlin dead-code analyzer powered by the JDK 25 standard `java.lang.classfile` API (JEP 484) with **no external bytecode library dependencies** (no ASM). Scans `libs/*/build/classes/{kotlin,java}/main` and `services/*/build/classes/{kotlin,java}/main` to detect unreferenced production classes, methods, and Spring DI beans while excluding test references.

## Usage

```bash
# 1. Compile production sources (JDK 21)
./gradlew classes

# 2. Run unit tests (auto-provisions JDK 25 via Gradle toolchain)
./gradlew -p tools/dead-code-analyzer test

# 3. Check against baseline (fails CI on new dead code)
./gradlew -p tools/dead-code-analyzer run --args="$(pwd) --baseline $(pwd)/tools/dead-code-analyzer/baseline.txt"

# 4. Regenerate baseline after cleaning up dead code
./gradlew -p tools/dead-code-analyzer run --args="$(pwd) --update-baseline $(pwd)/tools/dead-code-analyzer/baseline.txt"
```
