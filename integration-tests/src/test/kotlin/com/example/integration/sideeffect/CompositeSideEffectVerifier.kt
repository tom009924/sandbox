package com.example.integration.sideeffect

import com.example.integration.support.RecordedWireMockRequest
import com.example.integration.support.WireMockAdminClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/**
 * Matcher for a single Spanner column value: either an exact value (including null) or a [Regex].
 */
sealed interface ColumnMatcher {
    fun matches(actual: String?): Boolean
    fun describe(): String

    data class Exact(val expected: String?) : ColumnMatcher {
        override fun matches(actual: String?): Boolean = actual == expected
        override fun describe(): String = if (expected == null) "null" else "\"$expected\""
    }

    data class Pattern(val regex: Regex) : ColumnMatcher {
        override fun matches(actual: String?): Boolean = actual != null && regex.matches(actual)
        override fun describe(): String = "Regex(/${regex.pattern}/)"
    }

    companion object {
        fun from(expected: Any?): ColumnMatcher = when (expected) {
            is ColumnMatcher -> expected
            is Regex -> Pattern(expected)
            null -> Exact(null)
            else -> Exact(expected.toString())
        }
    }
}

/**
 * Unified side-effect verifier across Spanner (`spanner-proxy`), WireMock, and Pub/Sub Emulator
 * for containerized integration tests.
 *
 * Enforces:
 * 1. Every Spanner write query (Commit mutation or DML) must be explicitly verified via [verifyDatabase].
 * 2. Every column present in a verified write must be asserted with either an exact value or a [Regex].
 */
