package dev.usbdac.player.runtime

import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RuntimeThrowableTest {
    @Test fun virtualMachineErrorAndThreadDeathAreNotSwallowed() {
        val vmError = object : VirtualMachineError() {}
        assertSame(vmError, assertThrows(VirtualMachineError::class.java) { rethrowFatal(vmError) })
        val death = ThreadDeath()
        assertSame(death, assertThrows(ThreadDeath::class.java) { rethrowFatal(death) })
        rethrowFatal(IllegalStateException())
    }
}
