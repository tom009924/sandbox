// Formal behavioral specification supplementing docs/openapi.yaml.
// Covers stateful business logic, cross-entity invariants, authorization,
// active-todo limits, project membership, and idempotency without DMN.
module todo_spec {
  // ---------------------------------------------------------------------------
  // Domain Types
  // ---------------------------------------------------------------------------
  type UserId = str
  type ProjectId = int
  type TodoId = int
  type IdempotencyKey = str

  type OptInt = SomeInt(int) | NoneInt
  type OptUser = SomeUser(UserId) | NoneUser

  type ProjectRole = OWNER | MEMBER

  type UserSettings = {
    maxActiveTodos: OptInt,
  }

  type ProjectMember = {
    userId: UserId,
    role: ProjectRole,
  }

  type Todo = {
    id: TodoId,
    ownerId: UserId,
    projectId: OptInt,
    assigneeId: OptUser,
    completed: bool,
    payloadHash: int,
  }

  type IdempotencyRecord = {
    fingerprint: int,
    todoId: TodoId,
    expiresAt: int,
  }

  type OperationResult = {
    operation: str,
    httpStatus: int,
    code: str,
  }

  // ---------------------------------------------------------------------------
  // Constants (small finite domain for fast model checking & simulation)
  // ---------------------------------------------------------------------------
  pure val USERS: Set[UserId] = Set("alice", "bob", "charlie")
  pure val KEYS: Set[IdempotencyKey] = Set("key-1", "key-2")
  pure val TTL_HOURS: int = 24

  // ---------------------------------------------------------------------------
  // State Variables (Abstract DB + Clock + Last API Outcome)
  // ---------------------------------------------------------------------------
  var now: int
  var nextProjectId: int
  var nextTodoId: int
  var userSettings: UserId -> UserSettings
  var projects: Set[ProjectId]
  var projectMembers: ProjectId -> Set[ProjectMember]
  var todos: TodoId -> Todo
  var idempotencyRecords: (UserId, IdempotencyKey) -> IdempotencyRecord
  var lastResult: OperationResult

  // ---------------------------------------------------------------------------
  // Pure Helpers
  // ---------------------------------------------------------------------------
  pure def membersOf(
    allMembers: ProjectId -> Set[ProjectMember],
    pid: ProjectId
  ): Set[ProjectMember] =
    if (pid.in(allMembers.keys())) allMembers.get(pid) else Set()

  pure def isProjectMember(
    allMembers: ProjectId -> Set[ProjectMember],
    pid: ProjectId,
    uid: UserId
  ): bool =
    membersOf(allMembers, pid).exists(m => m.userId == uid)

  pure def isProjectOwner(
    allMembers: ProjectId -> Set[ProjectMember],
    pid: ProjectId,
    uid: UserId
  ): bool =
    membersOf(allMembers, pid).exists(m => m.userId == uid and m.role == OWNER)

  pure def ownerCount(
    allMembers: ProjectId -> Set[ProjectMember],
    pid: ProjectId
  ): int =
    membersOf(allMembers, pid).filter(m => m.role == OWNER).size()

  pure def hasAssignedTodosInProject(
    allTodos: TodoId -> Todo,
    pid: ProjectId,
    uid: UserId
  ): bool =
    allTodos.keys().exists(tid => {
      val t = allTodos.get(tid)
      t.projectId == SomeInt(pid) and t.assigneeId == SomeUser(uid)
    })

  pure def activePersonalTodoCount(
    allTodos: TodoId -> Todo,
    uid: UserId
  ): int =
    allTodos.keys().filter(tid => {
      val t = allTodos.get(tid)
      t.ownerId == uid and t.projectId == NoneInt and not(t.completed)
    }).size()

  pure def canAccessTodo(
    allMembers: ProjectId -> Set[ProjectMember],
    t: Todo,
    uid: UserId
  ): bool =
    match t.projectId {
      | SomeInt(pid) => isProjectMember(allMembers, pid, uid)
      | NoneInt => t.ownerId == uid
    }

