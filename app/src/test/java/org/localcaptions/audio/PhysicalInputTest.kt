package org.localcaptions.audio

import android.media.AudioDeviceInfo.*
import org.junit.Assert.*
import org.junit.Test

class PhysicalInputTest {
    private fun port(type: Int, id: Int = 1, product: String = "Pixel 7 Pro") =
        physicalInput(id, type, product, "Pixel 7 Pro")

    @Test fun phonePortsKeepSavedIdsWithoutModel() {
        for (id in 1..2) assertEquals(AudioInput(id, "Микрофон телефона", ""), port(TYPE_BUILTIN_MIC, id))
    }

    @Test fun systemSourcesAreNotMicrophones() {
        for (type in listOf(TYPE_TELEPHONY, TYPE_REMOTE_SUBMIX, TYPE_BUS, TYPE_UNKNOWN, TYPE_FM_TUNER))
            assertNull(port(type))
    }

    @Test fun externalInputsRetainNamesAndIds() {
        for (id in 3..4) assertEquals(AudioInput(id, "USB-микрофон: Studio", ""), port(TYPE_USB_DEVICE, id, "Studio"))
        assertEquals("Микрофон проводной гарнитуры", port(TYPE_WIRED_HEADSET)?.name)
        for (type in listOf(TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET))
            assertEquals(AudioInput(1, "Bluetooth-микрофон: Buds", "", true), port(type, product = "Buds"))
    }
}
