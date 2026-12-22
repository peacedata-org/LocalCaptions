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

    @Test fun notificationUsesRoutedPortNotProductName() {
        fun label(type: Int) = microphoneLabel(type, port(type, product = "Studio"))
        assertEquals("Определяем микрофон…", microphoneLabel(null, null))
        assertEquals("Микрофон телефона", label(TYPE_BUILTIN_MIC))
        assertEquals("Микрофон проводных наушников", label(TYPE_WIRED_HEADSET))
        for (type in listOf(TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET))
            assertEquals("Микрофон Bluetooth-наушников", label(type))
        for (type in listOf(TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_USB_ACCESSORY))
            assertEquals("USB-микрофон", label(type))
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
