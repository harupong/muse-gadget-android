package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BleSetupDisconnectTest {
    private val statuses = Collections.synchronizedList(mutableListOf<String>())
    private val finished = CountDownLatch(1)
    private var provision: () -> Unit = {}

    private fun scalar(last: Int) = PairingV5.keyPairFromScalar(ByteArray(32).also { it[31] = last.toByte() })

    private val controller = BleSetupController(
        pairing = PairingSession(
            nodeId = "gadget-000001",
            deviceId = "hatch-link:02:00:00:00:00:01",
            mac = "02:00:00:00:00:01",
            firmwareVersion = "1.0.0",
            sdkToken = null,
            keyGenerator = { scalar(2) },
            randomBytes = { ByteArray(16) { (it + 16).toByte() } },
        ),
        identity = GadgetIdentity(mac = "02:00:00:00:00:01"),
        version = "1.0.0",
        transport = object : BleSetupTransport {
            override fun mtu() = 163
            override fun sendPackets(packets: List<ByteArray>) = Unit
            override fun disconnect(delayMs: Long) = finished.countDown()
        },
        network = object : BleSetupNetwork {
            override fun isOnlineNow() = true
            override fun cachedOnline() = true
            override fun currentSsid(): String? = null
        },
        onStatusLog = { statuses.add(it) },
        provision = { _, _ -> provision() },
        onComplete = { finished.countDown() },
    )

    private fun send(message: JSONObject, decrypted: Boolean = false) =
        controller.handleMessage(message.toString().toByteArray(), decrypted)

    /** The handshake of the official pairing vector, up to "waiting for credentials". */
    private fun confirmPairing() {
        controller.onConnect()
        send(
            JSONObject()
                .put("action", "pairing_client_hello")
                .put("version", 5)
                .put("pairing_auth", "none")
                .put("pairing_policy", "confirm_app")
                .put("mobile_pub", PairingV5.b64UrlEncode(PairingV5.encodeUncompressedP256PublicKey(scalar(1).public)))
                .put("mobile_nonce", PairingV5.b64UrlEncode(ByteArray(16) { it.toByte() })),
        )
        send(
            JSONObject()
                .put("action", "pairing_encrypted")
                .put("session_id", "nvTyapSqQyZdB05npJn8Hw")
                .put("counter", "0")
                .put("ciphertext", "3M6fs3n6CsoKHYqTwICzefAmxtmWQpcxPDEscMbMsODAzADA")
                .put("tag", "q9aJrjbfUkpsijVR5qLiaQ"),
        )
        assertTrue(statuses.last().endsWith("認証情報を待機中..."))
    }

    private fun sendCredentials() = send(
        JSONObject()
            .put("action", "provision_v2")
            .put("ssid", "")
            .put("password", "")
            .put("access_token", "access")
            .put("refresh_token", "refresh")
            .put("token_type", "device"),
        decrypted = true,
    )

    private fun awaitFinished() = assertTrue(finished.await(5, TimeUnit.SECONDS))

    @Test fun disconnectWhileWaitingForCredentialsAsksToReconnect() {
        confirmPairing()
        controller.onDisconnect()
        assertEquals(BleSetupController.DISCONNECTED_TEXT, statuses.last())
    }

    @Test fun disconnectAfterSuccessKeepsTheCompletedMessage() {
        confirmPairing()
        sendCredentials()
        awaitFinished()
        controller.onDisconnect()
        assertEquals("ペアリング完了！", statuses.last())
    }

    @Test fun disconnectAfterFailureKeepsItsReasonUntilTheNextConnection() {
        provision = { throw ProvisionFailedException("auth_failed") }
        confirmPairing()
        sendCredentials()
        awaitFinished()
        controller.onDisconnect()
        assertEquals("プロビジョニング失敗: auth_failed", statuses.last())

        controller.onConnect()
        controller.onDisconnect()
        assertEquals(BleSetupController.DISCONNECTED_TEXT, statuses.last())
    }

    @Test fun disconnectDuringProvisioningIsNotReportedAsStorageError() {
        val started = CountDownLatch(1)
        val gone = CountDownLatch(1)
        provision = {
            started.countDown()
            gone.await(5, TimeUnit.SECONDS)
            throw ProvisionFailedException("error_storage")
        }
        confirmPairing()
        sendCredentials()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        controller.onDisconnect()
        gone.countDown()
        awaitFinished()
        assertEquals(BleSetupController.DISCONNECTED_TEXT, statuses.last())
    }
}
