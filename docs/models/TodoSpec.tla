------------------------------ MODULE TodoSpec ------------------------------
\* Formal behavioral specification supplementing docs/openapi.yaml in TLA+.
\* Exhaustively model-checked with TLC (100% JVM / Gradle, no Node.js required).
\* Covers:
\*   - Project lifecycle & cascade deletion (createProject, deleteProject)
\*   - Project membership, RBAC, last-owner protection, and assigned-member guard
\*   - Personal active-todo limit & project-todo exemption (updateUserSettings)
\*   - Todo CRUD & assignee membership rules (createTodo, updateTodo, deleteTodo)
\*   - 24h Idempotency-Key replay, fingerprint conflict (409), and TTL expiration

EXTENDS Naturals, FiniteSets

CONSTANTS
    Users,        \* e.g. {"alice", "bob"}
    Keys,         \* e.g. {"k1"}
    Payloads,     \* e.g. {1}
    MaxProjects,  \* e.g. 1
    MaxTodos,     \* e.g. 2
    TtlHours      \* e.g. 24

\* Typed sentinels (TLC requires comparable values within a set/function range)
NO_INT == 0
NO_USER == "NONE"
OWNER == "OWNER"
MEMBER == "MEMBER"

VARIABLES
    now,                 \* Clock in hours: 0 or TtlHours
    nextProjectId,       \* Next project ID (1..MaxProjects+1)
    nextTodoId,          \* Next todo ID (1..MaxTodos+1)
    maxActiveTodos,      \* [Users -> {NO_INT, 1}] (0 means unlimited)
    projects,            \* Subset of 1..MaxProjects
    projectMembers,      \* [1..MaxProjects -> SUBSET [userId: Users, role: {OWNER, MEMBER}]]
    todos,               \* Partial function: active TodoIds -> TodoRecord
    idempotencyRecords,  \* Partial function: (Users \X Keys) -> IdemRecord
    lastResult           \* Structured invocation + outcome record for MBT replay & diagrams

vars == <<
    now, nextProjectId, nextTodoId, maxActiveTodos,
    projects, projectMembers, todos, idempotencyRecords, lastResult
>>

\* Excludes lastResult from state deduplication so TLC exhaustively checks
\* all distinct DB states without multiplying by invocation/error outcomes.
StateView == <<
    now, nextProjectId, nextTodoId, maxActiveTodos,
    projects, projectMembers, todos, idempotencyRecords
>>

ProjectIds == 1..MaxProjects
TodoIds == 1..MaxTodos
OptProjectIds == ProjectIds \cup {NO_INT}
OptUsers == Users \cup {NO_USER}

\* ---------------------------------------------------------------------------
\* Helper Operators
\* ---------------------------------------------------------------------------
MembersOf(pid) == projectMembers[pid]

IsProjectMember(pid, uid) ==
    \E m \in MembersOf(pid) : m.userId = uid

IsProjectOwner(pid, uid) ==
    \E m \in MembersOf(pid) : m.userId = uid /\ m.role = OWNER

OwnerCount(pid) ==
    Cardinality({ m \in MembersOf(pid) : m.role = OWNER })

HasAssignedTodosInProject(pid, uid) ==
    \E tid \in DOMAIN todos :
        todos[tid].projectId = pid /\
        todos[tid].assigneeId = uid

ActivePersonalTodoCount(uid) ==
    Cardinality({
        tid \in DOMAIN todos :
            todos[tid].ownerId = uid /\
            todos[tid].projectId = NO_INT /\
            ~todos[tid].completed
    })

CanAccessTodo(tid, uid) ==
    /\ tid \in DOMAIN todos
    /\ IF todos[tid].projectId = NO_INT
       THEN todos[tid].ownerId = uid
       ELSE IsProjectMember(todos[tid].projectId, uid)

IsAssigneeValid(pid, assignee) ==
    IF assignee = NO_USER THEN TRUE
    ELSE IF pid = NO_INT THEN FALSE
    ELSE IsProjectMember(pid, assignee)

ExceedsActiveLimit(uid, pid, currentCompleted, targetCompleted) ==
    IF pid /= NO_INT \/ targetCompleted \/ ~currentCompleted THEN FALSE
    ELSE IF maxActiveTodos[uid] = NO_INT THEN FALSE
    ELSE ActivePersonalTodoCount(uid) >= maxActiveTodos[uid]

Fingerprint(pid, assignee, completed, payloadHash) ==
    [projectId |-> pid, assigneeId |-> assignee, completed |-> completed, payloadHash |-> payloadHash]

Outcome(op, actor, target, pid, tid, role, key, assignee, completed, payload, limit, status, code) ==
    [
        operation |-> op,
        actor |-> actor,
        target |-> target,
        pid |-> pid,
        tid |-> tid,
        role |-> role,
        key |-> key,
        assignee |-> assignee,
        completed |-> completed,
        payload |-> payload,
        limit |-> limit,
        httpStatus |-> status,
        code |-> code
    ]

