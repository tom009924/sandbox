package com.example.todo.infrastructure.persistence

import com.example.todo.application.batch.CleanupExpiredIdempotencyRecordsBatchSpec
import com.example.todo.application.batch.IdempotencyCleanupBatchService
import com.example.todo.domain.repository.IdempotencyRecordRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock

@Component
class IdempotencyCleanupScheduler(
    idempotencyRecordRepository: IdempotencyRecordRepository,
) {
    private val logger = LoggerFactory.getLogger(IdempotencyCleanupScheduler::class.java)
    private val clock: Clock = Clock.systemUTC()
    private val batchService = IdempotencyCleanupBatchService(idempotencyRecordRepository)

    @Scheduled(fixedDelayString = "\${todo.idempotency.cleanup-interval-ms:$DEFAULT_CLEANUP_INTERVAL_MS}")
    fun cleanupExpiredRecords() {
        val result = batchService.execute(clock.instant())
        logger.debug(
            "Cleaned up expired idempotency records before {} in {} attempt(s)",
            result.cutoff,
            result.attempts,
        )
    }

    private companion object {
        const val DEFAULT_CLEANUP_INTERVAL_MS = CleanupExpiredIdempotencyRecordsBatchSpec.FIXED_DELAY_MS
    }
}
