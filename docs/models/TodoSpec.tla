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
    Payloads,     \* e.g. {1, 2}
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
    lastResult           \* [operation: STRING, httpStatus: Nat, code: STRING]

vars == <<
    now, nextProjectId, nextTodoId, maxActiveTodos,
    projects, projectMembers, todos, idempotencyRecords, lastResult
>>

\* Excludes lastResult from state deduplication so TLC exhaustively checks
\* all distinct DB states without multiplying by error outcomes.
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

Reject(op, status, code) ==
    /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, todos, idempotencyRecords>>
    /\ lastResult' = [operation |-> op, httpStatus |-> status, code |-> code]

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
    /\ lastResult = [operation |-> "init", httpStatus |-> 0, code |-> "INIT"]

\* ---------------------------------------------------------------------------
\* OpenAPI Operations (1-to-1 with operationId)
\* ---------------------------------------------------------------------------

\* PUT /api/user/settings (operationId: updateUserSettings)
UpdateUserSettings(actor, limit) ==
    /\ maxActiveTodos' = [maxActiveTodos EXCEPT ![actor] = limit]
    /\ lastResult' = [operation |-> "updateUserSettings", httpStatus |-> 200, code |-> "OK"]
    /\ UNCHANGED <<now, nextProjectId, nextTodoId, projects, projectMembers, todos, idempotencyRecords>>

\* POST /api/projects (operationId: createProject)
CreateProject(actor) ==
    /\ nextProjectId <= MaxProjects
    /\ LET pid == nextProjectId IN
       /\ nextProjectId' = nextProjectId + 1
       /\ projects' = projects \cup {pid}
       /\ projectMembers' = [projectMembers EXCEPT ![pid] = {[userId |-> actor, role |-> OWNER]}]
       /\ lastResult' = [operation |-> "createProject", httpStatus |-> 201, code |-> "CREATED"]
       /\ UNCHANGED <<now, nextTodoId, maxActiveTodos, todos, idempotencyRecords>>

\* DELETE /api/projects/{projectId} (operationId: deleteProject)
DeleteProject(actor, pid) ==
    IF pid \notin projects \/ ~IsProjectMember(pid, actor) THEN
        Reject("deleteProject", 404, "PROJECT_NOT_FOUND")
    ELSE IF ~IsProjectOwner(pid, actor) THEN
        Reject("deleteProject", 403, "PROJECT_FORBIDDEN")
    ELSE
        /\ projects' = projects \ {pid}
        /\ projectMembers' = [projectMembers EXCEPT ![pid] = {}]
        /\ todos' = [tid \in { t \in DOMAIN todos : todos[t].projectId /= pid } |-> todos[tid]]
        /\ lastResult' = [operation |-> "deleteProject", httpStatus |-> 204, code |-> "DELETED"]
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, idempotencyRecords>>

\* POST /api/projects/{projectId}/members (operationId: addProjectMember)
AddProjectMember(actor, pid, target, role) ==
    IF pid \notin projects \/ ~IsProjectMember(pid, actor) THEN
        Reject("addProjectMember", 404, "PROJECT_NOT_FOUND")
    ELSE IF ~IsProjectOwner(pid, actor) THEN
        Reject("addProjectMember", 403, "PROJECT_FORBIDDEN")
    ELSE IF IsProjectMember(pid, target) THEN
        Reject("addProjectMember", 409, "MEMBER_ALREADY_EXISTS")
    ELSE
        /\ projectMembers' = [projectMembers EXCEPT ![pid] = @ \cup {[userId |-> target, role |-> role]}]
        /\ lastResult' = [operation |-> "addProjectMember", httpStatus |-> 201, code |-> "ADDED"]
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, todos, idempotencyRecords>>

\* DELETE /api/projects/{projectId}/members/{userId} (operationId: removeProjectMember)
RemoveProjectMember(actor, pid, target) ==
    IF pid \notin projects \/ ~IsProjectMember(pid, actor) THEN
        Reject("removeProjectMember", 404, "PROJECT_NOT_FOUND")
    ELSE IF actor /= target /\ ~IsProjectOwner(pid, actor) THEN
        Reject("removeProjectMember", 403, "PROJECT_FORBIDDEN")
    ELSE IF ~IsProjectMember(pid, target) THEN
        Reject("removeProjectMember", 404, "MEMBER_NOT_FOUND")
    ELSE IF IsProjectOwner(pid, target) /\ OwnerCount(pid) <= 1 THEN
        Reject("removeProjectMember", 409, "LAST_PROJECT_OWNER")
    ELSE IF HasAssignedTodosInProject(pid, target) THEN
        Reject("removeProjectMember", 409, "MEMBER_HAS_ASSIGNED_TODOS")
    ELSE
        /\ projectMembers' = [projectMembers EXCEPT ![pid] = { m \in @ : m.userId /= target }]
        /\ lastResult' = [operation |-> "removeProjectMember", httpStatus |-> 204, code |-> "REMOVED"]
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, todos, idempotencyRecords>>

