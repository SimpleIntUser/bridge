package com.phoneagent.app

import com.phoneagent.app.accessibility.UiTreeExtractor
import com.phoneagent.app.bridge.resolveCoordinates
import com.phoneagent.app.bridge.PcBridgeManager
import com.phoneagent.app.bridge.BridgeEndpoint
import com.phoneagent.app.crypto.E2eeCrypto
import com.phoneagent.app.crypto.EncryptedEnvelope
import com.phoneagent.app.data.ScreenSnapshot
import com.phoneagent.app.data.UiNodeInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.AEADBadTagException

class BridgeCoreTest {
    @Test
    fun manualAddress_keepsInterfacePortAndSecureScheme() {
        val local = BridgeEndpoint.parse(" 192.168.10.11 ")
        assertEquals("http://192.168.10.11:8765/api/pair-info", local.infoUrl)
        assertEquals("ws://192.168.10.11:8765/ws", local.socketUrl)
        assertEquals("ws://10.0.2.2:9876/ws", BridgeEndpoint.parse("http://10.0.2.2:9876/").socketUrl)
        val secure = BridgeEndpoint.parse("wss://example.org:9443/ws")
        assertEquals("https://example.org:9443/api/pair-info", secure.infoUrl)
        assertEquals("wss://example.org:9443/ws", secure.socketUrl)
    }

    @Test
    fun invalidEndpoint_isRejectedBeforeConnection() {
        listOf("", "10.0.0.1:0", "10.0.0.1:65536", "10.0.0.1:", "10.0.0.1?x=y",
            "ws://name@10.0.0.1/ws", "file:///ws", "ws://example.org/ws", "172.32.0.1",
            "10.0.0.1/other", "192.168.1.").forEach { input ->
            assertTrue(input, runCatching { BridgeEndpoint.parse(input) }.isFailure)
        }
    }

    @Test
    fun pairingToken_validatesAuthorityCodeAndSocketBeforeConfirmation() {
        fun token(ws: String, code: String = "ABC-234"): String {
            val json = """{"ws":"$ws","code":"$code","pc_pub":"x","salt":"y"}"""
            return "pa1://pair?d=" + Base64.getUrlEncoder().encodeToString(json.toByteArray())
        }
        val good = token("ws://10.0.2.2:8765/ws")
        assertTrue(PcBridgeManager.parsePairingUri(good).isSuccess)
        listOf(good.replace("//pair", "//other"), "$good&d=x", token("http://10.0.2.2/ws"),
            token("ws://10.0.2.2/ws", "A1"), token("ws://example.org/ws")).forEach {
            assertTrue(it, PcBridgeManager.parsePairingUri(it).isFailure)
        }
    }

    @Test
    fun coordinates_areInsideTheDisplay() {
        val screen = ScreenSnapshot("test", 1080, 2400, emptyList(), "")
        assertEquals(1079f to 2399f, resolveCoordinates(screen, null, 1000, 1000))
        assertNull(resolveCoordinates(screen, null, -1, 200))
        assertNull(resolveCoordinates(screen, null, 200, 1001))
        assertNull(resolveCoordinates(screen, 3, 500, 500))
    }

    @Test
    fun uiTreeFormatter_formatsNodesWithNormalizedCoordinatesAndFlags() {
        val nodes = listOf(
            UiNodeInfo(
                index = 0,
                className = "Button",
                text = "Wi-Fi",
                contentDescription = "Wi-Fi",
                viewId = "wifi_toggle",
                left = 100,
                top = 200,
                right = 500,
                bottom = 400,
                clickable = true,
                editable = false,
                scrollable = false,
                checked = true,
                focused = false
            )
        )

        val formatted = UiTreeExtractor.formatNodes(nodes, screenWidth = 1000, screenHeight = 2000)
        assertTrue(formatted.contains("[0] Button text=\"Wi-Fi\" id=wifi_toggle (click,checked) center=(300,150)"))
    }

    @Test
    fun resolveCoordinates_prefersNodeIdAndFallsBackToNormalizedCoords() {
        val snapshot = ScreenSnapshot(
            packageName = "com.android.settings",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNodeInfo(
                    index = 0,
                    className = "TextView",
                    text = "Bluetooth",
                    contentDescription = "",
                    viewId = "",
                    left = 100,
                    top = 400,
                    right = 300,
                    bottom = 600,
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    checked = null,
                    focused = false
                )
            ),
            formattedTree = ""
        )

