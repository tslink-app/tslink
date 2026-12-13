package app.tslink.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotLinkTest {
    @Test fun channelsFromFrequencies() {
        assertEquals(1, channelOf(2412))
        assertEquals(11, channelOf(2462))
        assertEquals(14, channelOf(2484))
        assertEquals(36, channelOf(5180))
        assertEquals(161, channelOf(5805))
        assertEquals(1, channelOf(5955))
        assertEquals(2, channelOf(5935))
        assertEquals(233, channelOf(7115))
        assertNull(channelOf(5925))
        assertNull(channelOf(-1))
        assertNull(channelOf(0))
    }

    @Test fun softApBandwidthConstantsToMegahertz() {
        assertEquals(20, widthMhz(1))
        assertEquals(20, widthMhz(2))
        assertEquals(40, widthMhz(3))
        assertEquals(80, widthMhz(4))
        assertEquals(160, widthMhz(5))
        assertEquals(160, widthMhz(6))
        assertEquals(320, widthMhz(11))
        assertEquals(0, widthMhz(0))
    }

    @Test fun noHotspotNoLabel() {
        assertNull(linkLabel(emptyList(), wifiMhz = 5500))
    }

    @Test fun hotspotAloneWithThePhoneOffWifi() {
        assertEquals("car hotspot 5 GHz channel 161, 80 MHz", linkLabel(listOf(ApInstance(5805, 80, 1)), wifiMhz = -1))
    }

    @Test fun phoneWifiOnAnotherChannelOrBand() {
        assertEquals(
            "car hotspot 2.4 GHz channel 11, 20 MHz · phone Wi-Fi 5 GHz channel 100",
            linkLabel(listOf(ApInstance(2462, 20, 1)), wifiMhz = 5500),
        )
    }

    @Test fun phoneWifiOnTheHotspotsChannel() {
        assertEquals(
            "car hotspot 5 GHz channel 40, 80 MHz · phone Wi-Fi 5 GHz channel 40 (same channel)",
            linkLabel(listOf(ApInstance(5200, 80, 1)), wifiMhz = 5200),
        )
    }

    @Test fun dualBandShowsOnlyTheSideTheCarJoined() {
        val both = listOf(ApInstance(5200, 80, 0), ApInstance(2462, 20, 1))
        assertEquals("car hotspot 2.4 GHz channel 11, 20 MHz", linkLabel(both, wifiMhz = -1))
    }

    @Test fun dualBandWithNobodyOnItShowsBothSides() {
        val both = listOf(ApInstance(5200, 80, 0), ApInstance(2462, 20, 0))
        assertEquals(
            "car hotspot 5 GHz channel 40, 80 MHz + 2.4 GHz channel 11, 20 MHz",
            linkLabel(both, wifiMhz = -1),
        )
    }

    @Test fun unknownWidthIsLeftOut() {
        assertEquals("car hotspot 5 GHz channel 36", linkLabel(listOf(ApInstance(5180, 0, 1)), wifiMhz = -1))
    }

    @Test fun aFixedChannelFallsBackToAny5GhzChannel() {
        assertEquals(emptyList<Int>(), fiveGhzAttempts(null))
        assertEquals(listOf(0), fiveGhzAttempts(0))
        assertEquals(listOf(40, 0), fiveGhzAttempts(40))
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

    @Test fun channelEdges() {
        assertEquals(48, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5240))
        assertEquals(173, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5865))
        assertEquals(0, carHotspot5GhzChannel(sdk = 37, car = true, phoneWifiMhz = 5935))
        assertNull(carHotspot5GhzChannel(sdk = 36, car = false, phoneWifiMhz = 5200))
        assertNull(carHotspot5GhzChannel(sdk = 30, car = true, phoneWifiMhz = 5200))
    }

    @Test fun hotspotOn5GhzPhoneOn2Point4Or6Ghz() {
        assertEquals(
            "car hotspot 5 GHz channel 161, 80 MHz · phone Wi-Fi 2.4 GHz channel 6",
            linkLabel(listOf(ApInstance(5805, 80, 1)), wifiMhz = 2437),
        )
        assertEquals(
            "car hotspot 5 GHz channel 161, 80 MHz · phone Wi-Fi 6 GHz channel 5",
            linkLabel(listOf(ApInstance(5805, 80, 1)), wifiMhz = 5975),
        )
    }

    @Test fun phoneOnTheSideTheCarDidNotJoinIsNotTheSameChannel() {
        val both = listOf(ApInstance(5200, 80, 0), ApInstance(2462, 20, 1))
        assertEquals(
            "car hotspot 2.4 GHz channel 11, 20 MHz · phone Wi-Fi 5 GHz channel 40",
            linkLabel(both, wifiMhz = 5200),
        )
    }
}