RejectWith(res) ==
    /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, todos, idempotencyRecords>>
    /\ lastResult' = res

MapPut(f, k, v) ==
    [x \in (DOMAIN f) \cup {k} |-> IF x = k THEN v ELSE f[x]]

MapRemove(f, k) ==
    [x \in (DOMAIN f) \ {k} |-> f[x]]

\* ---------------------------------------------------------------------------
\* Initialization
\* ---------------------------------------------------------------------------
Init ==
    /\ now = 0
    /\ nextProjectId = 1
    /\ nextTodoId = 1
    /\ maxActiveTodos = [u \in Users |-> NO_INT]
    /\ projects = {}
    /\ projectMembers = [p \in ProjectIds |-> {}]
    /\ todos = [x \in {} |-> {}]
    /\ idempotencyRecords = [x \in {} |-> {}]
    /\ lastResult = Outcome("init", NO_USER, NO_USER, NO_INT, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 0, "INIT")

\* ---------------------------------------------------------------------------
\* OpenAPI Operations (1-to-1 with operationId)
\* ---------------------------------------------------------------------------

\* PUT /api/user/settings (operationId: updateUserSettings)
UpdateUserSettings(actor, limit) ==
    /\ maxActiveTodos' = [maxActiveTodos EXCEPT ![actor] = limit]
    /\ lastResult' = Outcome("updateUserSettings", actor, NO_USER, NO_INT, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, limit, 200, "OK")
    /\ UNCHANGED <<now, nextProjectId, nextTodoId, projects, projectMembers, todos, idempotencyRecords>>

\* POST /api/projects (operationId: createProject)
CreateProject(actor) ==
    /\ nextProjectId <= MaxProjects
    /\ LET pid == nextProjectId IN
       /\ nextProjectId' = nextProjectId + 1
       /\ projects' = projects \cup {pid}
       /\ projectMembers' = [projectMembers EXCEPT ![pid] = {[userId |-> actor, role |-> OWNER]}]
       /\ lastResult' = Outcome("createProject", actor, NO_USER, pid, NO_INT, OWNER, NO_USER, NO_USER, FALSE, 0, NO_INT, 201, "CREATED")
       /\ UNCHANGED <<now, nextTodoId, maxActiveTodos, todos, idempotencyRecords>>

\* DELETE /api/projects/{projectId} (operationId: deleteProject)
DeleteProject(actor, pid) ==
    IF pid \notin projects \/ ~IsProjectMember(pid, actor) THEN
        RejectWith(Outcome("deleteProject", actor, NO_USER, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 404, "PROJECT_NOT_FOUND"))
    ELSE IF ~IsProjectOwner(pid, actor) THEN
        RejectWith(Outcome("deleteProject", actor, NO_USER, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 403, "PROJECT_FORBIDDEN"))
    ELSE
        /\ projects' = projects \ {pid}
        /\ projectMembers' = [projectMembers EXCEPT ![pid] = {}]
        /\ todos' = [tid \in { t \in DOMAIN todos : todos[t].projectId /= pid } |-> todos[tid]]
        /\ lastResult' = Outcome("deleteProject", actor, NO_USER, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 204, "DELETED")
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, idempotencyRecords>>

\* POST /api/projects/{projectId}/members (operationId: addProjectMember)
AddProjectMember(actor, pid, target, role) ==
    IF pid \notin projects \/ ~IsProjectMember(pid, actor) THEN
        RejectWith(Outcome("addProjectMember", actor, target, pid, NO_INT, role, NO_USER, NO_USER, FALSE, 0, NO_INT, 404, "PROJECT_NOT_FOUND"))
    ELSE IF ~IsProjectOwner(pid, actor) THEN
        RejectWith(Outcome("addProjectMember", actor, target, pid, NO_INT, role, NO_USER, NO_USER, FALSE, 0, NO_INT, 403, "PROJECT_FORBIDDEN"))
    ELSE IF IsProjectMember(pid, target) THEN
        RejectWith(Outcome("addProjectMember", actor, target, pid, NO_INT, role, NO_USER, NO_USER, FALSE, 0, NO_INT, 409, "MEMBER_ALREADY_EXISTS"))
    ELSE
        /\ projectMembers' = [projectMembers EXCEPT ![pid] = @ \cup {[userId |-> target, role |-> role]}]
        /\ lastResult' = Outcome("addProjectMember", actor, target, pid, NO_INT, role, NO_USER, NO_USER, FALSE, 0, NO_INT, 201, "ADDED")
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, todos, idempotencyRecords>>

