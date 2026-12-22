package com.example.spannerproxy

/**
 * Extracts column-to-value mappings from Spanner DML statements (INSERT, UPDATE, DELETE)
 * using the SQL text and bound parameter map.
 */
internal object SpannerDmlColumnExtractor {

    private val INSERT_REGEX = Regex(
        """(?is)INSERT\s+INTO\s+\S+\s*\(([^)]+)\)\s*VALUES\s*\(([^)]+)\)""",
    )
    private val UPDATE_SET_REGEX = Regex(
        """(?is)UPDATE\s+\S+\s+SET\s+(.*?)(?:\s+WHERE\s+(.*))?$""",
    )
    private val DELETE_WHERE_REGEX = Regex(
        """(?is)DELETE\s+FROM\s+\S+\s+WHERE\s+(.*)$""",
    )
    private val ASSIGNMENT_REGEX = Regex(
        """`?([A-Za-z_][A-Za-z0-9_]*)`?\s*=\s*(@[A-Za-z0-9_]+|'[^']*'|NULL|TRUE|FALSE|-?\d+(?:\.\d+)?)""",
        RegexOption.IGNORE_CASE,
    )

    fun extract(
        operation: DbOperation,
        sql: String,
        params: Map<String, String?>,
    ): Map<String, String?> {
        val extracted = when (operation) {
            DbOperation.INSERT -> extractInsert(sql, params)
            DbOperation.UPDATE, DbOperation.UPSERT -> extractUpdate(sql, params)
            DbOperation.DELETE -> extractDelete(sql, params)
        }
        return extracted.ifEmpty { params.mapKeys { (k, _) -> k.lowercase() } }
    }

    private fun extractInsert(sql: String, params: Map<String, String?>): Map<String, String?> {
        val match = INSERT_REGEX.find(sql) ?: return emptyMap()
        val cols = match.groupValues[1].split(",").map { it.trim().trim('`', '"').lowercase() }
        val vals = match.groupValues[2].split(",").map { it.trim() }
        val result = linkedMapOf<String, String?>()
        cols.forEachIndexed { idx, col ->
            val expr = vals.getOrNull(idx) ?: return@forEachIndexed
            result[col] = resolveExpression(expr, params)
        }
        return result
    }

    private fun extractUpdate(sql: String, params: Map<String, String?>): Map<String, String?> {
        val match = UPDATE_SET_REGEX.find(sql) ?: return emptyMap()
        val result = linkedMapOf<String, String?>()
        collectAssignments(match.groupValues[1], params, result)
        val whereClause = match.groupValues.getOrNull(2).orEmpty()
        if (whereClause.isNotBlank()) {
            collectAssignments(whereClause, params, result)
        }
        return result
    }

    private fun extractDelete(sql: String, params: Map<String, String?>): Map<String, String?> {
        val match = DELETE_WHERE_REGEX.find(sql) ?: return emptyMap()
        val result = linkedMapOf<String, String?>()
        collectAssignments(match.groupValues[1], params, result)
        return result
    }

    private fun collectAssignments(
        clause: String,
        params: Map<String, String?>,
        target: MutableMap<String, String?>,
    ) {
        ASSIGNMENT_REGEX.findAll(clause).forEach { m ->
            val col = m.groupValues[1].lowercase()
            val expr = m.groupValues[2].trim()
            target[col] = resolveExpression(expr, params)
        }
    }

    private fun resolveExpression(expr: String, params: Map<String, String?>): String? {
        val trimmed = expr.trim()
        return when {
            trimmed.startsWith("@") -> params[trimmed.removePrefix("@")]
            trimmed.equals("NULL", ignoreCase = true) -> null
            trimmed.startsWith("'") && trimmed.endsWith("'") && trimmed.length >= 2 ->
                trimmed.substring(1, trimmed.length - 1)
            else -> trimmed
        }
    }
}
