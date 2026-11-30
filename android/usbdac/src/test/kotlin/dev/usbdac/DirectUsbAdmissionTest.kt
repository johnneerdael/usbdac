package dev.usbdac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectUsbAdmissionTest {
    @Test fun readOnlyAdmissionDistinguishesEligibleDeniedAndMissing() {
        val platform = FakePlatform()
        val selector = OutputSelector(platform, OutputPolicy(force = OutputKind.DIRECT_USB))
        assertEquals(OutputSelector.DirectUsbAdmission.NO_ELIGIBLE_ATTACHMENT, selector.directUsbAdmission())
        val denied = fakeDac(deviceName = "/dev/bus/usb/001/002")
        platform.attach(denied, permission = false)
        assertEquals(OutputSelector.DirectUsbAdmission.PERMISSION_REQUIRED, selector.directUsbAdmission())
        val permitted = fakeDac(deviceName = "/dev/bus/usb/001/003")
        platform.attach(permitted, permission = true)
        assertEquals(OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE, selector.directUsbAdmission())
        assertTrue(platform.calls.isEmpty())
        platform.route = listOf(BLUETOOTH_ROUTE)
        assertEquals(OutputSelector.DirectUsbAdmission.POLICY_OR_ROUTE_BLOCKED, selector.directUsbAdmission())
        assertTrue(platform.calls.isEmpty())
    }
}
