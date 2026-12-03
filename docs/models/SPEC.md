# Business Logic Specification (Generated from Quint)

<!-- AUTO-GENERATED from docs/models/todo-spec.qnt by scripts/generate-quint-docs.mjs -->

OpenAPI (`docs/openapi.yaml`) に現れない状態遷移・業務ルール・不変条件を、形式仕様 [`docs/models/todo-spec.qnt`](todo-spec.qnt) から自動導出した合意用ドキュメントです。

## 1. System-Wide Invariants (絶対に破られてはいけない業務ルール)

| Invariant | Business Rule |
| --- | --- |
| `inv_project_has_owner` | Every existing project must always have at least one OWNER. |
| `inv_personal_todo_no_assignee` | Personal todos (projectId == None) must never have an assignee. |
| `inv_project_todo_exists` | Every project todo must reference an existing project (cascade delete holds). |
| `inv_assignee_is_project_member` | Every assigned user on a project todo must currently be a member of that project. |

## 2. Operations & Decision Outcomes (OpenAPI `operationId` 別ルール)

| Method & Path | `operationId` | Outcomes (HTTP Status & Code) | Notes |
| --- | --- | --- | --- |
| `PUT /api/user/settings` | `updateUserSettings` | `200 OK` | - |
| `POST /api/projects` | `createProject` | `201 CREATED` | - |
| `DELETE /api/projects/{projectId}` | `deleteProject` | `204 DELETED`<br>`403 PROJECT_FORBIDDEN`<br>`404 PROJECT_NOT_FOUND` | - |
| `POST /api/projects/{projectId}/members` | `addProjectMember` | `201 ADDED`<br>`403 PROJECT_FORBIDDEN`<br>`404 PROJECT_NOT_FOUND`<br>`409 MEMBER_ALREADY_EXISTS` | - |
| `DELETE /api/projects/{projectId}/members/{userId}` | `removeProjectMember` | `204 REMOVED`<br>`403 PROJECT_FORBIDDEN`<br>`404 MEMBER_NOT_FOUND`<br>`404 PROJECT_NOT_FOUND`<br>`409 LAST_PROJECT_OWNER`<br>`409 MEMBER_HAS_ASSIGNED_TODOS` | Note: Rejects removal with 409 if the target user is still assigned to any Todo in the project, preserving inv_assignee_is_project_member. |
| `POST /api/todos` | `createTodo` | `201 CREATED`<br>`201 IDEMPOTENCY_REPLAY`<br>`400 ACTIVE_LIMIT_EXCEEDED`<br>`400 INVALID_ASSIGNEE`<br>`404 PROJECT_NOT_FOUND`<br>`409 IDEMPOTENCY_CONFLICT` | Combines idempotency (24h TTL + fingerprint), project membership, assignee validation, and personal active-todo limit in one atomic spec. |
| `PUT /api/todos/{id}` | `updateTodo` | `200 UPDATED`<br>`400 ACTIVE_LIMIT_EXCEEDED`<br>`400 INVALID_ASSIGNEE`<br>`404 TODO_NOT_FOUND` | - |
| `PATCH /api/todos/{id}` | `patchTodo` | `200 PATCHED`<br>`400 ACTIVE_LIMIT_EXCEEDED`<br>`400 INVALID_ASSIGNEE`<br>`404 TODO_NOT_FOUND` | - |
| `DELETE /api/todos/{id}` | `deleteTodo` | `204 DELETED`<br>`404 TODO_NOT_FOUND` | - |

## 3. Verified Business Scenarios (検証済みトレースから自動生成したシーケンス図)

以下のシーケンス図は手書きではなく、`quint test --out-itf` の検証済み実行トレースから自動生成されています。

### `lastOwnerProtectionTest`

Last owner cannot leave; once another owner is added, original owner can leave.

```mermaid
sequenceDiagram
  actor Client
  participant API as Todo API
  Client->>API: createProject()
  API-->>Client: 201 CREATED (project #1 created, +alice:OWNER in project #1)
  Client->>API: removeProjectMember()
  API--xClient: 409 LAST_PROJECT_OWNER
  Client->>API: addProjectMember()
  API-->>Client: 201 ADDED (+bob:OWNER in project #1)
  Client->>API: removeProjectMember()
  API-->>Client: 204 REMOVED (-alice:OWNER from project #1)
```

### `removeAssignedMemberBlockedTest`

Removing an assigned member is blocked with 409 until their todos are unassigned.

```mermaid
sequenceDiagram
  actor Client
  participant API as Todo API
  Client->>API: createProject()
  API-->>Client: 201 CREATED (project #1 created, +alice:OWNER in project #1)
  Client->>API: addProjectMember()
  API-->>Client: 201 ADDED (+bob:MEMBER in project #1)
  Client->>API: createTodo()
  API-->>Client: 201 CREATED (todo #1 (project #1, assignee=bob))
  Client->>API: removeProjectMember()
  API--xClient: 409 MEMBER_HAS_ASSIGNED_TODOS
  Client->>API: updateTodo()
  API-->>Client: 200 UPDATED (todo #1 assignee: bob -> unassigned)
  Client->>API: removeProjectMember()
  API-->>Client: 204 REMOVED (-bob:MEMBER from project #1)
```

### `idempotencyLifecycleTest`

Idempotency replays within 24h, conflicts on different payload, and expires after 24h.

```mermaid
sequenceDiagram
  actor Client
  participant API as Todo API
  Client->>API: createTodo()
  API-->>Client: 201 CREATED (todo #1 (personal, assignee=unassigned))
  Client->>API: createTodo()
  API-->>Client: 201 IDEMPOTENCY_REPLAY
  Client->>API: createTodo()
  API--xClient: 409 IDEMPOTENCY_CONFLICT
  Note over Client,API: +24h elapsed (Idempotency TTL window)
  Client->>API: createTodo()
  API-->>Client: 201 CREATED (todo #2 (personal, assignee=unassigned))
```

### `activeTodoLimitTest`

Active personal todo limit blocks creation and reopening, but exempts project todos.

```mermaid
sequenceDiagram
  actor Client
  participant API as Todo API
  Client->>API: updateUserSettings()
  API-->>Client: 200 OK (alice.maxActiveTodos=1)
  Client->>API: createTodo()
  API-->>Client: 201 CREATED (todo #1 (personal, assignee=unassigned))
  Client->>API: createTodo()
  API--xClient: 400 ACTIVE_LIMIT_EXCEEDED
  Client->>API: createProject()
  API-->>Client: 201 CREATED (project #1 created, +alice:OWNER in project #1)
  Client->>API: createTodo()
  API-->>Client: 201 CREATED (todo #2 (project #1, assignee=unassigned))
```
