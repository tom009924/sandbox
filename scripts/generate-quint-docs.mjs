import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");
const specPath = path.join(rootDir, "docs", "models", "todo-spec.qnt");
const outputPath = path.join(rootDir, "docs", "models", "SPEC.md");
const checkMode = process.argv.includes("--check");

function resolveQuintCommand() {
  const localBin = path.join(
    rootDir,
    "node_modules",
    ".bin",
    process.platform === "win32" ? "quint.cmd" : "quint",
  );
  if (existsSync(localBin)) {
    return { cmd: localBin, prefixArgs: [] };
  }
  return { cmd: "npx", prefixArgs: ["-y", "@informalsystems/quint"] };
}

function parseInvariants(source) {
  const lines = source.split("\n");
  const invariants = [];
  for (let i = 0; i < lines.length; i++) {
    const match = lines[i].match(/^\s*val\s+(inv_[a-zA-Z0-9_]+)\s*:\s*bool\s*=/);
    if (!match) continue;
    const comments = [];
    let j = i - 1;
    while (j >= 0 && lines[j].trim().startsWith("//")) {
      comments.unshift(lines[j].trim().replace(/^\/\/\s*/, ""));
      j--;
    }
    invariants.push({
      name: match[1],
      description: comments.join(" "),
    });
  }
  return invariants;
}

