package com.pinsaver

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPolicyTest {

    @Test
    fun `unmetered policy allows active unmetered networks such as wi-fi and ethernet`() {
        // Політика працює за можливістю NOT_METERED, а не за типом транспорту:
        // Wi-Fi, Ethernet та інші нелімітні мережі однаково дозволені.
        assertTrue(NetworkPolicy.allowsDownload(unmeteredOnly = true, hasActiveNetwork = true, isUnmetered = true))
    }

    @Test
    fun `unmetered policy blocks cellular and other metered networks`() {
        assertFalse(NetworkPolicy.allowsDownload(unmeteredOnly = true, hasActiveNetwork = true, isUnmetered = false))
    }

    @Test
    fun `unmetered policy blocks when there is no active network`() {
        assertFalse(NetworkPolicy.allowsDownload(unmeteredOnly = true, hasActiveNetwork = false, isUnmetered = false))
        // Навіть якщо прапорець isUnmetered хибно true без активної мережі — блокуємо.
        assertFalse(NetworkPolicy.allowsDownload(unmeteredOnly = true, hasActiveNetwork = false, isUnmetered = true))
    }

    @Test
    fun `policy disabled allows any network including none`() {
        assertTrue(NetworkPolicy.allowsDownload(unmeteredOnly = false, hasActiveNetwork = true, isUnmetered = false))
        assertTrue(NetworkPolicy.allowsDownload(unmeteredOnly = false, hasActiveNetwork = false, isUnmetered = false))
    }
}