\* DELETE /api/projects/{projectId}/members/{userId} (operationId: removeProjectMember)
\* Rejects removal with 409 if the target user is the last owner or still assigned to any Todo in the project.
RemoveProjectMember(actor, pid, target) ==
    IF pid \notin projects \/ ~IsProjectMember(pid, actor) THEN
        RejectWith(Outcome("removeProjectMember", actor, target, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 404, "PROJECT_NOT_FOUND"))
    ELSE IF actor /= target /\ ~IsProjectOwner(pid, actor) THEN
        RejectWith(Outcome("removeProjectMember", actor, target, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 403, "PROJECT_FORBIDDEN"))
    ELSE IF ~IsProjectMember(pid, target) THEN
        RejectWith(Outcome("removeProjectMember", actor, target, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 404, "MEMBER_NOT_FOUND"))
    ELSE IF IsProjectOwner(pid, target) /\ OwnerCount(pid) <= 1 THEN
        RejectWith(Outcome("removeProjectMember", actor, target, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 409, "LAST_PROJECT_OWNER"))
    ELSE IF HasAssignedTodosInProject(pid, target) THEN
        RejectWith(Outcome("removeProjectMember", actor, target, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 409, "MEMBER_HAS_ASSIGNED_TODOS"))
    ELSE
        /\ projectMembers' = [projectMembers EXCEPT ![pid] = { m \in @ : m.userId /= target }]
        /\ lastResult' = Outcome("removeProjectMember", actor, target, pid, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 204, "REMOVED")
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, todos, idempotencyRecords>>

\* POST /api/todos (operationId: createTodo)
\* Combines 24h idempotency (replay/conflict), project membership, assignee validation, and personal active-todo limit.
CreateTodo(actor, key, pid, assignee, completed, payloadHash) ==
    LET fp == Fingerprint(pid, assignee, completed, payloadHash)
        k == <<actor, key>>
        hasActive == k \in DOMAIN idempotencyRecords /\ idempotencyRecords[k].expiresAt > now
    IN
    IF hasActive /\ idempotencyRecords[k].fingerprint = fp THEN
        RejectWith(Outcome("createTodo", actor, NO_USER, pid, idempotencyRecords[k].todoId, NO_USER, key, assignee, completed, payloadHash, NO_INT, 201, "IDEMPOTENCY_REPLAY"))
    ELSE IF hasActive /\ idempotencyRecords[k].fingerprint /= fp THEN
        RejectWith(Outcome("createTodo", actor, NO_USER, pid, NO_INT, NO_USER, key, assignee, completed, payloadHash, NO_INT, 409, "IDEMPOTENCY_CONFLICT"))
    ELSE IF pid /= NO_INT /\ (pid \notin projects \/ ~IsProjectMember(pid, actor)) THEN
        RejectWith(Outcome("createTodo", actor, NO_USER, pid, NO_INT, NO_USER, key, assignee, completed, payloadHash, NO_INT, 404, "PROJECT_NOT_FOUND"))
    ELSE IF ~IsAssigneeValid(pid, assignee) THEN
        RejectWith(Outcome("createTodo", actor, NO_USER, pid, NO_INT, NO_USER, key, assignee, completed, payloadHash, NO_INT, 400, "INVALID_ASSIGNEE"))
    ELSE IF ExceedsActiveLimit(actor, pid, TRUE, completed) THEN
        RejectWith(Outcome("createTodo", actor, NO_USER, pid, NO_INT, NO_USER, key, assignee, completed, payloadHash, NO_INT, 400, "ACTIVE_LIMIT_EXCEEDED"))
    ELSE
        /\ nextTodoId <= MaxTodos
        /\ LET tid == nextTodoId
               newTodo == [
                   id |-> tid,
                   ownerId |-> actor,
                   projectId |-> pid,
                   assigneeId |-> assignee,
                   completed |-> completed,
                   payloadHash |-> payloadHash
               ]
               newRec == [
                   fingerprint |-> fp,
                   todoId |-> tid,
                   expiresAt |-> now + TtlHours
               ]
           IN
           /\ nextTodoId' = nextTodoId + 1
           /\ todos' = MapPut(todos, tid, newTodo)
           /\ idempotencyRecords' = MapPut(idempotencyRecords, k, newRec)
           /\ lastResult' = Outcome("createTodo", actor, NO_USER, pid, tid, NO_USER, key, assignee, completed, payloadHash, NO_INT, 201, "CREATED")
           /\ UNCHANGED <<now, nextProjectId, maxActiveTodos, projects, projectMembers>>