  pure def isAssigneeValid(
    allMembers: ProjectId -> Set[ProjectMember],
    pid: OptInt,
    assignee: OptUser
  ): bool =
    match assignee {
      | NoneUser => true
      | SomeUser(auid) =>
        match pid {
          | NoneInt => false
          | SomeInt(p) => isProjectMember(allMembers, p, auid)
        }
    }

  pure def exceedsActiveLimit(
    settings: UserId -> UserSettings,
    allTodos: TodoId -> Todo,
    uid: UserId,
    pid: OptInt,
    currentCompleted: bool,
    targetCompleted: bool
  ): bool =
    if (pid != NoneInt) false
    else if (targetCompleted) false
    else if (not(currentCompleted)) false
    else {
      match settings.get(uid).maxActiveTodos {
        | NoneInt => false
        | SomeInt(limit) => activePersonalTodoCount(allTodos, uid) >= limit
      }
    }

  // Computes a canonical request fingerprint including assigneeId.
  pure def computeFingerprint(
    pid: OptInt,
    assignee: OptUser,
    completed: bool,
    payloadHash: int
  ): int = {
    val pidCode = match pid { | SomeInt(p) => p + 1 | NoneInt => 0 }
    val assigneeCode = match assignee {
      | NoneUser => 0
      | SomeUser(u) => if (u == "alice") 1 else if (u == "bob") 2 else 3
    }
    val compCode = if (completed) 1 else 0
    payloadHash * 1000 + pidCode * 100 + assigneeCode * 10 + compCode
  }

  // ---------------------------------------------------------------------------
  // Initialization
  // ---------------------------------------------------------------------------
  action init = all {
    now' = 0,
    nextProjectId' = 1,
    nextTodoId' = 1,
    userSettings' = USERS.mapBy(_ => { maxActiveTodos: NoneInt }),
    projects' = Set(),
    projectMembers' = Map(),
    todos' = Map(),
    idempotencyRecords' = Map(),
    lastResult' = { operation: "init", httpStatus: 0, code: "INIT" },
  }

  // Helper for no-op state transition with an error/status outcome
  action reject(op: str, status: int, code: str): bool = all {
    now' = now,
    nextProjectId' = nextProjectId,
    nextTodoId' = nextTodoId,
    userSettings' = userSettings,
    projects' = projects,
    projectMembers' = projectMembers,
    todos' = todos,
    idempotencyRecords' = idempotencyRecords,
    lastResult' = { operation: op, httpStatus: status, code: code },
  }

  // ---------------------------------------------------------------------------
  // OpenAPI Operations (1-to-1 with operationId)
  // ---------------------------------------------------------------------------

  // PUT /api/user/settings (operationId: updateUserSettings)
  action updateUserSettings(actor: UserId, maxActive: OptInt): bool = all {
    now' = now,
    nextProjectId' = nextProjectId,
    nextTodoId' = nextTodoId,
    userSettings' = userSettings.put(actor, { maxActiveTodos: maxActive }),
    projects' = projects,
    projectMembers' = projectMembers,
    todos' = todos,
    idempotencyRecords' = idempotencyRecords,
    lastResult' = { operation: "updateUserSettings", httpStatus: 200, code: "OK" },
  }

  // POST /api/projects (operationId: createProject)
  action createProject(actor: UserId): bool = {
    val pid = nextProjectId
    all {
      now' = now,
      nextProjectId' = nextProjectId + 1,
      nextTodoId' = nextTodoId,
      userSettings' = userSettings,
      projects' = projects.union(Set(pid)),
      projectMembers' = projectMembers.put(pid, Set({ userId: actor, role: OWNER })),
      todos' = todos,
      idempotencyRecords' = idempotencyRecords,
      lastResult' = { operation: "createProject", httpStatus: 201, code: "CREATED" },
    }
  }

