# Business Logic Specification (Generated from TLA+ / TLC)

<!-- AUTO-GENERATED from docs/models/TodoSpec.tla by tools/tla/TlaTool.java -->

OpenAPI (`docs/openapi.yaml`) に現れない状態遷移・業務ルール・不変条件を、形式仕様 [`docs/models/TodoSpec.tla`](TodoSpec.tla) と TLC 最短経路 Witness トレースから **100% JVM / Gradle** で自動導出した合意用ドキュメントです。

## 1. System-Wide Invariants (TLC により全状態網羅検証される業務ルール)

| Invariant | Business Rule |
| --- | --- |
| `InvProjectHasOwner` | Every existing project must always have at least one OWNER. |
| `InvPersonalTodoNoAssignee` | Personal todos (projectId == 0) must never have an assignee. |
| `InvProjectTodoExists` | Every project todo must reference an existing project (cascade delete holds). |
| `InvAssigneeIsProjectMember` | Every assigned user on a project todo must currently be a member of that project. |

## 2. Operations & Decision Outcomes (OpenAPI `operationId` 別ルール)

| Method & Path | `operationId` | Outcomes (HTTP Status & Code) | Notes |
| --- | --- | --- | --- |
| `PUT /api/user/settings` | `updateUserSettings` | `200 OK` | - |
| `POST /api/projects` | `createProject` | `201 CREATED` | - |
| `DELETE /api/projects/{projectId}` | `deleteProject` | `204 DELETED`<br>`403 PROJECT_FORBIDDEN`<br>`404 PROJECT_NOT_FOUND` | - |
| `POST /api/projects/{projectId}/members` | `addProjectMember` | `201 ADDED`<br>`403 PROJECT_FORBIDDEN`<br>`404 PROJECT_NOT_FOUND`<br>`409 MEMBER_ALREADY_EXISTS` | - |
| `DELETE /api/projects/{projectId}/members/{userId}` | `removeProjectMember` | `204 REMOVED`<br>`403 PROJECT_FORBIDDEN`<br>`404 MEMBER_NOT_FOUND`<br>`404 PROJECT_NOT_FOUND`<br>`409 LAST_PROJECT_OWNER`<br>`409 MEMBER_HAS_ASSIGNED_TODOS` | Rejects removal with 409 if the target user is the last owner or still assigned to any Todo in the project. |
| `POST /api/todos` | `createTodo` | `201 CREATED`<br>`201 IDEMPOTENCY_REPLAY`<br>`400 ACTIVE_LIMIT_EXCEEDED`<br>`400 INVALID_ASSIGNEE`<br>`404 PROJECT_NOT_FOUND`<br>`409 IDEMPOTENCY_CONFLICT` | Combines 24h idempotency (replay/conflict), project membership, assignee validation, and personal active-todo limit. |
| `PUT /api/todos/{id}` | `updateTodo` | `200 UPDATED`<br>`400 ACTIVE_LIMIT_EXCEEDED`<br>`400 INVALID_ASSIGNEE`<br>`404 TODO_NOT_FOUND` | - |
| `DELETE /api/todos/{id}` | `deleteTodo` | `204 DELETED`<br>`404 TODO_NOT_FOUND` | - |

## 3. Shortest-Path Verified Scenarios (TLC BFS 最短経路から自動生成したシーケンス図)

以下のシーケンス図は手書きではなく、TLC の幅優先探索（BFS）が見つけた**最短到達経路（Witness トレース）**から自動生成されています。

### Rule: `LAST_PROJECT_OWNER`

```mermaid
sequenceDiagram
  actor alice
  participant API as Todo API
  alice->>API: updateUserSettings()
  API-->>alice: 200 OK
  alice->>API: createProject(project=#1)
  API-->>alice: 201 CREATED
  alice->>API: removeProjectMember(project=#1, target=alice)
  API--xalice: 409 LAST_PROJECT_OWNER
```

### Rule: `MEMBER_HAS_ASSIGNED_TODOS`

```mermaid
sequenceDiagram
  actor alice
  participant API as Todo API
  alice->>API: updateUserSettings()
  API-->>alice: 200 OK
  alice->>API: createProject(project=#1)
  API-->>alice: 201 CREATED
  alice->>API: addProjectMember(project=#1, target=bob, role=OWNER)
  API-->>alice: 201 ADDED
  alice->>API: createTodo(project=#1, todo=#1, key=k1, assignee=alice)
  API-->>alice: 201 CREATED
  alice->>API: removeProjectMember(project=#1, target=alice)
  API--xalice: 409 MEMBER_HAS_ASSIGNED_TODOS
```

### Rule: `IDEMPOTENCY_REPLAY`

```mermaid
sequenceDiagram
  actor alice
  actor bob
  participant API as Todo API
  alice->>API: updateUserSettings()
  API-->>alice: 200 OK
  bob->>API: createTodo(todo=#1, key=k1)
  API-->>bob: 201 CREATED
  bob->>API: createTodo(todo=#1, key=k1)
  API-->>bob: 201 IDEMPOTENCY_REPLAY
```

### Rule: `IDEMPOTENCY_CONFLICT`

```mermaid
sequenceDiagram
  actor alice
  participant API as Todo API
  alice->>API: createTodo(todo=#1, key=k1)
  API-->>alice: 201 CREATED
  alice->>API: createTodo(key=k1, assignee=alice)
  API--xalice: 409 IDEMPOTENCY_CONFLICT
```

### Rule: `ACTIVE_LIMIT_EXCEEDED`

```mermaid
sequenceDiagram
  actor alice
  participant API as Todo API
  alice->>API: updateUserSettings(maxActive=1)
  API-->>alice: 200 OK
  alice->>API: createTodo(todo=#1, key=k1)
  API-->>alice: 201 CREATED
  Note over API: +24h elapsed (Idempotency TTL expired)
  alice->>API: createTodo(key=k1)
  API--xalice: 400 ACTIVE_LIMIT_EXCEEDED
```

### Rule: `INVALID_ASSIGNEE`

```mermaid
sequenceDiagram
  actor alice
  participant API as Todo API
  alice->>API: updateUserSettings()
  API-->>alice: 200 OK
  alice->>API: createTodo(key=k1, assignee=alice)
  API--xalice: 400 INVALID_ASSIGNEE
```
