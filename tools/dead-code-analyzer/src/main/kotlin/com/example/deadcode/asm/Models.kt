package com.example.deadcode.asm

class ClassInput(
    val module: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClassInput) return false
        return module == other.module && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = HASH_PRIME * module.hashCode() + bytes.contentHashCode()

    override fun toString(): String = "ClassInput(module=$module, size=${bytes.size})"

    private companion object {
        const val HASH_PRIME = 31
    }
}

data class MethodSignature(
    val name: String,
    val descriptor: String,
) {
    override fun toString(): String = "$name$descriptor"
}

data class MethodId(
    val owner: String,
    val signature: MethodSignature,
) {
    constructor(owner: String, name: String, desc: String) : this(
        owner = owner,
        signature = MethodSignature(name, desc),
    )

    val name: String
        get() = signature.name

    val desc: String
        get() = signature.descriptor

    override fun toString(): String = "${owner.replace('/', '.')}.$signature"
}

sealed interface DeadCodeFinding {
    val module: String

    fun format(): String

    data class DeadClass(
        override val module: String,
        val internalName: String,
        val unusedBean: Boolean,
    ) : DeadCodeFinding {
        override fun format(): String = buildString {
            append("class:[")
            append(module)
            append("] ")
            append(internalName.replace('/', '.'))
            if (unusedBean) {
                append(" [unused bean]")
            }
        }
    }

    data class DeadMethod(
        override val module: String,
        val method: MethodId,
        val unusedBeanFactory: Boolean,
    ) : DeadCodeFinding {
        override fun format(): String = buildString {
            append("method:[")
            append(module)
            append("] ")
            append(method)
            if (unusedBeanFactory) {
                append(" [unused @Bean]")
            }
        }
    }
}

data class AnalysisReport(
    val scannedClasses: Int,
    val deadClasses: List<String>,
    val deadMethods: List<String>,
    val elapsedMs: Long,
) {
    val findings: List<String>
        get() = deadClasses + deadMethods
}