function parseOperations(source) {
  const lines = source.split("\n");
  const operations = [];
  for (let i = 0; i < lines.length; i++) {
    const header = lines[i].match(
      /^\s*\/\/\s*(GET|POST|PUT|PATCH|DELETE)\s+(\S+)\s+\(operationId:\s*([a-zA-Z0-9_]+)\)/,
    );
    if (!header) continue;
    const [, method, endpoint, operationId] = header;
    const notes = [];
    let k = i + 1;
    while (k < lines.length && lines[k].trim().startsWith("//")) {
      notes.push(lines[k].trim().replace(/^\/\/\s*/, ""));
      k++;
    }
    // Collect action body until next module-level declaration (2-space indent)
    const bodyLines = [];
    for (let m = k; m < lines.length; m++) {
      if (m > k && /^  (action\s+|val\s+|run\s+|\/\/\s*(GET|POST|PUT|PATCH|DELETE)\s|\/\/\s*-{5,})/.test(lines[m])) {
        break;
      }
      bodyLines.push(lines[m]);
    }
    const body = bodyLines.join("\n");
    const outcomes = [];
    const seen = new Set();

    for (const m of body.matchAll(/reject\(\s*"[^"]+"\s*,\s*(\d+)\s*,\s*"([^"]+)"\s*\)/g)) {
      const key = `${m[1]}:${m[2]}`;
      if (!seen.has(key)) {
        seen.add(key);
        outcomes.push({ status: Number(m[1]), code: m[2] });
      }
    }
    for (const m of body.matchAll(/lastResult'\s*=\s*\{[^}]*httpStatus:\s*(\d+)[^}]*code:\s*"([^"]+)"/g)) {
      const key = `${m[1]}:${m[2]}`;
      if (!seen.has(key)) {
        seen.add(key);
        outcomes.push({ status: Number(m[1]), code: m[2] });
      }
    }
    outcomes.sort((a, b) => a.status - b.status || a.code.localeCompare(b.code));
    operations.push({ method, endpoint, operationId, notes: notes.join(" "), outcomes });
  }
  return operations;
}

function parseTestComments(source) {
  const lines = source.split("\n");
  const descriptions = new Map();
  for (let i = 0; i < lines.length; i++) {
    const match = lines[i].match(/^\s*run\s+([a-zA-Z0-9_]+Test)\s*=/);
    if (!match) continue;
    const comments = [];
    let j = i - 1;
    while (j >= 0 && lines[j].trim().startsWith("//")) {
      comments.unshift(lines[j].trim().replace(/^\/\/\s*/, ""));
      j--;
    }
    descriptions.set(match[1], comments.join(" "));
  }
  return descriptions;
}

function formatStateDelta(prev, curr) {
  const details = [];
  const prevProjects = new Set((prev.projects?.["#set"] ?? []).map((p) => Number(p["#bigint"])));
  const currProjects = new Set((curr.projects?.["#set"] ?? []).map((p) => Number(p["#bigint"])));
  for (const pid of currProjects) {
    if (!prevProjects.has(pid)) details.push(`project #${pid} created`);
  }
  for (const pid of prevProjects) {
    if (!currProjects.has(pid)) details.push(`project #${pid} deleted`);
  }

  const toMemberMap = (st) => {
    const m = new Map();
    for (const [pidNode, setNode] of st.projectMembers?.["#map"] ?? []) {
      const pid = Number(pidNode["#bigint"]);
      const members = (setNode["#set"] ?? []).map((x) => `${x.userId}:${x.role.tag}`);
      m.set(pid, new Set(members));
    }
    return m;
  };
  const prevMembers = toMemberMap(prev);
  const currMembers = toMemberMap(curr);
  for (const [pid, set] of currMembers) {
    const before = prevMembers.get(pid) ?? new Set();
    for (const entry of set) {
      if (!before.has(entry)) details.push(`+${entry} in project #${pid}`);
    }
    for (const entry of before) {
      if (!set.has(entry)) details.push(`-${entry} from project #${pid}`);
    }
  }

  const toTodoMap = (st) => {
    const m = new Map();
    for (const [tidNode, t] of st.todos?.["#map"] ?? []) {
      m.set(Number(tidNode["#bigint"]), t);
    }
    return m;
  };
  const prevTodos = toTodoMap(prev);
  const currTodos = toTodoMap(curr);
  for (const [tid, t] of currTodos) {
    const p = prevTodos.get(tid);
    const scope = t.projectId.tag === "SomeInt" ? `project #${t.projectId.value["#bigint"]}` : "personal";
    const asg = t.assigneeId.tag === "SomeUser" ? t.assigneeId.value : "unassigned";
    if (!p) {
      details.push(`todo #${tid} (${scope}, assignee=${asg})`);
    } else {
      const prevAsg = p.assigneeId.tag === "SomeUser" ? p.assigneeId.value : "unassigned";
      if (prevAsg !== asg) details.push(`todo #${tid} assignee: ${prevAsg} -> ${asg}`);
      if (p.completed !== t.completed) details.push(`todo #${tid} completed: ${p.completed} -> ${t.completed}`);
    }
  }

  const toSettings = (st) => {
    const m = new Map();
    for (const [uid, s] of st.userSettings?.["#map"] ?? []) {
      const val = s.maxActiveTodos.tag === "SomeInt" ? s.maxActiveTodos.value["#bigint"] : "unlimited";
      m.set(uid, val);
    }
    return m;
  };
  const prevSettings = toSettings(prev);
  const currSettings = toSettings(curr);
  for (const [uid, val] of currSettings) {
    if (prevSettings.get(uid) !== val) details.push(`${uid}.maxActiveTodos=${val}`);
  }

  return details.join(", ");
}

function renderSequenceDiagram(itf) {
  const states = itf.states ?? [];
  const lines = [
    "```mermaid",
    "sequenceDiagram",
    "  actor Client",
    "  participant API as Todo API",
  ];
  for (let i = 1; i < states.length; i++) {
    const prev = states[i - 1];
    const curr = states[i];
    const op = curr.lastResult?.operation ?? "unknown";
    const status = Number(curr.lastResult?.httpStatus?.["#bigint"] ?? 0);
    const code = curr.lastResult?.code ?? "";
    if (op === "advanceTime") {
      const delta = Number(curr.now?.["#bigint"] ?? 0) - Number(prev.now?.["#bigint"] ?? 0);
      if (delta >= 12) {
        lines.push(`  Note over Client,API: +${delta}h elapsed (Idempotency TTL window)`);
      }
      continue;
    }
    const delta = formatStateDelta(prev, curr);
    lines.push(`  Client->>API: ${op}()`);
    const arrow = status >= 400 ? "--x" : "-->>";
    const suffix = delta ? ` (${delta})` : "";
    lines.push(`  API${arrow}Client: ${status} ${code}${suffix}`);
  }
  lines.push("```");
  return lines.join("\n");
}

function generateTestTraces() {
  const tmpDir = mkdtempSync(path.join(os.tmpdir(), "quint-docs-"));
  try {
    const { cmd, prefixArgs } = resolveQuintCommand();
    execFileSync(
      cmd,
      [
        ...prefixArgs,
        "test",
        "--backend=typescript",
        specPath,
        `--out-itf=${path.join(tmpDir, "{test}_{seq}.itf.json")}`,
        "--verbosity=0",
      ],
      { cwd: rootDir, stdio: "pipe" },
    );
    const files = readdirSync(tmpDir)
      .filter((f) => f.endsWith(".itf.json"))
      .sort((a, b) => {
        const seqA = Number(a.match(/_(\d+)\.itf\.json$/)?.[1] ?? 0);
        const seqB = Number(b.match(/_(\d+)\.itf\.json$/)?.[1] ?? 0);
        return seqA - seqB;
      });
    return files.map((file) => {
      const testName = file.replace(/_\d+\.itf\.json$/, "");
      const itf = JSON.parse(readFileSync(path.join(tmpDir, file), "utf8"));
      return { testName, itf };
    });
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
}

function buildMarkdown() {
  const source = readFileSync(specPath, "utf8");
  const invariants = parseInvariants(source);
  const operations = parseOperations(source);
  const testComments = parseTestComments(source);
  const traces = generateTestTraces();

  const sections = [];
  sections.push("# Business Logic Specification (Generated from Quint)");
  sections.push("");
  sections.push(
    "<!-- AUTO-GENERATED from docs/models/todo-spec.qnt by scripts/generate-quint-docs.mjs -->",
  );
  sections.push("");
  sections.push(
    "OpenAPI (`docs/openapi.yaml`) に現れない状態遷移・業務ルール・不変条件を、形式仕様 [`docs/models/todo-spec.qnt`](todo-spec.qnt) から自動導出した合意用ドキュメントです。",
  );
  sections.push("");

  sections.push("## 1. System-Wide Invariants (絶対に破られてはいけない業務ルール)");
  sections.push("");
  sections.push("| Invariant | Business Rule |");
  sections.push("| --- | --- |");
  for (const inv of invariants) {
    sections.push(`| \`${inv.name}\` | ${inv.description} |`);
  }
  sections.push("");

  sections.push("## 2. Operations & Decision Outcomes (OpenAPI `operationId` 別ルール)");
  sections.push("");
  sections.push("| Method & Path | `operationId` | Outcomes (HTTP Status & Code) | Notes |");
  sections.push("| --- | --- | --- | --- |");
  for (const op of operations) {
    const outcomesStr = op.outcomes.map((o) => `\`${o.status} ${o.code}\``).join("<br>");
    sections.push(`| \`${op.method} ${op.endpoint}\` | \`${op.operationId}\` | ${outcomesStr} | ${op.notes || "-"} |`);
  }
  sections.push("");

  sections.push("## 3. Verified Business Scenarios (検証済みトレースから自動生成したシーケンス図)");
  sections.push("");
  sections.push(
    "以下のシーケンス図は手書きではなく、`quint test --out-itf` の検証済み実行トレースから自動生成されています。",
  );
  sections.push("");

  for (const { testName, itf } of traces) {
    const desc = testComments.get(testName) ?? "";
    sections.push(`### \`${testName}\``);
    if (desc) {
      sections.push("");
      sections.push(desc);
    }
    sections.push("");
    sections.push(renderSequenceDiagram(itf));
    sections.push("");
  }

  return `${sections.join("\n").trimEnd()}\n`;
}

const generated = buildMarkdown();

if (checkMode) {
  if (!existsSync(outputPath)) {
    console.error(`Missing generated spec doc: ${outputPath}. Run 'npm run generate:quint-docs'.`);
    process.exit(1);
  }
  const existing = readFileSync(outputPath, "utf8");
  if (existing !== generated) {
    console.error(`Spec doc is out of date: ${outputPath}. Run 'npm run generate:quint-docs'.`);
    process.exit(1);
  }
  console.log(`Quint spec doc is up to date: ${outputPath}`);
} else {
  writeFileSync(outputPath, generated, "utf8");
  console.log(`Generated ${outputPath}`);
}
