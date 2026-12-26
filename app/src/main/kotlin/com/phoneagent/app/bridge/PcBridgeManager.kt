package com.phoneagent.app.bridge

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import com.phoneagent.app.accessibility.PhoneAgentAccessibilityService
import com.phoneagent.app.crypto.E2eeCrypto
import com.phoneagent.app.crypto.EncryptedBridgeVault
import com.phoneagent.app.crypto.EncryptedEnvelope
import com.phoneagent.app.crypto.PairedPcRecord
import com.phoneagent.app.accessibility.DeviceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class BridgeConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    PAIRING,
    CONNECTED,
    ERROR
}

data class BridgeUiState(
    val status: BridgeConnectionStatus = BridgeConnectionStatus.DISCONNECTED,
    val isPaired: Boolean = false,
    val pcName: String = "",
    val wsUrl: String = "",
    val fingerprint: String = "",
    val errorMessage: String? = null
)

@Serializable
data class PairingTokenPayload(
    @SerialName("ws") val ws: String,
    @SerialName("pc_pub") val pcPub: String,
    @SerialName("code") val code: String,
    @SerialName("salt") val salt: String,
    @SerialName("pc_name") val pcName: String = "ПК"
)

object PcBridgeManager {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private lateinit var appContext: Context
    private lateinit var vault: EncryptedBridgeVault

    private var rpcSession: RpcSession? = null
    private class RpcSession(val controller: PhoneRpcController) {
        val job: Job = SupervisorJob()
        val lock = Mutex()
    }

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var activeSessionKey: ByteArray? = null

    @Volatile
    private var activeRecord: PairedPcRecord? = null

    @Volatile
    private var pendingPairing: PendingPairingContext? = null

    @Volatile
    private var pendingAuthNonce: String? = null

    private var connectionAttempt = 0L
    private val sendSeq = AtomicLong(1L)
    private val lastRecvSeq = AtomicLong(0L)

    private val _state = MutableStateFlow(BridgeUiState())
    val state: StateFlow<BridgeUiState> = _state.asStateFlow()

    private data class PendingPairingContext(
        val token: PairingTokenPayload,
        val phoneKeyPair: KeyPair,
        val derivedKey: ByteArray,
        val fingerprint: String
    )

    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        vault = EncryptedBridgeVault(appContext)
        scope.launch {
            PhoneAgentAccessibilityService.isConnected.collect { sendPhoneStatus() }
        }

