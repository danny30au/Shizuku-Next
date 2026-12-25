package moe.shizuku.manager.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import rikka.shizuku.server.util.BinderCompat

class BinderCompatTest {

    interface FakePermissionBinder {
        fun checkPermission(permission: String, pkg: String, deviceId: Int, userId: Int): Int
        fun failingCall(uid: Int): Int
    }

    private class PrivateProxyImpl : FakePermissionBinder {
        override fun checkPermission(permission: String, pkg: String, deviceId: Int, userId: Int): Int =
            if (permission == "perm" && pkg == "com.example" && deviceId == 0 && userId == 10) 0 else -1

        override fun failingCall(uid: Int): Int {
            throw SecurityException("denied for $uid")
        }
    }

    @Test
    fun `invokeFirst resolves overload on public interface and matches deviceId shape`() {
        val proxy: Any = PrivateProxyImpl()

        val outcome = BinderCompat.invokeFirst(
            proxy,
            "checkPermission",
            arrayOf<Any?>("perm", "com.example", 10),
            arrayOf<Any?>("perm", "com.example", 0, 10)
        )

        assertTrue(outcome.ran)
        assertNull(outcome.thrown)
        assertEquals(0, outcome.result)
    }

    @Test
    fun `invokeFirst stops and exposes cause when platform refuses a matched overload`() {
        val proxy: Any = PrivateProxyImpl()

        val outcome = BinderCompat.invokeFirst(
            proxy,
            "failingCall",
            arrayOf<Any?>(2000),
            arrayOf<Any?>(2000, 0)
        )

        assertFalse(outcome.ran)
        assertTrue(outcome.thrown is SecurityException)
    }

    @Test
    fun `matchesParameters handles primitive boxing and rejects null for primitives`() {
        val params = arrayOf<Class<*>>(String::class.java, Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!)

        assertTrue(BinderCompat.matchesParameters(params, arrayOf<Any?>("pkg", 1, 2L)))
        assertTrue(BinderCompat.matchesParameters(params, arrayOf<Any?>(null, 1, 2L)))
        assertFalse(BinderCompat.matchesParameters(params, arrayOf<Any?>("pkg", null, 2L)))
        assertFalse(BinderCompat.matchesParameters(params, arrayOf<Any?>("pkg", 1L, 2L)))
    }
}
