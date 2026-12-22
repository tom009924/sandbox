#!/usr/bin/env node
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import YAML from "yaml";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, "..");
const BATCHES_DIR = path.join(REPO_ROOT, "docs", "batches");
const DOCS_OUT = path.join(BATCHES_DIR, "README.md");
const GENERATED_MAIN_DIR = path.join(
  REPO_ROOT,
  "services",
  "todo-service",
  "build",
  "generated",
  "batch",
  "src",
  "main",
  "kotlin",
  "com",
  "example",
  "todo",
  "application",
  "batch",
);
const GENERATED_TEST_DIR = path.join(
  REPO_ROOT,
  "services",
  "todo-service",
  "build",
  "generated",
  "batch",
  "src",
  "test",
  "kotlin",
  "com",
  "example",
  "todo",
  "application",
  "batch",
);

const checkOnly = process.argv.includes("--check");

function toPascalCase(id) {
  return id
    .split(/[^a-zA-Z0-9]+/)
    .filter(Boolean)
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
    .join("");
}

function validateSpec(spec, fileName) {
  const required = ["specVersion", "id", "name", "schedule", "idempotency", "retryPolicy", "dataContracts", "steps", "testScenarios"];
  for (const field of required) {
    if (spec[field] === undefined || spec[field] === null) {
      throw new Error(`${fileName}: missing required field '${field}'`);
    }
  }
  if (!Number.isInteger(spec.schedule.fixedDelayMs) || spec.schedule.fixedDelayMs <= 0) {
    throw new Error(`${fileName}: schedule.fixedDelayMs must be a positive integer`);
  }
  if (!Number.isInteger(spec.retryPolicy.maxAttempts) || spec.retryPolicy.maxAttempts < 1) {
    throw new Error(`${fileName}: retryPolicy.maxAttempts must be >= 1`);
  }
  if (!Array.isArray(spec.steps) || spec.steps.length === 0) {
    throw new Error(`${fileName}: steps must be a non-empty array`);
  }
  if (!Array.isArray(spec.testScenarios) || spec.testScenarios.length === 0) {
    throw new Error(`${fileName}: testScenarios must be a non-empty array`);
  }
}

function generateKotlinContract(spec) {
  const pascal = toPascalCase(spec.id);
  const stepIds = spec.steps.map((s) => `"${s.id}"`).join(", ");
  return `// AUTO-GENERATED from docs/batches/${spec.id}.batch.yaml — DO NOT EDIT MANUALLY
package com.example.todo.application.batch

import java.time.Instant

data class BatchExecutionResult(
    val cutoff: Instant,
    val attempts: Int,
    val completedSteps: List<String>,
)

object ${pascal}BatchSpec {
    const val JOB_ID: String = "${spec.id}"
    const val FIXED_DELAY_MS: Long = ${spec.schedule.fixedDelayMs}L
    const val MAX_ATTEMPTS: Int = ${spec.retryPolicy.maxAttempts}
    const val BACKOFF_MS: Long = ${spec.retryPolicy.backoffMs ?? 0}L
    const val TARGET_TABLE: String = "${spec.dataContracts.targetTable}"
    const val EXPECTED_OPERATION: String = "${spec.dataContracts.expectedOperation}"
    val STEP_IDS: List<String> = listOf(${stepIds})
}

interface ${pascal}BatchJob {
    fun execute(cutoff: Instant): BatchExecutionResult
}
`;
}

function generateKotlinTestBase(spec) {
  const pascal = toPascalCase(spec.id);
  return `// AUTO-GENERATED from docs/batches/${spec.id}.batch.yaml — DO NOT EDIT MANUALLY
package com.example.todo.application.batch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant

abstract class Abstract${pascal}BatchSpecTest {

    protected abstract fun createJob(onDelete: (Instant) -> Unit): ${pascal}BatchJob

    @Test
    fun specDerivedDeletesOnlyExpiredRecords() {
        val cutoff = Instant.parse("2026-12-22T00:00:00Z")
        val observedCutoffs = mutableListOf<Instant>()
        val job = createJob { observedCutoffs.add(it) }

        val result = job.execute(cutoff)

        assertEquals(listOf(cutoff), observedCutoffs)
        assertEquals(cutoff, result.cutoff)
        assertEquals(1, result.attempts)
        assertEquals(${pascal}BatchSpec.STEP_IDS, result.completedSteps)
    }

    @Test
    fun specDerivedIsIdempotentOnRepeatedExecution() {
        val cutoff = Instant.parse("2026-12-22T00:00:00Z")
        val observedCutoffs = mutableListOf<Instant>()
        val job = createJob { observedCutoffs.add(it) }

        val first = job.execute(cutoff)
        val second = job.execute(cutoff)

        assertEquals(listOf(cutoff, cutoff), observedCutoffs)
        assertEquals(first.completedSteps, second.completedSteps)
    }

    @Test
    fun specDerivedRetriesTransientFailureUpToMaxAttempts() {
        val cutoff = Instant.parse("2026-12-22T00:00:00Z")
        var calls = 0
        val job = createJob {
            calls += 1
            if (calls < ${pascal}BatchSpec.MAX_ATTEMPTS) {
                throw IllegalStateException("transient failure #$calls")
            }
        }

        val result = job.execute(cutoff)

        assertEquals(${pascal}BatchSpec.MAX_ATTEMPTS, calls)
        assertEquals(${pascal}BatchSpec.MAX_ATTEMPTS, result.attempts)
        assertEquals(${pascal}BatchSpec.STEP_IDS, result.completedSteps)
    }

    @Test
    fun specDerivedFailsAfterExhaustingMaxAttempts() {
        val cutoff = Instant.parse("2026-12-22T00:00:00Z")
        var calls = 0
        val job = createJob {
            calls += 1
            throw IllegalStateException("persistent failure #$calls")
        }

        assertThrows(IllegalStateException::class.java) {
            job.execute(cutoff)
        }
        assertEquals(${pascal}BatchSpec.MAX_ATTEMPTS, calls)
    }
}
`;
}