  // DELETE /api/projects/{projectId} (operationId: deleteProject)
  action deleteProject(actor: UserId, pid: ProjectId): bool =
    if (not(pid.in(projects)) or not(isProjectMember(projectMembers, pid, actor)))
      reject("deleteProject", 404, "PROJECT_NOT_FOUND")
    else if (not(isProjectOwner(projectMembers, pid, actor)))
      reject("deleteProject", 403, "PROJECT_FORBIDDEN")
    else {
      val remainingTodoIds = todos.keys().filter(tid => todos.get(tid).projectId != SomeInt(pid))
      all {
        now' = now,
        nextProjectId' = nextProjectId,
        nextTodoId' = nextTodoId,
        userSettings' = userSettings,
        projects' = projects.exclude(Set(pid)),
        projectMembers' = projectMembers.put(pid, Set()),
        todos' = remainingTodoIds.mapBy(tid => todos.get(tid)),
        idempotencyRecords' = idempotencyRecords,
        lastResult' = { operation: "deleteProject", httpStatus: 204, code: "DELETED" },
      }
    }

  // POST /api/projects/{projectId}/members (operationId: addProjectMember)
  action addProjectMember(
    actor: UserId,
    pid: ProjectId,
    target: UserId,
    role: ProjectRole
  ): bool =
    if (not(pid.in(projects)) or not(isProjectMember(projectMembers, pid, actor)))
      reject("addProjectMember", 404, "PROJECT_NOT_FOUND")
    else if (not(isProjectOwner(projectMembers, pid, actor)))
      reject("addProjectMember", 403, "PROJECT_FORBIDDEN")
    else if (isProjectMember(projectMembers, pid, target))
      reject("addProjectMember", 409, "MEMBER_ALREADY_EXISTS")
    else all {
      now' = now,
      nextProjectId' = nextProjectId,
      nextTodoId' = nextTodoId,
      userSettings' = userSettings,
      projects' = projects,
      projectMembers' = projectMembers.put(
        pid,
        membersOf(projectMembers, pid).union(Set({ userId: target, role: role }))
      ),
      todos' = todos,
      idempotencyRecords' = idempotencyRecords,
      lastResult' = { operation: "addProjectMember", httpStatus: 201, code: "ADDED" },
    }

  // DELETE /api/projects/{projectId}/members/{userId} (operationId: removeProjectMember)
  // Note: Rejects removal with 409 if the target user is still assigned to any
  // Todo in the project, preserving inv_assignee_is_project_member.
  action removeProjectMember(actor: UserId, pid: ProjectId, target: UserId): bool =
    if (not(pid.in(projects)) or not(isProjectMember(projectMembers, pid, actor)))
      reject("removeProjectMember", 404, "PROJECT_NOT_FOUND")
    else if (actor != target and not(isProjectOwner(projectMembers, pid, actor)))
      reject("removeProjectMember", 403, "PROJECT_FORBIDDEN")
    else if (not(isProjectMember(projectMembers, pid, target)))
      reject("removeProjectMember", 404, "MEMBER_NOT_FOUND")
    else if (isProjectOwner(projectMembers, pid, target) and ownerCount(projectMembers, pid) <= 1)
      reject("removeProjectMember", 409, "LAST_PROJECT_OWNER")
    else if (hasAssignedTodosInProject(todos, pid, target))
      reject("removeProjectMember", 409, "MEMBER_HAS_ASSIGNED_TODOS")
    else {
      val updatedMembers = membersOf(projectMembers, pid).filter(m => m.userId != target)
      all {
        now' = now,
        nextProjectId' = nextProjectId,
        nextTodoId' = nextTodoId,
        userSettings' = userSettings,
        projects' = projects,
        projectMembers' = projectMembers.put(pid, updatedMembers),
        todos' = todos,
        idempotencyRecords' = idempotencyRecords,
        lastResult' = { operation: "removeProjectMember", httpStatus: 204, code: "REMOVED" },
      }
    }

  // POST /api/todos (operationId: createTodo)
  // Combines idempotency (24h TTL + fingerprint), project membership,
  // assignee validation, and personal active-todo limit in one atomic spec.
  action createTodo(
    actor: UserId,
    key: IdempotencyKey,
    pid: OptInt,
    assignee: OptUser,
    completed: bool,
    payloadHash: int
  ): bool = {
    val fp = computeFingerprint(pid, assignee, completed, payloadHash)
    val k = (actor, key)
    val hasActiveRecord = k.in(idempotencyRecords.keys()) and idempotencyRecords.get(k).expiresAt > now
    if (hasActiveRecord and idempotencyRecords.get(k).fingerprint == fp)
      reject("createTodo", 201, "IDEMPOTENCY_REPLAY")
    else if (hasActiveRecord and idempotencyRecords.get(k).fingerprint != fp)
      reject("createTodo", 409, "IDEMPOTENCY_CONFLICT")
    else {
      val projectAuthorized = match pid {
        | NoneInt => true
        | SomeInt(p) => p.in(projects) and isProjectMember(projectMembers, p, actor)
      }
      if (not(projectAuthorized))
        reject("createTodo", 404, "PROJECT_NOT_FOUND")
      else if (not(isAssigneeValid(projectMembers, pid, assignee)))
        reject("createTodo", 400, "INVALID_ASSIGNEE")
      else if (exceedsActiveLimit(userSettings, todos, actor, pid, true, completed))
        reject("createTodo", 400, "ACTIVE_LIMIT_EXCEEDED")
      else {
        val tid = nextTodoId
        val newTodo: Todo = {
          id: tid,
          ownerId: actor,
          projectId: pid,
          assigneeId: assignee,
          completed: completed,
          payloadHash: payloadHash,
        }
        val newRec: IdempotencyRecord = {
          fingerprint: fp,
          todoId: tid,
          expiresAt: now + TTL_HOURS,
        }
        all {
          now' = now,
          nextProjectId' = nextProjectId,
          nextTodoId' = nextTodoId + 1,
          userSettings' = userSettings,
          projects' = projects,
          projectMembers' = projectMembers,
          todos' = todos.put(tid, newTodo),
          idempotencyRecords' = idempotencyRecords.put(k, newRec),
          lastResult' = { operation: "createTodo", httpStatus: 201, code: "CREATED" },
        }
      }
    }
  }

  // PUT /api/todos/{id} (operationId: updateTodo)
  action updateTodo(
    actor: UserId,
    tid: TodoId,
    assignee: OptUser,
    completed: bool,
    payloadHash: int
  ): bool =
    if (not(tid.in(todos.keys())) or not(canAccessTodo(projectMembers, todos.get(tid), actor)))
      reject("updateTodo", 404, "TODO_NOT_FOUND")
    else {
      val cur = todos.get(tid)
      if (not(isAssigneeValid(projectMembers, cur.projectId, assignee)))
        reject("updateTodo", 400, "INVALID_ASSIGNEE")
      else if (exceedsActiveLimit(userSettings, todos, actor, cur.projectId, cur.completed, completed))
        reject("updateTodo", 400, "ACTIVE_LIMIT_EXCEEDED")
      else all {
        now' = now,
        nextProjectId' = nextProjectId,
        nextTodoId' = nextTodoId,
        userSettings' = userSettings,
        projects' = projects,
        projectMembers' = projectMembers,
        todos' = todos.put(tid, { ...cur, assigneeId: assignee, completed: completed, payloadHash: payloadHash }),
        idempotencyRecords' = idempotencyRecords,
        lastResult' = { operation: "updateTodo", httpStatus: 200, code: "UPDATED" },
      }
    }

  // PATCH /api/todos/{id} (operationId: patchTodo)
  action patchTodo(
    actor: UserId,
    tid: TodoId,
    newAssignee: OptUser,
    hasCompleted: bool,
    completedVal: bool
  ): bool =
    if (not(tid.in(todos.keys())) or not(canAccessTodo(projectMembers, todos.get(tid), actor)))
      reject("patchTodo", 404, "TODO_NOT_FOUND")
    else {
      val cur = todos.get(tid)
      val effectiveAssignee = match newAssignee {
        | NoneUser => cur.assigneeId
        | SomeUser(_) => newAssignee
      }
      val effectiveCompleted = if (hasCompleted) completedVal else cur.completed
      if (newAssignee != NoneUser and not(isAssigneeValid(projectMembers, cur.projectId, newAssignee)))
        reject("patchTodo", 400, "INVALID_ASSIGNEE")
      else if (exceedsActiveLimit(userSettings, todos, actor, cur.projectId, cur.completed, effectiveCompleted))
        reject("patchTodo", 400, "ACTIVE_LIMIT_EXCEEDED")
      else all {
        now' = now,
        nextProjectId' = nextProjectId,
        nextTodoId' = nextTodoId,
        userSettings' = userSettings,
        projects' = projects,
        projectMembers' = projectMembers,
        todos' = todos.put(tid, { ...cur, assigneeId: effectiveAssignee, completed: effectiveCompleted }),
        idempotencyRecords' = idempotencyRecords,
        lastResult' = { operation: "patchTodo", httpStatus: 200, code: "PATCHED" },
      }
    }

  // DELETE /api/todos/{id} (operationId: deleteTodo)
  action deleteTodo(actor: UserId, tid: TodoId): bool =
    if (not(tid.in(todos.keys())) or not(canAccessTodo(projectMembers, todos.get(tid), actor)))
      reject("deleteTodo", 404, "TODO_NOT_FOUND")
    else {
      val remaining = todos.keys().exclude(Set(tid))
      all {
        now' = now,
        nextProjectId' = nextProjectId,
        nextTodoId' = nextTodoId,
        userSettings' = userSettings,
        projects' = projects,
        projectMembers' = projectMembers,
        todos' = remaining.mapBy(id => todos.get(id)),
        idempotencyRecords' = idempotencyRecords,
        lastResult' = { operation: "deleteTodo", httpStatus: 204, code: "DELETED" },
      }
    }

  // Time progression (models 24h Idempotency-Key expiration)
  action advanceTime(hours: int): bool = all {
    hours > 0,
    now' = now + hours,
    nextProjectId' = nextProjectId,
    nextTodoId' = nextTodoId,
    userSettings' = userSettings,
    projects' = projects,
    projectMembers' = projectMembers,
    todos' = todos,
    idempotencyRecords' = idempotencyRecords,
    lastResult' = { operation: "advanceTime", httpStatus: 0, code: "TICK" },
  }

  // ---------------------------------------------------------------------------
  // Nondeterministic Step (explores all valid/invalid API call interleavings)
  // ---------------------------------------------------------------------------
  action step = {
    nondet actor = oneOf(USERS)
    nondet target = oneOf(USERS)
    nondet key = oneOf(KEYS)
    nondet pid = oneOf(Set(1, 2))
    nondet tid = oneOf(Set(1, 2, 3))
    nondet role = oneOf(Set(OWNER, MEMBER))
    nondet completed = oneOf(Set(true, false))
    nondet payloadHash = oneOf(Set(1, 2))
    nondet maxActive = oneOf(Set(NoneInt, SomeInt(1), SomeInt(2)))
    nondet optPid = oneOf(Set(NoneInt, SomeInt(1), SomeInt(2)))
    nondet optAssignee = oneOf(Set(NoneUser, SomeUser("alice"), SomeUser("bob")))
    any {
      updateUserSettings(actor, maxActive),
      createProject(actor),
      deleteProject(actor, pid),
      addProjectMember(actor, pid, target, role),
      removeProjectMember(actor, pid, target),
      createTodo(actor, key, optPid, optAssignee, completed, payloadHash),
      updateTodo(actor, tid, optAssignee, completed, payloadHash),
      patchTodo(actor, tid, optAssignee, true, completed),
      deleteTodo(actor, tid),
      advanceTime(12),
    }
  }

  // ---------------------------------------------------------------------------
  // System-Wide Invariants
  // ---------------------------------------------------------------------------

  // Every existing project must always have at least one OWNER.
  val inv_project_has_owner: bool =
    projects.forall(pid => ownerCount(projectMembers, pid) >= 1)

  // Personal todos (projectId == None) must never have an assignee.
  val inv_personal_todo_no_assignee: bool =
    todos.keys().forall(tid => {
      val t = todos.get(tid)
      t.projectId == NoneInt implies t.assigneeId == NoneUser
    })

  // Every project todo must reference an existing project (cascade delete holds).
  val inv_project_todo_exists: bool =
    todos.keys().forall(tid =>
      match todos.get(tid).projectId {
        | NoneInt => true
        | SomeInt(pid) => pid.in(projects)
      }
    )

  // Every assigned user on a project todo must currently be a member of that project.
  val inv_assignee_is_project_member: bool =
    todos.keys().forall(tid => {
      val t = todos.get(tid)
      match t.assigneeId {
        | NoneUser => true
        | SomeUser(auid) =>
          match t.projectId {
            | NoneInt => false
            | SomeInt(pid) => isProjectMember(projectMembers, pid, auid)
          }
      }
    })

  val allInvariants: bool = and {
    inv_project_has_owner,
    inv_personal_todo_no_assignee,
    inv_project_todo_exists,
    inv_assignee_is_project_member,
  }

  // ---------------------------------------------------------------------------
  // Executable Specification Tests (quint test)
  // ---------------------------------------------------------------------------

  // Last owner cannot leave; once another owner is added, original owner can leave.
  run lastOwnerProtectionTest =
    init
      .then(createProject("alice"))
      .then(removeProjectMember("alice", 1, "alice"))
      .then(all { assert(lastResult.httpStatus == 409 and lastResult.code == "LAST_PROJECT_OWNER"), advanceTime(1) })
      .then(addProjectMember("alice", 1, "bob", OWNER))
      .then(removeProjectMember("alice", 1, "alice"))
      .then(all { assert(lastResult.httpStatus == 204 and inv_project_has_owner), advanceTime(1) })

  // Removing an assigned member is blocked with 409 until their todos are unassigned.
  run removeAssignedMemberBlockedTest =
    init
      .then(createProject("alice"))
      .then(addProjectMember("alice", 1, "bob", MEMBER))
      .then(createTodo("alice", "key-1", SomeInt(1), SomeUser("bob"), false, 1))
      .then(all { assert(lastResult.httpStatus == 201 and todos.get(1).assigneeId == SomeUser("bob")), advanceTime(1) })
      .then(removeProjectMember("alice", 1, "bob"))
      .then(all { assert(lastResult.httpStatus == 409 and lastResult.code == "MEMBER_HAS_ASSIGNED_TODOS"), advanceTime(1) })
      .then(updateTodo("alice", 1, NoneUser, false, 1))
      .then(removeProjectMember("alice", 1, "bob"))
      .then(all { assert(lastResult.httpStatus == 204 and inv_assignee_is_project_member), advanceTime(1) })

  // Idempotency replays within 24h, conflicts on different payload, and expires after 24h.
  run idempotencyLifecycleTest =
    init
      .then(createTodo("alice", "key-1", NoneInt, NoneUser, false, 1))
      .then(all { assert(lastResult.httpStatus == 201 and lastResult.code == "CREATED"), advanceTime(1) })
      .then(createTodo("alice", "key-1", NoneInt, NoneUser, false, 1))
      .then(all { assert(lastResult.httpStatus == 201 and lastResult.code == "IDEMPOTENCY_REPLAY" and todos.keys().size() == 1), advanceTime(1) })
      .then(createTodo("alice", "key-1", NoneInt, NoneUser, false, 2))
      .then(all { assert(lastResult.httpStatus == 409 and lastResult.code == "IDEMPOTENCY_CONFLICT"), advanceTime(24) })
      .then(createTodo("alice", "key-1", NoneInt, NoneUser, false, 2))
      .then(all { assert(lastResult.httpStatus == 201 and lastResult.code == "CREATED" and todos.keys().size() == 2), advanceTime(1) })

  // Active personal todo limit blocks creation and reopening, but exempts project todos.
  run activeTodoLimitTest =
    init
      .then(updateUserSettings("alice", SomeInt(1)))
      .then(createTodo("alice", "key-1", NoneInt, NoneUser, false, 1))
      .then(all { assert(lastResult.httpStatus == 201), advanceTime(1) })
      .then(createTodo("alice", "key-2", NoneInt, NoneUser, false, 2))
      .then(all { assert(lastResult.httpStatus == 400 and lastResult.code == "ACTIVE_LIMIT_EXCEEDED"), advanceTime(1) })
      .then(createProject("alice"))
      .then(createTodo("alice", "key-2", SomeInt(1), NoneUser, false, 2))
      .then(all { assert(lastResult.httpStatus == 201 and lastResult.code == "CREATED"), advanceTime(1) })
}
