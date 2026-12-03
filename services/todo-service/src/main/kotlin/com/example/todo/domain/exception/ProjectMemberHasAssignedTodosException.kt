package com.example.todo.domain.exception

import java.util.UUID

class ProjectMemberHasAssignedTodosException(projectId: UUID, userId: UUID) :
    RuntimeException("Cannot remove user $userId from project $projectId while assigned to todos")