\* PUT /api/todos/{id} (operationId: updateTodo)
UpdateTodo(actor, tid, assignee, completed, payloadHash) ==
    IF ~CanAccessTodo(tid, actor) THEN
        RejectWith(Outcome("updateTodo", actor, NO_USER, NO_INT, tid, NO_USER, NO_USER, assignee, completed, payloadHash, NO_INT, 404, "TODO_NOT_FOUND"))
    ELSE
        LET cur == todos[tid] IN
        IF ~IsAssigneeValid(cur.projectId, assignee) THEN
            RejectWith(Outcome("updateTodo", actor, NO_USER, cur.projectId, tid, NO_USER, NO_USER, assignee, completed, payloadHash, NO_INT, 400, "INVALID_ASSIGNEE"))
        ELSE IF ExceedsActiveLimit(actor, cur.projectId, cur.completed, completed) THEN
            RejectWith(Outcome("updateTodo", actor, NO_USER, cur.projectId, tid, NO_USER, NO_USER, assignee, completed, payloadHash, NO_INT, 400, "ACTIVE_LIMIT_EXCEEDED"))
        ELSE
            /\ todos' = [todos EXCEPT ![tid] = [
                   cur EXCEPT !.assigneeId = assignee, !.completed = completed, !.payloadHash = payloadHash
               ]]
            /\ lastResult' = Outcome("updateTodo", actor, NO_USER, cur.projectId, tid, NO_USER, NO_USER, assignee, completed, payloadHash, NO_INT, 200, "UPDATED")
            /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, idempotencyRecords>>

\* DELETE /api/todos/{id} (operationId: deleteTodo)
DeleteTodo(actor, tid) ==
    IF ~CanAccessTodo(tid, actor) THEN
        RejectWith(Outcome("deleteTodo", actor, NO_USER, NO_INT, tid, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 404, "TODO_NOT_FOUND"))
    ELSE
        /\ todos' = MapRemove(todos, tid)
        /\ lastResult' = Outcome("deleteTodo", actor, NO_USER, NO_INT, tid, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 204, "DELETED")
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, idempotencyRecords>>

\* Time progression for 24h Idempotency-Key TTL expiration
AdvanceTime ==
    /\ now < TtlHours
    /\ now' = now + TtlHours
    /\ lastResult' = Outcome("advanceTime", NO_USER, NO_USER, NO_INT, NO_INT, NO_USER, NO_USER, NO_USER, FALSE, 0, NO_INT, 0, "TICK")
    /\ UNCHANGED <<nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, todos, idempotencyRecords>>

\* ---------------------------------------------------------------------------
\* Next-State Relation
\* ---------------------------------------------------------------------------
Next ==
    \/ \E a \in Users, lim \in {NO_INT, 1} : UpdateUserSettings(a, lim)
    \/ \E a \in Users : CreateProject(a)
    \/ \E a \in Users, p \in ProjectIds : DeleteProject(a, p)
    \/ \E a, t \in Users, p \in ProjectIds, r \in {OWNER, MEMBER} : AddProjectMember(a, p, t, r)
    \/ \E a, t \in Users, p \in ProjectIds : RemoveProjectMember(a, p, t)
    \/ \E a \in Users, k \in Keys, p \in OptProjectIds, asg \in OptUsers, c \in BOOLEAN, h \in Payloads :
           CreateTodo(a, k, p, asg, c, h)
    \/ \E a \in Users, tid \in TodoIds, asg \in OptUsers, c \in BOOLEAN, h \in Payloads :
           UpdateTodo(a, tid, asg, c, h)
    \/ \E a \in Users, tid \in TodoIds : DeleteTodo(a, tid)
    \/ AdvanceTime

Spec == Init /\ [][Next]_vars

\* ---------------------------------------------------------------------------
\* System-Wide Invariants (Exhaustively Checked by TLC)
\* ---------------------------------------------------------------------------

\* Every existing project must always have at least one OWNER.
InvProjectHasOwner ==
    \A pid \in projects : OwnerCount(pid) >= 1

\* Personal todos (projectId == 0) must never have an assignee.
InvPersonalTodoNoAssignee ==
    \A tid \in DOMAIN todos :
        todos[tid].projectId = NO_INT => todos[tid].assigneeId = NO_USER

\* Every project todo must reference an existing project (cascade delete holds).
InvProjectTodoExists ==
    \A tid \in DOMAIN todos :
        todos[tid].projectId /= NO_INT => todos[tid].projectId \in projects

\* Every assigned user on a project todo must currently be a member of that project.
InvAssigneeIsProjectMember ==
    \A tid \in DOMAIN todos :
        todos[tid].assigneeId /= NO_USER =>
            /\ todos[tid].projectId \in projects
            /\ IsProjectMember(todos[tid].projectId, todos[tid].assigneeId)

AllInvariants ==
    /\ InvProjectHasOwner
    /\ InvPersonalTodoNoAssignee
    /\ InvProjectTodoExists
    /\ InvAssigneeIsProjectMember

=============================================================================
