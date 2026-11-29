package com.example.deadcode.asm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class ModelsTest {
    @Test
    fun `ClassInput implements content-based equality and hashCode`() {
        val a = ClassInput(":svc", byteArrayOf(1, 2, 3))
        val b = ClassInput(":svc", byteArrayOf(1, 2, 3))
        val c = ClassInput(":other", byteArrayOf(1, 2, 3))
        val d = ClassInput(":svc", byteArrayOf(1, 2, 4))

        assertEquals(a, a)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertNotEquals(a, d)
        assertNotEquals(a, "not-a-class-input")
        assertEquals("ClassInput(module=:svc, size=3)", a.toString())
    }

    @Test
    fun `MethodId formats JVM owner and signature`() {
        val id = MethodId("com/example/Service", "execute", "(Ljava/lang/String;)I")
        val subtypeId = MethodId("com/example/ServiceImpl", id.signature)

        assertEquals("execute", id.name)
        assertEquals("(Ljava/lang/String;)I", id.desc)
        assertEquals("com.example.Service.execute(Ljava/lang/String;)I", id.toString())
        assertEquals("com.example.ServiceImpl.execute(Ljava/lang/String;)I", subtypeId.toString())
    }
}
