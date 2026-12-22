package com.example.integration.sideeffect

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class CompositeSideEffectVerifierTest {

    @Test
    fun passesWhenAllColumnsMatchExactValuesAndRegex() {
        val mutations = listOf(
            RecordedDatabaseMutation(
                operation = DbOperation.INSERT,
                table = "todos",
                columns = mapOf(
                    "id" to "550e8400-e29b-41d4-a716-446655440000",
                    "title" to "Buy milk",
                    "completed" to "false",
                    "description" to null,
                ),
            ),
        )
        val verifier = CompositeSideEffectVerifier(mutationFetcher = { mutations })

        verifier.verifyDatabase(
            operation = DbOperation.INSERT,
            table = "todos",
            expectedColumns = mapOf(
                "id" to Regex("^[0-9a-f-]{36}$"),
                "title" to "Buy milk",
                "completed" to false,
                "description" to null,
            ),
            maxWait = Duration.ofMillis(FAST_WAIT_MS),
        )
    }

    @Test
    fun failsWhenAnyRecordedColumnIsUnasserted() {
        val mutations = listOf(
            RecordedDatabaseMutation(
                operation = DbOperation.INSERT,
                table = "todos",
                columns = mapOf(
                    "id" to "550e8400-e29b-41d4-a716-446655440000",
                    "title" to "Buy milk",
                    "priority" to "HIGH",
                ),
            ),
        )
        val verifier = CompositeSideEffectVerifier(mutationFetcher = { mutations })

        val error = assertThrows(AssertionError::class.java) {
            verifier.verifyDatabase(
                operation = DbOperation.INSERT,
                table = "todos",
                expectedColumns = mapOf(
                    "id" to Regex("^[0-9a-f-]{36}$"),
                    "title" to "Buy milk",
                ),
                maxWait = Duration.ofMillis(FAST_WAIT_MS),
            )
        }
        assertTrue(error.message.orEmpty().contains("unasserted columns=[priority]"))
    }

    @Test
    fun failsWhenColumnValueOrRegexDoesNotMatch() {
        val mutations = listOf(
            RecordedDatabaseMutation(
                operation = DbOperation.UPDATE,
                table = "todos",
                columns = mapOf(
                    "id" to "not-a-uuid",
                    "title" to "Actual Title",
                ),
            ),
        )
        val verifier = CompositeSideEffectVerifier(mutationFetcher = { mutations })

        val error = assertThrows(AssertionError::class.java) {
            verifier.verifyDatabase(
                operation = DbOperation.UPDATE,
                table = "todos",
                expectedColumns = mapOf(
                    "id" to Regex("^[0-9a-f-]{36}$"),
                    "title" to "Expected Title",
                ),
                maxWait = Duration.ofMillis(FAST_WAIT_MS),
            )
        }
        assertTrue(error.message.orEmpty().contains("id: expected=Regex"))
        assertTrue(error.message.orEmpty().contains("title: expected=\"Expected Title\", actual=\"Actual Title\""))
    }

    private companion object {
        const val FAST_WAIT_MS = 100L
    }
}