        val saved = vault.loadPairedPc()
        if (saved != null) {
            activeRecord = saved
            _state.value = BridgeUiState(
                status = BridgeConnectionStatus.DISCONNECTED,
                isPaired = true,
                pcName = saved.pcName,
                wsUrl = saved.wsUrl,
                fingerprint = saved.fingerprint
            )
        }
    }

    fun parsePairingUri(rawInput: String): Result<PairingTokenPayload> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Пустой токен сопряжения"))
        }
        return try {
            val encoded = when {
                trimmed.startsWith("pa1://", ignoreCase = true) -> {
                    val uri = URI(trimmed)
                    require(uri.rawAuthority.equals("pair", ignoreCase = true))
                    require(uri.rawPath.isEmpty() && uri.rawFragment == null)
                    uri.rawQuery.orEmpty().split("&").single { it.startsWith("d=") }.substring(2)
                }
                else -> trimmed
            }
            val decodedBytes = Base64.getUrlDecoder().decode(encoded.trim())
            val payloadStr = String(decodedBytes, StandardCharsets.UTF_8)
            val payload = json.decodeFromString(PairingTokenPayload.serializer(), payloadStr)
            val endpoint = BridgeEndpoint.parse(payload.ws, token = true)
            require(E2eeCrypto.normalizePairingCode(payload.code).length == 6)
            Result.success(payload.copy(ws = endpoint.socketUrl))
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Неверный формат токена сопряжения: ${e.message}"))
        }
    }

    fun pairWithTokenString(rawToken: String) {
        val parsed = parsePairingUri(rawToken)
        parsed.fold(
            onSuccess = { startPairing(it) },
            onFailure = { err ->
                _state.update {
                    it.copy(
                        errorMessage = err.message ?: "Ошибка разбора токена"
                    )
                }
            }
        )
    }

    @Synchronized
    fun pairManually(hostAndPort: String, pairingCode: String) {
        val cleanCode = E2eeCrypto.normalizePairingCode(pairingCode)
        val endpoint = runCatching { BridgeEndpoint.parse(hostAndPort) }.getOrNull()
        if (endpoint == null || cleanCode.length != 6) {
            _state.update {
                it.copy(errorMessage = "Укажите локальный IP и порт ПК (192.168.1.10:8765) и код из 6 символов")
            }
            return
        }

        disconnectSocketOnly()
        val attempt = connectionAttempt
        _state.update {
            it.copy(status = BridgeConnectionStatus.PAIRING, errorMessage = null)
        }

        scope.launch {
            try {
                val req = Request.Builder()
                    .url(endpoint.infoUrl)
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("ПК отклонил запрос (${resp.code}): $body")
                    }
                    val obj = json.parseToJsonElement(body).jsonObject
                    val pcPub = obj["pc_pub"]?.jsonPrimitive?.contentOrNull
                        ?: throw IllegalStateException("ПК не вернул публичный ключ")
                    val salt = obj["salt"]?.jsonPrimitive?.contentOrNull
                        ?: throw IllegalStateException("ПК не вернул salt")
                    val pcName = obj["pc_name"]?.jsonPrimitive?.contentOrNull ?: hostAndPort
                    // Keep the address the user reached, even on a PC with several network adapters.
                    synchronized(this@PcBridgeManager) {
                        if (attempt == connectionAttempt) {
                            startPairing(PairingTokenPayload(endpoint.socketUrl, pcPub, cleanCode, salt, pcName))
                        }
                    }
                }
            } catch (e: Exception) {
                failAttempt(attempt, "Не удалось связаться с ПК ($hostAndPort): ${e.message}")
            }
        }
    }

    @Synchronized
    private fun failAttempt(attempt: Long, message: String) {
        if (attempt != connectionAttempt) return
        disconnectSocketOnly()
        _state.update { it.copy(status = BridgeConnectionStatus.ERROR, errorMessage = message) }
    }

    @Synchronized
    internal fun startPairing(token: PairingTokenPayload) {
        disconnectSocketOnly()
        val attempt = connectionAttempt
        _state.update {
            it.copy(
                status = BridgeConnectionStatus.PAIRING,
                pcName = token.pcName,
                wsUrl = token.ws,
                errorMessage = null
            )
        }

        scope.launch {
            try {
                val phoneKeyPair = E2eeCrypto.generateEcKeyPair()
                val saltBytes = Base64.getDecoder().decode(token.salt)
                val derivedKey = E2eeCrypto.deriveSessionKey(
                    myKeyPair = phoneKeyPair,
                    peerPublicKeyBase64 = token.pcPub,
                    saltBytes = saltBytes,
                    pairingCode = token.code
                )
                val fingerprint = E2eeCrypto.computeFingerprint(derivedKey)
                synchronized(this@PcBridgeManager) {
                    if (attempt != connectionAttempt) return@launch
                    pendingPairing = PendingPairingContext(token, phoneKeyPair, derivedKey, fingerprint)
                    openWebSocket(token.ws, isNewPairing = true)
                }
            } catch (e: Exception) {
                failAttempt(attempt, "Не удалось выполнить сопряжение: ${e.message}")
            }
        }
    }

    @Synchronized
    fun connectToPairedPc() {
        val saved = activeRecord ?: vault.loadPairedPc()
        if (saved == null) {
            _state.update {
                it.copy(
                    status = BridgeConnectionStatus.ERROR,
                    errorMessage = "ПК ещё не привязан. Выполните сопряжение по QR-коду или токену."
                )
            }
            return
        }
        disconnectSocketOnly()
        activeRecord = saved
        activeSessionKey = Base64.getDecoder().decode(saved.sessionKeyBase64)
        _state.update {
            it.copy(
                status = BridgeConnectionStatus.CONNECTING,
                isPaired = true,
                pcName = saved.pcName,
                wsUrl = saved.wsUrl,
                fingerprint = saved.fingerprint,
                errorMessage = null
            )
        }
        openWebSocket(saved.wsUrl, isNewPairing = false)
    }

    @Synchronized
    fun disconnect() {
        disconnectSocketOnly()
        _state.update {
            it.copy(status = BridgeConnectionStatus.DISCONNECTED, errorMessage = null)
        }
    }

    @Synchronized
    fun unpairAndResetKeys() {
        disconnectSocketOnly()
        pendingPairing = null
        activeSessionKey = null
        activeRecord = null
        if (::vault.isInitialized) {
            vault.clearPairedPc()
        }
        _state.value = BridgeUiState(status = BridgeConnectionStatus.DISCONNECTED, isPaired = false)
    }

    fun isConnected(): Boolean =
        _state.value.status == BridgeConnectionStatus.CONNECTED && webSocket != null && activeSessionKey != null

    private fun sendPhoneRpcResult(rpcId: String, ok: Boolean, data: JsonElement? = null, error: String? = null): Boolean {
        if (!isConnected()) return false
        val payload = buildJsonObject {
            put("kind", "phone_rpc_result")
            put("rpc_id", rpcId)
            put("ok", ok)
            if (data != null) put("data", data)
            if (!error.isNullOrBlank()) put("error", error)
        }
        return sendEncryptedJson(payload)
    }

    fun readBatteryPercent(): Int {
        return try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun sendPhoneStatus() {
        if (!isConnected()) return
        val battery = readBatteryPercent()
        val payload = buildJsonObject {
            put("kind", "phone_status")
            put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("battery_percent", battery)
            put("accessibility_enabled", PhoneAgentAccessibilityService.isConnected.value)
        }
        sendEncryptedJson(payload)
    }

    @Synchronized
    private fun sendEncryptedJson(payload: JsonObject): Boolean {
        if (!isConnected()) return false
        val ws = webSocket ?: return false
        val key = activeSessionKey ?: return false
        return try {
            val seq = sendSeq.getAndIncrement()
            val env = E2eeCrypto.encrypt(
                sessionKey = key,
                plaintextUtf8 = payload.toString(),
                direction = "p2c",
                seq = seq
            )
            val wire = buildJsonObject {
                put("type", "enc")
                put("dir", env.dir)
                put("seq", env.seq)
                put("iv", env.ivBase64)
                put("ct", env.ctBase64)
            }
            ws.send(wire.toString())
        } catch (_: Exception) {
            false
        }
    }

    private fun openWebSocket(wsUrl: String, isNewPairing: Boolean) {
        val request = try {
            Request.Builder().url(BridgeEndpoint.parse(wsUrl, token = true).socketUrl).build()
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    status = BridgeConnectionStatus.ERROR,
                    errorMessage = "Некорректный WebSocket URL: $wsUrl"
                )
            }
            return
        }

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            private fun withCurrent(socket: WebSocket, action: () -> Unit) {
                synchronized(PcBridgeManager) {
                    if (PcBridgeManager.webSocket === socket) action()
                }
            }

            override fun onOpen(webSocket: WebSocket, response: Response) = withCurrent(webSocket) {
                if (isNewPairing) sendPairInit(webSocket) else sendAuthInit(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) = withCurrent(webSocket) {
                handleIncomingFrame(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = withCurrent(webSocket) {
                failAttempt(connectionAttempt, "Разрыв соединения с ПК: ${t.localizedMessage ?: t.message}")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = withCurrent(webSocket) {
                disconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = withCurrent(webSocket) {
                disconnect()
            }
        })
    }

    private fun sendPairInit(ws: WebSocket) {
        val ctx = pendingPairing ?: return
        val deviceId = vault.getOrCreateDeviceId()
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val proofPayload = buildJsonObject {
            put("hello", "pair")
            put("code", E2eeCrypto.normalizePairingCode(ctx.token.code))
            put("device_id", deviceId)
        }
        val proofEnv = E2eeCrypto.encrypt(
            sessionKey = ctx.derivedKey,
            plaintextUtf8 = proofPayload.toString(),
            direction = "p2c",
            seq = 0L
        )
        val frame = buildJsonObject {
            put("type", "pair_init")
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("phone_pub", E2eeCrypto.encodePublicKey(ctx.phoneKeyPair))
            putJsonObject("proof") {
                put("dir", proofEnv.dir)
                put("seq", proofEnv.seq)
                put("iv", proofEnv.ivBase64)
                put("ct", proofEnv.ctBase64)
            }
        }
        ws.send(frame.toString())
    }

    private fun sendAuthInit(ws: WebSocket) {
        val record = activeRecord ?: return
        val key = activeSessionKey ?: return
        val nonce = E2eeCrypto.randomNonceBase64(16)
        pendingAuthNonce = nonce
        val proofPayload = buildJsonObject {
            put("auth", nonce)
            put("ts", System.currentTimeMillis())
        }
        val proofEnv = E2eeCrypto.encrypt(
            sessionKey = key,
            plaintextUtf8 = proofPayload.toString(),
            direction = "p2c",
            seq = 0L
        )
        val frame = buildJsonObject {
            put("type", "auth_init")
            put("device_id", record.deviceId)
            put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            putJsonObject("proof") {
                put("dir", proofEnv.dir)
                put("seq", proofEnv.seq)
                put("iv", proofEnv.ivBase64)
                put("ct", proofEnv.ctBase64)
            }
        }
        ws.send(frame.toString())
    }

    private fun handleIncomingFrame(rawText: String) {
        val obj = try {
            json.parseToJsonElement(rawText).jsonObject
        } catch (_: Exception) {
            return
        }

        when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
            "pair_ack" -> handlePairAck(obj)
            "auth_ack" -> handleAuthAck(obj)
            "enc" -> if (isConnected()) handleEncryptedFrame(obj)
            "error" -> {
                val msg = (obj["message"] as? JsonPrimitive)?.contentOrNull ?: "Ошибка протокола на стороне ПК"
                disconnectSocketOnly()
                _state.update {
                    it.copy(status = BridgeConnectionStatus.ERROR, errorMessage = msg)
                }
            }
        }
    }

    private fun handlePairAck(obj: JsonObject) {
        val ctx = pendingPairing ?: return
        val proofObj = obj["proof"] as? JsonObject ?: return
        try {
            val env = parseEnvelope(proofObj)
            if (env.dir != "c2p" || env.seq != 0L) {
                throw SecurityException("Неверные метаданные подтверждения ПК")
            }
            val plain = E2eeCrypto.decrypt(ctx.derivedKey, env)
            val parsed = json.parseToJsonElement(plain).jsonObject
            if (parsed["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                throw SecurityException("ПК не подтвердил ключ")
            }
            val pcName = parsed["pc_name"]?.jsonPrimitive?.contentOrNull ?: ctx.token.pcName

            val record = PairedPcRecord(
                deviceId = vault.getOrCreateDeviceId(),
                pcName = pcName,
                wsUrl = ctx.token.ws,
                sessionKeyBase64 = Base64.getEncoder().encodeToString(ctx.derivedKey),
                fingerprint = ctx.fingerprint
            )
            vault.savePairedPc(record)
            activeRecord = record
            activeSessionKey = ctx.derivedKey
            pendingPairing = null
            rpcSession = RpcSession(PhoneRpcController(DeviceController(appContext)))
            sendSeq.set(1L)
            lastRecvSeq.set(0L)

            _state.value = BridgeUiState(
                status = BridgeConnectionStatus.CONNECTED,
                isPaired = true,
                pcName = record.pcName,
                wsUrl = record.wsUrl,
                fingerprint = record.fingerprint,
                errorMessage = null
            )
            sendPhoneStatus()
        } catch (e: Exception) {
            pendingPairing = null
            disconnectSocketOnly()
            _state.update {
                it.copy(
                    status = BridgeConnectionStatus.ERROR,
                    errorMessage = "Проверка E2EE-ключа ПК не пройдена: ${e.message}"
                )
            }
        }
    }

    private fun handleAuthAck(obj: JsonObject) {
        val key = activeSessionKey ?: return
        val expectedNonce = pendingAuthNonce ?: return
        val proofObj = obj["proof"] as? JsonObject ?: return
        try {
            val env = parseEnvelope(proofObj)
            if (env.dir != "c2p" || env.seq != 0L) {
                throw SecurityException("Неверный заголовок auth_ack")
            }
            val plain = E2eeCrypto.decrypt(key, env)
            val parsed = json.parseToJsonElement(plain).jsonObject
            if (parsed["ok"]?.jsonPrimitive?.booleanOrNull != true ||
                parsed["nonce"]?.jsonPrimitive?.contentOrNull != expectedNonce
            ) {
                throw SecurityException("Несоответствие nonce при аутентификации ПК")
            }
            pendingAuthNonce = null
            rpcSession = RpcSession(PhoneRpcController(DeviceController(appContext)))
            sendSeq.set(1L)
            lastRecvSeq.set(0L)
            _state.update {
                it.copy(status = BridgeConnectionStatus.CONNECTED, errorMessage = null)
            }
            sendPhoneStatus()
        } catch (e: Exception) {
            pendingAuthNonce = null
            disconnectSocketOnly()
            _state.update {
                it.copy(
                    status = BridgeConnectionStatus.ERROR,
                    errorMessage = "Ошибка E2EE-аутентификации: ${e.message}"
                )
            }
        }
    }

    private fun handleEncryptedFrame(obj: JsonObject) {
        val key = activeSessionKey ?: return
        try {
            val env = parseEnvelope(obj)
            if (env.dir != "c2p") return
            val prev = lastRecvSeq.get()
            if (env.seq <= prev) return
            val plaintext = E2eeCrypto.decrypt(key, env)
            lastRecvSeq.set(env.seq)

            val payload = json.parseToJsonElement(plaintext).jsonObject
            dispatchDecryptedMessage(payload)
        } catch (_: Exception) {
            // Drop invalid/tampered ciphertext silently
        }
    }

    private fun dispatchDecryptedMessage(payload: JsonObject) {
        if (payload["kind"]?.jsonPrimitive?.contentOrNull != "phone_rpc") return
        val session = rpcSession ?: return
        val rpcId = payload["rpc_id"]?.jsonPrimitive?.contentOrNull ?: return
        val method = payload["method"]?.jsonPrimitive?.contentOrNull ?: return
        val params = payload["params"] as? JsonObject ?: return
        if (rpcId.isBlank() || method.isBlank()) return
        scope.launch(session.job) {
            val result = try {
                withTimeoutOrNull(20_000L) {
                    session.lock.withLock { session.controller.execute(method, params) }
                } ?: throw IllegalStateException("Истекло время выполнения команды")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(this@PcBridgeManager) {
                    if (rpcSession === session) sendPhoneRpcResult(rpcId, false, error = e.message ?: "Ошибка MCP")
                }
                return@launch
            }
            synchronized(this@PcBridgeManager) {
                if (rpcSession === session) sendPhoneRpcResult(rpcId, true, data = result)
            }
        }
    }

    private fun parseEnvelope(obj: JsonObject): EncryptedEnvelope {
        return EncryptedEnvelope(
            dir = obj["dir"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing dir"),
            seq = obj["seq"]?.jsonPrimitive?.longOrNull
                ?: throw IllegalArgumentException("Missing seq"),
            ivBase64 = obj["iv"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing iv"),
            ctBase64 = obj["ct"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing ct")
        )
    }

    private fun disconnectSocketOnly() {
        connectionAttempt++
        rpcSession?.job?.cancel()
        rpcSession = null
        pendingPairing = null
        pendingAuthNonce = null
        activeSessionKey = null
        val ws = webSocket
        webSocket = null
        try {
            ws?.close(1000, "Client closed")
        } catch (_: Exception) {
            // Ignore
        }
    }
}