function generateDocsMarkdown(specs) {
  const sections = specs.map((spec) => {
    const flowLines = spec.steps
      .map((step, idx) => {
        const nodeId = `S${idx + 1}`;
        const label = `${step.id}`;
        return idx === 0 ? `  Start([Schedule: ${spec.schedule.fixedDelayMs}ms]) --> ${nodeId}["${label}"]` : `  S${idx} --> ${nodeId}["${label}"]`;
      })
      .join("\n");
    const lastNode = `S${spec.steps.length}`;
    const columnsRows = spec.dataContracts.columns
      .map((c) => `| \`${c.name}\` | \`${c.type}\` | ${c.nullable ? "YES" : "NO"} |`)
      .join("\n");
    const scenarioRows = spec.testScenarios
      .map((t) => `| \`${t.id}\` | ${t.description} |`)
      .join("\n");

    return `## ${spec.name} (\`${spec.id}\`)

${spec.description}

- **Owner**: \`${spec.owner}\`
- **Schedule**: \`fixedDelayMs=${spec.schedule.fixedDelayMs}\` (${spec.schedule.timezone})
- **Idempotency**: \`reentrant=${spec.idempotency.reentrant}\` (\`${spec.idempotency.strategy}\`)
- **Retry Policy**: \`maxAttempts=${spec.retryPolicy.maxAttempts}\`, \`backoffMs=${spec.retryPolicy.backoffMs ?? 0}\`
- **Target Table / Operation**: \`${spec.dataContracts.targetTable}\` (\`${spec.dataContracts.expectedOperation}\`)

\`\`\`mermaid
flowchart LR
${flowLines}
  ${lastNode} --> End([Done])
\`\`\`

### Data Contract (\`${spec.dataContracts.targetTable}\`)

| Column | Type | Nullable |
| --- | --- | --- |
${columnsRows}

### Derived Test Scenarios

| Scenario ID | Description |
| --- | --- |
${scenarioRows}
`;
  });

  return `# Batch Specifications

> Auto-generated from \`docs/batches/*.batch.yaml\` via \`npm run generate:batch\`. Do not edit manually.

${sections.join("\n")}
`;
}

const files = fs
  .readdirSync(BATCHES_DIR)
  .filter((f) => f.endsWith(".batch.yaml"))
  .sort();

if (files.length === 0) {
  throw new Error("No *.batch.yaml files found in docs/batches/");
}

const specs = files.map((fileName) => {
  const raw = fs.readFileSync(path.join(BATCHES_DIR, fileName), "utf8");
  const spec = YAML.parse(raw);
  validateSpec(spec, fileName);
  return spec;
});

const docsContent = generateDocsMarkdown(specs);

if (checkOnly) {
  const existing = fs.existsSync(DOCS_OUT) ? fs.readFileSync(DOCS_OUT, "utf8") : "";
  if (existing !== docsContent) {
    console.error("docs/batches/README.md is out of date. Run 'npm run generate:batch'.");
    process.exit(1);
  }
  console.log(`Batch specs valid (${specs.length}) and docs/batches/README.md is up to date.`);
  process.exit(0);
}

fs.mkdirSync(GENERATED_MAIN_DIR, { recursive: true });
fs.mkdirSync(GENERATED_TEST_DIR, { recursive: true });

for (const spec of specs) {
  const pascal = toPascalCase(spec.id);
  fs.writeFileSync(path.join(GENERATED_MAIN_DIR, `${pascal}BatchSpec.kt`), generateKotlinContract(spec), "utf8");
  fs.writeFileSync(path.join(GENERATED_TEST_DIR, `Abstract${pascal}BatchSpecTest.kt`), generateKotlinTestBase(spec), "utf8");
}

fs.writeFileSync(DOCS_OUT, docsContent, "utf8");
console.log(`Generated batch Kotlin contracts, JUnit 5 spec tests, and docs/batches/README.md for ${specs.length} spec(s).`);
