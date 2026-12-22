package com.example.spannerproxy

import com.google.protobuf.Struct
import com.google.protobuf.Value
import com.google.spanner.v1.CommitRequest
import com.google.spanner.v1.ExecuteBatchDmlRequest
import com.google.spanner.v1.ExecuteSqlRequest
import com.google.spanner.v1.Mutation
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.HandlerRegistry
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerMethodDefinition
import io.grpc.Status
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

internal enum class DbOperation {
    INSERT,
    UPDATE,
    UPSERT,
    DELETE,
}

internal data class RecordedMutation(
    val operation: DbOperation,
    val table: String,
    val columns: Map<String, String?> = emptyMap(),
)

/**
 * Pass-through gRPC proxy for Cloud Spanner Emulator with an HTTP admin API
 * for starting/stopping tracking and fetching recorded write operations
 * including written column names and values.
 */
@Suppress("TooManyFunctions")
class SpannerSideEffectProxyServer(
    targetHost: String,
    targetPort: Int,
    grpcListenPort: Int,
    adminPort: Int,
    private val debugLogging: Boolean = false,
) : AutoCloseable {

    private val recordedMutations = ConcurrentLinkedQueue<RecordedMutation>()

    @Volatile
    private var tracking: Boolean = false

    private val targetChannel: ManagedChannel = ManagedChannelBuilder
        .forAddress(targetHost, targetPort)
        .usePlaintext()
        .build()

    private val grpcServer: Server = ServerBuilder
        .forPort(grpcListenPort)
        .fallbackHandlerRegistry(ProxyHandlerRegistry())
        .build()

    private val httpServer: HttpServer = HttpServer.create(InetSocketAddress(adminPort), 0)

    init {
        configureHttpEndpoints()
        httpServer.executor = Executors.newCachedThreadPool()
    }

    fun start() {
        grpcServer.start()
        httpServer.start()
    }

    fun awaitTermination() {
        grpcServer.awaitTermination()
    }

    override fun close() {
        httpServer.stop(0)
        grpcServer.shutdownNow()
        targetChannel.shutdownNow()
    }

    private fun configureHttpEndpoints() {
        httpServer.createContext("/health") { exchange ->
            respondJson(exchange, HTTP_OK, """{"status":"UP"}""")
        }
        httpServer.createContext("/__admin/tracking/start") { exchange ->
            if (exchange.requestMethod != "POST") {
                respondJson(exchange, HTTP_METHOD_NOT_ALLOWED, """{"error":"Method not allowed"}""")
                return@createContext
            }
            recordedMutations.clear()
            tracking = true
            respondJson(exchange, HTTP_OK, """{"tracking":true}""")
        }
        httpServer.createContext("/__admin/tracking/stop") { exchange ->
            if (exchange.requestMethod != "POST") {
                respondJson(exchange, HTTP_METHOD_NOT_ALLOWED, """{"error":"Method not allowed"}""")
                return@createContext
            }
            tracking = false
            respondJson(exchange, HTTP_OK, """{"tracking":false}""")
        }
        httpServer.createContext("/__admin/mutations") { exchange ->
            when (exchange.requestMethod) {
                "GET" -> {
                    val items = recordedMutations.joinToString(",") { serializeMutation(it) }
                    respondJson(exchange, HTTP_OK, "[$items]")
                }
                "DELETE" -> {
                    recordedMutations.clear()
                    respondJson(exchange, HTTP_OK, """{"cleared":true}""")
                }
                else -> respondJson(exchange, HTTP_METHOD_NOT_ALLOWED, """{"error":"Method not allowed"}""")
            }
        }
    }

    private fun respondJson(exchange: HttpExchange, statusCode: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private inner class ProxyHandlerRegistry : HandlerRegistry() {
        private val byteMarshaller = object : MethodDescriptor.Marshaller<ByteArray> {
            override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)
            override fun parse(stream: InputStream): ByteArray = stream.readAllBytes()
        }

        override fun lookupMethod(methodName: String, authority: String?): ServerMethodDefinition<*, *>? {
            val methodDescriptor = MethodDescriptor.newBuilder<ByteArray, ByteArray>()
                .setType(MethodDescriptor.MethodType.UNKNOWN)
                .setFullMethodName(methodName)
                .setRequestMarshaller(byteMarshaller)
                .setResponseMarshaller(byteMarshaller)
                .build()

            val handler = ServerCallHandler<ByteArray, ByteArray> { serverCall, headers ->
                val clientCall = targetChannel.newCall(methodDescriptor, CallOptions.DEFAULT)
                val clientListener = object : ClientCall.Listener<ByteArray>() {
                    override fun onHeaders(responseHeaders: Metadata) = serverCall.sendHeaders(responseHeaders)
                    override fun onMessage(message: ByteArray) = serverCall.sendMessage(message)
                    override fun onClose(status: Status, trailers: Metadata) = serverCall.close(status, trailers)
                    override fun onReady() = serverCall.request(1)
                }

                clientCall.start(clientListener, headers)
                serverCall.request(1)

                object : ServerCall.Listener<ByteArray>() {
                    override fun onMessage(message: ByteArray) {
                        if (tracking) {
                            if (debugLogging) {
                                System.err.println("spanner-proxy RPC: ${serverCall.methodDescriptor.fullMethodName}")
                            }
                            runCatching {
                                inspectPayload(serverCall.methodDescriptor.fullMethodName, message)
                            }.onFailure { err ->
                                System.err.println("spanner-proxy inspectPayload error: ${err.message}")
                            }
                        }
                        clientCall.sendMessage(message)
                        serverCall.request(1)
                    }

                    override fun onHalfClose() = clientCall.halfClose()
                    override fun onCancel() = clientCall.cancel("Server call cancelled", null)
                    override fun onReady() = clientCall.request(1)
                }
            }
            return ServerMethodDefinition.create(methodDescriptor, handler)
        }
    }

    private fun inspectPayload(fullMethodName: String, messageBytes: ByteArray) {
        when {
            fullMethodName.endsWith("/Commit") -> inspectCommit(messageBytes)
            fullMethodName.endsWith("/ExecuteSql") ||
                fullMethodName.endsWith("/ExecuteStreamingSql") -> {
                val req = ExecuteSqlRequest.parseFrom(messageBytes)
                inspectSql(req.sql, if (req.hasParams()) req.params else null)
            }
            fullMethodName.endsWith("/ExecuteBatchDml") -> {
                ExecuteBatchDmlRequest.parseFrom(messageBytes).statementsList.forEach { stmt ->
                    inspectSql(stmt.sql, if (stmt.hasParams()) stmt.params else null)
                }
            }
        }
    }

    private fun inspectCommit(messageBytes: ByteArray) {
        val request = CommitRequest.parseFrom(messageBytes)
        request.mutationsList.forEach { mutation ->
            when {
                mutation.hasInsert() -> recordWriteMutation(DbOperation.INSERT, mutation.insert)
                mutation.hasUpdate() -> recordWriteMutation(DbOperation.UPDATE, mutation.update)
                mutation.hasInsertOrUpdate() -> recordWriteMutation(DbOperation.UPSERT, mutation.insertOrUpdate)
                mutation.hasReplace() -> recordWriteMutation(DbOperation.UPDATE, mutation.replace)
                mutation.hasDelete() -> recordDeleteMutation(mutation.delete)
            }
        }
    }

    private fun recordWriteMutation(operation: DbOperation, write: Mutation.Write) {
        val table = write.table.lowercase()
        val columnNames = write.columnsList.map { it.lowercase() }
        if (write.valuesList.isEmpty()) {
            recordedMutations.add(RecordedMutation(operation = operation, table = table))
            return
        }
        write.valuesList.forEach { row ->
            val columns = linkedMapOf<String, String?>()
            columnNames.forEachIndexed { idx, colName ->
                val rawValue = row.valuesList.getOrNull(idx)
                columns[colName] = rawValue?.let { extractProtobufValue(it) }
            }
            recordedMutations.add(RecordedMutation(operation = operation, table = table, columns = columns))
        }
    }

    private fun recordDeleteMutation(delete: Mutation.Delete) {
        val table = delete.table.lowercase()
        val keys = delete.keySet.keysList
        if (keys.isEmpty()) {
            recordedMutations.add(RecordedMutation(operation = DbOperation.DELETE, table = table))
            return
        }
        keys.forEach { keyRow ->
            val columns = linkedMapOf<String, String?>()
            keyRow.valuesList.forEachIndexed { idx, rawValue ->
                columns["key_$idx"] = extractProtobufValue(rawValue)
            }
            recordedMutations.add(RecordedMutation(operation = DbOperation.DELETE, table = table, columns = columns))
        }
    }

    private fun inspectSql(rawSql: String, params: Struct?) {
        val cleanSql = stripComments(rawSql.trim())
        val firstWord = cleanSql.split(Regex("\\s+"), limit = 2).firstOrNull()?.uppercase()
        val operation = when (firstWord) {
            "INSERT" -> DbOperation.INSERT
            "UPDATE" -> DbOperation.UPDATE
            "DELETE" -> DbOperation.DELETE
            else -> null
        } ?: return

        val paramMap = params?.fieldsMap?.mapValues { (_, v) -> extractProtobufValue(v) }.orEmpty()
        val columns = SpannerDmlColumnExtractor.extract(operation, cleanSql, paramMap)
        recordedMutations.add(
            RecordedMutation(
                operation = operation,
                table = extractTable(operation, cleanSql),
                columns = columns,
            ),
        )
    }

    private fun stripComments(sql: String): String {
        var result = sql
        while (result.startsWith("/*")) {
            val endIndex = result.indexOf("*/")
            result = if (endIndex != -1) result.substring(endIndex + 2).trimStart() else break
        }
        return result
    }

    private fun extractTable(operation: DbOperation, sql: String): String {
        val tokens = sql.split(Regex("\\s+")).map { it.trim('`', '"', '\'', ';', '(', ')') }
        val target = when (operation) {
            DbOperation.INSERT -> {
                val intoIndex = tokens.indexOfFirst { it.equals("into", ignoreCase = true) }
                if (intoIndex != -1 && intoIndex + 1 < tokens.size) tokens[intoIndex + 1] else "unknown"
            }
            DbOperation.UPDATE, DbOperation.UPSERT -> {
                val updateIndex = tokens.indexOfFirst { it.equals("update", ignoreCase = true) }
                if (updateIndex != -1 && updateIndex + 1 < tokens.size) tokens[updateIndex + 1] else "unknown"
            }
            DbOperation.DELETE -> {
                val fromIndex = tokens.indexOfFirst { it.equals("from", ignoreCase = true) }
                if (fromIndex != -1 && fromIndex + 1 < tokens.size) tokens[fromIndex + 1] else "unknown"
            }
        }
        return target.lowercase()
    }

    companion object {
        private const val HTTP_OK = 200
        private const val HTTP_METHOD_NOT_ALLOWED = 405

        internal fun extractProtobufValue(value: Value): String? = when (value.kindCase) {
            Value.KindCase.NULL_VALUE, Value.KindCase.KIND_NOT_SET -> null
            Value.KindCase.STRING_VALUE -> value.stringValue
            Value.KindCase.BOOL_VALUE -> value.boolValue.toString()
            Value.KindCase.NUMBER_VALUE -> {
                val num = value.numberValue
                if (num % 1.0 == 0.0) num.toLong().toString() else num.toString()
            }
            Value.KindCase.LIST_VALUE -> value.listValue.valuesList.joinToString(
                prefix = "[",
                postfix = "]",
                separator = ",",
            ) { extractProtobufValue(it) ?: "null" }
            Value.KindCase.STRUCT_VALUE -> value.structValue.fieldsMap.entries.joinToString(
                prefix = "{",
                postfix = "}",
                separator = ",",
            ) { (k, v) -> "$k=${extractProtobufValue(v)}" }
        }

        internal fun serializeMutation(mutation: RecordedMutation): String {
            val colsJson = mutation.columns.entries.joinToString(",") { (k, v) ->
                val serializedVal = if (v == null) "null" else "\"${escapeJson(v)}\""
                "\"${escapeJson(k)}\":$serializedVal"
            }
            return """{"operation":"${mutation.operation.name}","table":"${escapeJson(
                mutation.table
            )}","columns":{$colsJson}}"""
        }

        private fun escapeJson(raw: String): String = buildString(raw.length) {
            for (ch in raw) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}

fun main() {
    val targetHost = System.getenv("SPANNER_TARGET_HOST") ?: "spanner-emulator"
    val targetPort = (System.getenv("SPANNER_TARGET_PORT") ?: "9010").toInt()
    val grpcListenPort = (System.getenv("SPANNER_PROXY_GRPC_PORT") ?: "9010").toInt()
    val adminPort = (System.getenv("SPANNER_PROXY_ADMIN_PORT") ?: "9090").toInt()
    val debugLogging = (System.getenv("SPANNER_PROXY_DEBUG") ?: "false").equals("true", ignoreCase = true)

    val server = SpannerSideEffectProxyServer(
        targetHost = targetHost,
        targetPort = targetPort,
        grpcListenPort = grpcListenPort,
        adminPort = adminPort,
        debugLogging = debugLogging,
    )
    Runtime.getRuntime().addShutdownHook(Thread { server.close() })
    server.start()
    println(
        "spanner-proxy listening on gRPC :$grpcListenPort -> $targetHost:$targetPort, " +
            "admin HTTP :$adminPort",
    )
    server.awaitTermination()
}
