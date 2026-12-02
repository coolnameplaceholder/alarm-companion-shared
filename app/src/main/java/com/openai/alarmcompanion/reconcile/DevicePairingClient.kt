package com.openai.alarmcompanion.reconcile

import android.content.Context
import com.openai.alarmcompanion.BuildConfig
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64

internal object PairingEndpoint {
    fun configured(raw: String = BuildConfig.INSTANCE_BRIDGE_URL): URI? = runCatching {
        val endpoint = HttpUrlConnectionBridgeTransport.validateBaseUrl(raw.trim())
        require(endpoint.port == -1 || endpoint.port in 1..65535)
        if (endpoint.port == 443) URI("https", endpoint.host, null, null) else endpoint
    }.getOrNull()

    fun matches(storedOrigin: String): Boolean =
        configured()?.let { it == configured(storedOrigin) } == true
}

class DevicePairingClient(private val context: Context) {
    fun pair(pairingCode: String) {
        require(pairingCode.matches(Regex("[0-9a-f]{36}"))) { "Pairing code must be 36 lowercase hex characters" }
        val validated = requireNotNull(PairingEndpoint.configured()) { "This build has no valid pairing endpoint" }
        val url = URI(validated.toString().trimEnd('/') + "/v1/device/pair").toURL()
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "pairing_code" to ProtocolJsonString(pairingCode)
        )))
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            if (status !in 200..299) {
                throw BridgeTransportException("pairing_http_$status", "Bridge rejected pairing")
            }
            val response = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val root = StrictProtocolJson.parse(response) as? ProtocolJsonObject
                ?: throw BridgeTransportException("invalid_pairing_response", "Pairing response must be an object")
            root.requireOnly(setOf("version", "key_id", "secret_base64"))
            if (root.requireString("version") != "1") throw BridgeTransportException("invalid_pairing_response", "Unsupported version")
            val keyId = root.requireString("key_id")
            require(keyId.matches(Regex("[0-9a-f-]{36}"))) { "Invalid device key id" }
            val secret = try { Base64.getDecoder().decode(root.requireString("secret_base64")) }
                catch (e: IllegalArgumentException) { throw BridgeTransportException("invalid_pairing_response", "Invalid secret", e) }
            try {
                DeviceProtectedBridgeConfigProvider(context).save(validated.toString(), keyId, secret)
            } finally {
                secret.fill(0)
            }
        } finally {
            connection.disconnect()
        }
    }
}

