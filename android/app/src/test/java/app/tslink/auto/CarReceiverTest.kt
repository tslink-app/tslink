package app.tslink.auto

import app.tslink.engine.carHotspot5GhzChannel
import app.tslink.engine.hasCarAddress
import app.tslink.engine.hotspotNeedsStart
import app.tslink.engine.isHotspotInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarReceiverTest {
    private val car = "AA:BB:CC:DD:EE:FF"
    private val on = "android.bluetooth.device.action.ACL_CONNECTED"
    private val off = "android.bluetooth.device.action.ACL_DISCONNECTED"

    @Test fun carConnectStartsAndDisconnectStops() {
        assertEquals(CarReceiver.Action.START, decide(on, car, car))
        assertEquals(CarReceiver.Action.STOP, decide(off, car, car))
        assertEquals(CarReceiver.Action.START, decide(on, car.lowercase(), car))
    }

    @Test fun otherDevicesAndNoCarDoNothing() {
        assertEquals(CarReceiver.Action.NONE, decide(on, "11:22:33:44:55:66", car))
        assertEquals(CarReceiver.Action.NONE, decide(on, car, null))
        assertEquals(CarReceiver.Action.NONE, decide(on, null, car))
        assertEquals(CarReceiver.Action.NONE, decide("android.intent.action.BOOT_COMPLETED", car, car))
    }

    @Test fun disconnectMatchesCaseInsensitivelyToo() {
        assertEquals(CarReceiver.Action.STOP, decide(off, car.lowercase(), car))
        assertEquals(CarReceiver.Action.STOP, decide(off, car, car.lowercase()))
    }

    @Test fun nullOrUnrelatedActionsDoNothing() {
        assertEquals(CarReceiver.Action.NONE, decide(null, car, car))
        assertEquals(CarReceiver.Action.NONE, decide("android.bluetooth.device.action.ACL_DISCONNECT_REQUESTED", car, car))
        assertEquals(CarReceiver.Action.NONE, decide(off, "11:22:33:44:55:66", car))
        assertEquals(CarReceiver.Action.NONE, decide(off, null, car))
        assertEquals(CarReceiver.Action.NONE, decide(off, car, null))
        // Prefix of the car's address isn't the car.
        assertEquals(CarReceiver.Action.NONE, decide(on, "AA:BB:CC:DD:EE", car))
    }
}

class CarStopJobTest {
    @Test fun stopsHoweverItWasStartedUnlessTheCarCameBack() {
        assertTrue(CarStopJob.shouldStop(lastConnect = 100, disconnectedAt = 200))
        assertFalse(CarStopJob.shouldStop(lastConnect = 300, disconnectedAt = 200))
        assertFalse(CarStopJob.shouldStop(lastConnect = 200, disconnectedAt = 200))
        assertFalse("no disconnect time in the job", CarStopJob.shouldStop(lastConnect = 100, disconnectedAt = 0))
    }

    @Test fun carHotspotIsRecognizedByItsAddress() {
        assertTrue(hasCarAddress(listOf("192.168.50.254", "9.9.0.1")))
        assertFalse(hasCarAddress(listOf("192.168.50.254", "10.12.3.1")))
        assertFalse(hasCarAddress(emptyList()))
    }

    @Test fun onlyAHotspotInterfaceCounts() {
        for (n in listOf("ap_br_wlan2", "wlan1", "softap0", "ap0")) assertTrue(n, isHotspotInterface(n))
        for (n in listOf("tun0", "rmnet0", "lo", "ppp0")) assertFalse(n, isHotspotInterface(n))
    }

    @Test fun aHotspotAlreadyInCarModeIsLeftAlone() {
        assertFalse(hotspotNeedsStart(on = true, carUp = true))
        assertTrue(hotspotNeedsStart(on = true, carUp = false))
        assertTrue(hotspotNeedsStart(on = false, carUp = true))
    }

    @Test fun onlyTheCarHotspotOnAndroid16AndLaterAsksFor5Ghz() {
        assertEquals(0, carHotspot5GhzChannel(sdk = 36, car = true, phoneWifiMhz = -1))
        assertEquals(0, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = -1))
        assertNull(carHotspot5GhzChannel(sdk = 35, car = true, phoneWifiMhz = -1))
        assertNull(carHotspot5GhzChannel(sdk = 37, car = false, phoneWifiMhz = -1))
    }

    @Test fun carHotspotSharesThePhonesOwn5GhzChannel() {
        assertEquals(36, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5180))
        assertEquals(40, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5200))
        assertEquals(48, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5240))
        assertEquals(149, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5745))
        assertEquals(165, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5825))
    }

    @Test fun phoneOnARadarChannelLeavesTheBandToAndroid() {
        assertNull(carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5260))
        assertNull(carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5500))
        assertNull(carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5720))
    }

    @Test fun phoneOn2Point4Or6GhzStillAsksForAny5GhzChannel() {
        assertEquals(0, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 2437))
        assertEquals(0, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5955))
    }
}
