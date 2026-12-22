package com.example.todo.application.batch

import com.example.todo.domain.model.IdempotencyRecord
import com.example.todo.domain.repository.IdempotencyRecordRepository
import java.time.Instant
import java.util.UUID

/**
 * Binds [IdempotencyCleanupBatchService] to the spec-derived JUnit 5 test suite
 * generated from `docs/batches/cleanup-expired-idempotency-records.batch.yaml`.
 */
class IdempotencyCleanupBatchServiceTest : AbstractCleanupExpiredIdempotencyRecordsBatchSpecTest() {

    override fun createJob(onDelete: (Instant) -> Unit): CleanupExpiredIdempotencyRecordsBatchJob {
        val repository = object : IdempotencyRecordRepository {
            override fun findByUserIdAndKey(userId: UUID, key: String): IdempotencyRecord? = null
            override fun save(record: IdempotencyRecord) = Unit
            override fun deleteExpiredBefore(cutoff: Instant) = onDelete(cutoff)
        }
        return IdempotencyCleanupBatchService(repository)
    }
}
