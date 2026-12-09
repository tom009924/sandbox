package com.example.todo.infrastructure.persistence

import com.example.todo.domain.repository.TodoRepository
import com.example.todo.domain.repository.TodoRepositoryContractTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@Tag("persistence")
@SpringBootTest(properties = ["identity.service.enabled=false"])
class TodoRepositoryAdapterTest @Autowired constructor(
    private val adapter: TodoRepositoryAdapter,
    private val springDataTodoRepository: SpringDataTodoRepository,
) : TodoRepositoryContractTest {
    @BeforeEach
    fun cleanDatabase() {
        springDataTodoRepository.deleteAll()
    }

    override fun repository(): TodoRepository = adapter
}
