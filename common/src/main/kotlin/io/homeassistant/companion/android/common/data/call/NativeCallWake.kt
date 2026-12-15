package io.homeassistant.companion.android.common.data.call

import io.homeassistant.companion.android.database.server.Server
import okio.ByteString.Companion.encodeUtf8

private val WAKE_KEYS = setOf("type", "kind", "invitation_id", "expires_at_ms", "binding_id", "version")
private val WAKE_UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private val WIRE_TIME = Regex("[1-9][0-9]{0,15}")

internal fun bindingDigest(binding: String): String = binding.encodeUtf8().sha256().hex()

/** Keep only the fingerprint. A new user or device registration must receive a fresh hello. */
internal fun Server.callRegistrationKey(): String? {
    val webhook = connection.webhookId
    val owner = user.id
    return if (webhook.isNullOrBlank() || owner.isNullOrBlank()) {
        null
    } else {
        "$id:$owner:$webhook".encodeUtf8().sha256().hex()
    }
}

/** A push can only prompt connection recovery. It cannot provide caller information or answer a call. */
class NativeCallWake private constructor(val digest: String, val expiresAtMs: Long) {
    companion object {
        /** Keep malformed call envelopes out of the ordinary notification and command pipelines. */
        fun isEnvelope(data: Map<String, String>): Boolean = data["type"] == "call" ||
            ("invitation_id" in data && "binding_id" in data)

        /** Accept only an unexpired, data-only v1 start. Never persist the raw invitation or binding. */
        fun parse(data: Map<String, String>, nowMs: Long): NativeCallWake? {
            val shape = data.keys == WAKE_KEYS && data["type"] == "call" && data["kind"] == "start"
            val binding = data["binding_id"].orEmpty()
            val validIds = WAKE_UUID.matches(binding) && WAKE_UUID.matches(data["invitation_id"].orEmpty())
            if (!shape || !validIds || data["version"] != VERSION.toString()) return null
            return data["expires_at_ms"]?.takeIf(WIRE_TIME::matches)?.toLongOrNull()
                ?.takeIf { it <= MAX_SAFE_INTEGER && nowMs in 0 until it }
                ?.let { NativeCallWake(bindingDigest(binding), it) }
        }
    }
}