@Suppress("TooManyFunctions")
class CompositeSideEffectVerifier(
    private val pubSubClient: PubSubEmulatorClient = PubSubEmulatorClient(),
    initialAllowedTables: Set<String> = emptySet(),
    private val mutationFetcher: () -> List<RecordedDatabaseMutation> = SpannerProxyAdminClient::fetchMutations,
) {
    private val allowedTables = initialAllowedTables.map { it.lowercase() }.toMutableSet()
    private val verifiedMutationIndices = Collections.synchronizedSet(mutableSetOf<Int>())
    private val verifiedHttpRequestIndices = Collections.synchronizedSet(mutableSetOf<Int>())
    private val bufferedPubSubEvents = mutableListOf<ReceivedTodoEvent>()
    private val verifiedPubSubEvents: MutableSet<ReceivedTodoEvent> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    fun startTracking() {
        verifiedMutationIndices.clear()
        verifiedHttpRequestIndices.clear()
        bufferedPubSubEvents.clear()
        verifiedPubSubEvents.clear()
        WireMockAdminClient.resetRequests()
        pubSubClient.drain()
        SpannerProxyAdminClient.startTracking()
    }

    fun stopTracking() {
        SpannerProxyAdminClient.stopTracking()
    }

    fun allowDatabaseTable(table: String) {
        allowedTables.add(table.lowercase())
    }

    fun verifyDatabase(
        operation: DbOperation,
        table: String,
        expectedColumns: Map<String, Any?>,
        count: Int = 1,
        maxWait: Duration = Duration.ofSeconds(DEFAULT_DB_WAIT_SECONDS),
    ) {
        val targetTable = table.lowercase()
        val matchers = expectedColumns.entries.associate { (k, v) -> k.lowercase() to ColumnMatcher.from(v) }
        val deadline = System.nanoTime() + maxWait.toNanos()
        while (true) {
            val unverified = mutationFetcher()
                .withIndex()
                .filter { (idx, _) -> idx !in verifiedMutationIndices }
            val sameOpAndTable = unverified.filter { (_, mutation) ->
                matchesOperation(mutation.operation, operation) && mutation.table == targetTable
            }
            val fullyMatching = sameOpAndTable.filter { (_, mutation) ->
                columnDiffs(mutation.columns, matchers).isEmpty()
            }

            if (fullyMatching.size >= count || System.nanoTime() >= deadline) {
                if (fullyMatching.size != count) {
                    throw AssertionError(
                        buildDatabaseMismatchMessage(
                            operation,
                            targetTable,
                            count,
                            sameOpAndTable,
                            matchers,
                            unverified
                        ),
                    )
                }
                fullyMatching.take(count).forEach { (idx, _) -> verifiedMutationIndices.add(idx) }
                return
            }
            Thread.sleep(POLL_INTERVAL_MS)
        }
    }

    private fun matchesOperation(actual: DbOperation, expected: DbOperation): Boolean =
        actual == expected ||
            (actual == DbOperation.UPSERT && (expected == DbOperation.INSERT || expected == DbOperation.UPDATE))

    private fun columnDiffs(
        actualColumns: Map<String, String?>,
        expectedMatchers: Map<String, ColumnMatcher>,
    ): List<String> {
        val diffs = mutableListOf<String>()
        val unasserted = actualColumns.keys - expectedMatchers.keys
        if (unasserted.isNotEmpty()) {
            diffs.add("unasserted columns=${unasserted.sorted()}")
        }
        val missingInActual = expectedMatchers.keys - actualColumns.keys
        if (missingInActual.isNotEmpty()) {
            diffs.add("missing columns in query=${missingInActual.sorted()}")
        }
        expectedMatchers.forEach { (col, matcher) ->
            if (col in actualColumns) {
                val actualVal = actualColumns[col]
                if (!matcher.matches(actualVal)) {
                    diffs.add("$col: expected=${matcher.describe()}, actual=${actualVal?.let { "\"$it\"" } ?: "null"}")
                }
            }
        }
        return diffs
    }

    @Suppress("LongParameterList")
    private fun buildDatabaseMismatchMessage(
        operation: DbOperation,
        targetTable: String,
        expectedCount: Int,
        sameOpAndTable: List<IndexedValue<RecordedDatabaseMutation>>,
        matchers: Map<String, ColumnMatcher>,
        unverified: List<IndexedValue<RecordedDatabaseMutation>>,
    ): String {
        val details = if (sameOpAndTable.isEmpty()) {
            "All unverified mutations: ${unverified.map { it.value }}"
        } else {
            sameOpAndTable.joinToString("; ") { (_, m) ->
                "recorded=${m.columns}, diffs=${columnDiffs(m.columns, matchers)}"
            }
        }
        return "Expected $expectedCount $operation operations on table '$targetTable' matching all columns, " +
            "but found mismatch. $details"
    }

    fun verifyHttpRequest(
        method: String,
        urlPattern: String,
        count: Int = 1,
        maxWait: Duration = Duration.ofSeconds(DEFAULT_HTTP_WAIT_SECONDS),
    ): List<RecordedWireMockRequest> {
        val regex = Regex(urlPattern)
        val deadline = System.nanoTime() + maxWait.toNanos()
        while (true) {
            val unverified = WireMockAdminClient.fetchRequests()
                .withIndex()
                .filter { (idx, _) -> idx !in verifiedHttpRequestIndices }
            val matching = unverified.filter { (_, req) ->
                req.method.equals(method, ignoreCase = true) && regex.matches(req.url)
            }

            if (matching.size >= count || System.nanoTime() >= deadline) {
                assertEquals(
                    count,
                    matching.size,
                    "Expected $count $method requests matching '$urlPattern', but found ${matching.size}. " +
                        "All unverified requests: ${unverified.map { it.value }}",
                )
                val selected = matching.take(count)
                selected.forEach { (idx, _) -> verifiedHttpRequestIndices.add(idx) }
                return selected.map { it.value }
            }
            Thread.sleep(POLL_INTERVAL_MS)
        }
    }

    fun verifyPubSub(
        expectedType: String,
        expectedTodoId: UUID? = null,
        maxWait: Duration = Duration.ofSeconds(DEFAULT_PUBSUB_WAIT_SECONDS),
    ): ReceivedTodoEvent {
        val deadline = System.nanoTime() + maxWait.toNanos()
        while (true) {
            bufferedPubSubEvents.addAll(pubSubClient.pullEvents())
            val match = bufferedPubSubEvents.firstOrNull { event ->
                event !in verifiedPubSubEvents &&
                    event.eventType == expectedType &&
                    (expectedTodoId == null || event.todoId == expectedTodoId)
            }
            if (match != null) {
                verifiedPubSubEvents.add(match)
                return match
            }
            if (System.nanoTime() >= deadline) {
                val unverified = bufferedPubSubEvents.filter { it !in verifiedPubSubEvents }
                throw AssertionError(
                    "Expected Pub/Sub event $expectedType (todoId=$expectedTodoId), " +
                        "but none arrived within ${maxWait.toMillis()}ms. Unverified events: $unverified",
                )
            }
            Thread.sleep(POLL_INTERVAL_MS)
        }
    }

    fun assertNoUnverifiedSideEffects() {
        val unverifiedMutations = mutationFetcher()
            .withIndex()
            .filter { (idx, mutation) -> idx !in verifiedMutationIndices && mutation.table !in allowedTables }
            .map { it.value }
        assertTrue(
            unverifiedMutations.isEmpty(),
            "Unverified Spanner mutations detected (${unverifiedMutations.size}): " +
                unverifiedMutations.joinToString { "${it.operation} on ${it.table}(${it.columns})" },
        )

        val unverifiedHttp = WireMockAdminClient.fetchRequests()
            .withIndex()
            .filter { (idx, _) -> idx !in verifiedHttpRequestIndices }
            .map { it.value }
        assertTrue(
            unverifiedHttp.isEmpty(),
            "Unverified WireMock HTTP requests detected (${unverifiedHttp.size}): " +
                unverifiedHttp.joinToString { "${it.method} ${it.url}" },
        )

        bufferedPubSubEvents.addAll(pubSubClient.pullEvents())
        val unverifiedPubSub = bufferedPubSubEvents.filter { it !in verifiedPubSubEvents }
        assertTrue(
            unverifiedPubSub.isEmpty(),
            "Unverified Pub/Sub events detected (${unverifiedPubSub.size}): " +
                unverifiedPubSub.joinToString { "${it.eventType}(${it.todoId})" },
        )
    }

    private companion object {
        const val DEFAULT_DB_WAIT_SECONDS = 3L
        const val DEFAULT_HTTP_WAIT_SECONDS = 3L
        const val DEFAULT_PUBSUB_WAIT_SECONDS = 3L
        const val POLL_INTERVAL_MS = 50L
    }
}
