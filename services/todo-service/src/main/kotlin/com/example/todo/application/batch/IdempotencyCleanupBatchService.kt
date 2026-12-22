package com.example.todo.application.batch

import com.example.todo.domain.repository.IdempotencyRecordRepository
import java.time.Instant

/**
 * Application-layer batch service implementing the spec-derived
 * [CleanupExpiredIdempotencyRecordsBatchJob] contract.
 */
class IdempotencyCleanupBatchService(
    private val idempotencyRecordRepository: IdempotencyRecordRepository,
) : CleanupExpiredIdempotencyRecordsBatchJob {

    override fun execute(cutoff: Instant): BatchExecutionResult {
        var attempts = 0
        var lastError: Throwable? = null
        while (attempts < CleanupExpiredIdempotencyRecordsBatchSpec.MAX_ATTEMPTS) {
            attempts += 1
            val outcome = runCatching {
                idempotencyRecordRepository.deleteExpiredBefore(cutoff)
            }
            if (outcome.isSuccess) {
                return BatchExecutionResult(
                    cutoff = cutoff,
                    attempts = attempts,
                    completedSteps = CleanupExpiredIdempotencyRecordsBatchSpec.STEP_IDS,
                )
            }
            lastError = outcome.exceptionOrNull()
        }
        throw checkNotNull(lastError) { "Batch execution failed without an exception" }
    }
}
