import { execFileSync } from "node:child_process";
import { mkdirSync, rmSync, existsSync, statSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");
const specPath = path.join(rootDir, "docs", "models", "todo-spec.qnt");
const outDir = path.join(rootDir, "services", "todo-service", "build", "generated", "quint-traces");
const quintBin = path.join(
  rootDir,
  "node_modules",
  ".bin",
  process.platform === "win32" ? "quint.cmd" : "quint",
);

const RANDOM_SEEDS = [101, 202, 303, 404, 505];
const WITNESS_CODES = [
  "LAST_PROJECT_OWNER",
  "IDEMPOTENCY_REPLAY",
  "IDEMPOTENCY_CONFLICT",
  "ACTIVE_LIMIT_EXCEEDED",
  "INVALID_ASSIGNEE",
  "MEMBER_HAS_ASSIGNED_TODOS",
];

rmSync(outDir, { recursive: true, force: true });
mkdirSync(outDir, { recursive: true });

for (const seed of RANDOM_SEEDS) {
  const outFile = path.join(outDir, `seed-${seed}.itf.json`);
  execFileSync(
    quintBin,
    [
      "run",
      "--backend=typescript",
      specPath,
      "--mbt",
      `--seed=${seed}`,
      "--max-samples=1",
      "--max-steps=30",
      "--verbosity=0",
      `--out-itf=${outFile}`,
    ],
    { cwd: rootDir, stdio: "inherit" },
  );
}

for (const code of WITNESS_CODES) {
  const outFile = path.join(outDir, `witness-${code}.itf.json`);
  let exitCode = 0;
  try {
    execFileSync(
      quintBin,
      [
        "run",
        "--backend=typescript",
        specPath,
        "--mbt",
        "--seed=42",
        `--invariant=not(lastResult.code == "${code}")`,
        "--max-samples=50000",
        "--max-steps=25",
        "--verbosity=0",
        `--out-itf=${outFile}`,
      ],
      { cwd: rootDir, stdio: "pipe" },
    );
  } catch (err) {
    exitCode = err.status ?? 1;
  }
  if (exitCode !== 1 || !existsSync(outFile) || statSync(outFile).size === 0) {
    throw new Error(`Failed to generate witness trace for ${code} (exit=${exitCode})`);
  }
}

console.log(
  `Generated ${RANDOM_SEEDS.length} random traces and ${WITNESS_CODES.length} witness traces in ${outDir}`,
);