\* POST /api/todos (operationId: createTodo)
CreateTodo(actor, key, pid, assignee, completed, payloadHash) ==
    LET fp == Fingerprint(pid, assignee, completed, payloadHash)
        k == <<actor, key>>
        hasActive == k \in DOMAIN idempotencyRecords /\ idempotencyRecords[k].expiresAt > now
    IN
    IF hasActive /\ idempotencyRecords[k].fingerprint = fp THEN
        Reject("createTodo", 201, "IDEMPOTENCY_REPLAY")
    ELSE IF hasActive /\ idempotencyRecords[k].fingerprint /= fp THEN
        Reject("createTodo", 409, "IDEMPOTENCY_CONFLICT")
    ELSE IF pid /= NO_INT /\ (pid \notin projects \/ ~IsProjectMember(pid, actor)) THEN
        Reject("createTodo", 404, "PROJECT_NOT_FOUND")
    ELSE IF ~IsAssigneeValid(pid, assignee) THEN
        Reject("createTodo", 400, "INVALID_ASSIGNEE")
    ELSE IF ExceedsActiveLimit(actor, pid, TRUE, completed) THEN
        Reject("createTodo", 400, "ACTIVE_LIMIT_EXCEEDED")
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
           /\ lastResult' = [operation |-> "createTodo", httpStatus |-> 201, code |-> "CREATED"]
           /\ UNCHANGED <<now, nextProjectId, maxActiveTodos, projects, projectMembers>>

\* PUT /api/todos/{id} (operationId: updateTodo)
UpdateTodo(actor, tid, assignee, completed, payloadHash) ==
    IF ~CanAccessTodo(tid, actor) THEN
        Reject("updateTodo", 404, "TODO_NOT_FOUND")
    ELSE
        LET cur == todos[tid] IN
        IF ~IsAssigneeValid(cur.projectId, assignee) THEN
            Reject("updateTodo", 400, "INVALID_ASSIGNEE")
        ELSE IF ExceedsActiveLimit(actor, cur.projectId, cur.completed, completed) THEN
            Reject("updateTodo", 400, "ACTIVE_LIMIT_EXCEEDED")
        ELSE
            /\ todos' = [todos EXCEPT ![tid] = [
                   cur EXCEPT !.assigneeId = assignee, !.completed = completed, !.payloadHash = payloadHash
               ]]
            /\ lastResult' = [operation |-> "updateTodo", httpStatus |-> 200, code |-> "UPDATED"]
            /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, idempotencyRecords>>

\* DELETE /api/todos/{id} (operationId: deleteTodo)
DeleteTodo(actor, tid) ==
    IF ~CanAccessTodo(tid, actor) THEN
        Reject("deleteTodo", 404, "TODO_NOT_FOUND")
    ELSE
        /\ todos' = MapRemove(todos, tid)
        /\ lastResult' = [operation |-> "deleteTodo", httpStatus |-> 204, code |-> "DELETED"]
        /\ UNCHANGED <<now, nextProjectId, nextTodoId, maxActiveTodos, projects, projectMembers, idempotencyRecords>>

\* Time progression for 24h Idempotency-Key TTL expiration
AdvanceTime ==
    /\ now < TtlHours
    /\ now' = now + TtlHours
    /\ lastResult' = [operation |-> "advanceTime", httpStatus |-> 0, code |-> "TICK"]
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
InvProjectHasOwner ==
    \A pid \in projects : OwnerCount(pid) >= 1

InvPersonalTodoNoAssignee ==
    \A tid \in DOMAIN todos :
        todos[tid].projectId = NO_INT => todos[tid].assigneeId = NO_USER

InvProjectTodoExists ==
    \A tid \in DOMAIN todos :
        todos[tid].projectId /= NO_INT => todos[tid].projectId \in projects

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