        assertEquals(200f to 500f, resolveCoordinates(snapshot, 0, null, null))
        assertEquals(540f to 600f, resolveCoordinates(snapshot, null, 500, 250))
        val missing = resolveCoordinates(snapshot, null, null, null)
        assertNull(missing)
    }

    @Test
    fun e2ee_ecdhKeyAgreementAndAesGcmRoundtrip() {
        val phoneKp = E2eeCrypto.generateEcKeyPair()
        val pcKp = E2eeCrypto.generateEcKeyPair()
        val salt = ByteArray(16) { (it + 1).toByte() }

        val phoneKey = E2eeCrypto.deriveSessionKey(
            myKeyPair = phoneKp,
            peerPublicKeyBase64 = E2eeCrypto.encodePublicKey(pcKp),
            saltBytes = salt,
            pairingCode = "A7K-9M2"
        )
        val pcKey = E2eeCrypto.deriveSessionKey(
            myKeyPair = pcKp,
            peerPublicKeyBase64 = E2eeCrypto.encodePublicKey(phoneKp),
            saltBytes = salt,
            pairingCode = "a7k9m2"
        )

        assertArrayEquals(phoneKey, pcKey)
        assertEquals(E2eeCrypto.computeFingerprint(phoneKey), E2eeCrypto.computeFingerprint(pcKey))

        val env = E2eeCrypto.encrypt(phoneKey, "Открой YouTube на ПК", direction = "p2c", seq = 3L)
        assertEquals("Открой YouTube на ПК", E2eeCrypto.decrypt(pcKey, env))
    }

    @Test(expected = AEADBadTagException::class)
    fun e2ee_rejectsTamperedSequenceOrDirectionInAad() {
        val key = ByteArray(32) { it.toByte() }
        val env = E2eeCrypto.encrypt(key, "secret", direction = "p2c", seq = 1L)
        val tampered = env.copy(seq = 2L)
        E2eeCrypto.decrypt(key, tampered)
    }

    @Test
    fun e2ee_matchesPythonCrossPlatformTestVectorByteForByte() {
        val ikm = ByteArray(32) { (it + 1).toByte() }
        val salt = ByteArray(16) { (it + 100).toByte() }
        val info = "PhoneAgent-E2EE-v1:A7K9M2".toByteArray(StandardCharsets.UTF_8)

        val derivedKey = E2eeCrypto.hkdfSha256(ikm, salt, info, 32)
        val expectedKeyB64 = "f/8eWJL1rruhmNKV9mjSLH5vWvhxtL0PHY+tKjqlb/Y="
        assertEquals(expectedKeyB64, Base64.getEncoder().encodeToString(derivedKey))
        assertEquals("6545-62AF-9ADC-25BC", E2eeCrypto.computeFingerprint(derivedKey))

        // Decrypt ciphertext encrypted by Python pc-bridge/e2ee.py
        val pythonEnvelope = EncryptedEnvelope(
            dir = "c2p",
            seq = 5L,
            ivBase64 = "CgsMDQ4PEBESExQV",
            ctBase64 = "9aHVBsvLKWrovC853fCk+vB5gRdzhXDYXSWTfGbezvX7J+g6myMAVcKe8rCteYA1EW7WdKc014gwVyCuKuPFXArhzvdotRD5"
        )
        val decrypted = E2eeCrypto.decrypt(derivedKey, pythonEnvelope)
        assertEquals("""{"kind":"phone_prompt","prompt":"Привет с ПК!"}""", decrypted)

        // Parse pa1:// token generated by Python
        val pyToken = "pa1://pair?d=eyJ3cyI6IndzOi8vMTkyLjE2OC4xLjQyOjg3NjUvd3MiLCJwY19wdWIiOiJNRmt3RXdZSEtvWkl6ajBDQVFZSUtvWkl6ajBEQVFjRFFnQUV0ZXN0IiwiY29kZSI6IkE3SzlNMiIsInNhbHQiOiJaR1ZtWjJocGFtdHNiVzV2Y0hGeWN3PT0iLCJwY19uYW1lIjoiREVTS1RPUC1QQyJ9"
        val parsed = PcBridgeManager.parsePairingUri(pyToken).getOrThrow()
        assertEquals("ws://192.168.1.42:8765/ws", parsed.ws)
        assertEquals("A7K9M2", parsed.code)
        assertEquals("DESKTOP-PC", parsed.pcName)
    }
}
