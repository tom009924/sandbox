package com.example.todo.domain.repository

class InMemoryTodoRepositoryTest : TodoRepositoryContractTest {
    override fun repository(): TodoRepository = InMemoryTodoRepository()
}
