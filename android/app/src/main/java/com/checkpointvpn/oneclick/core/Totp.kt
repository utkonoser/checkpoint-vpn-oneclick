package com.checkpointvpn.oneclick.core

import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow

object Totp {
    const val DEFAULT_PERIOD = 30
    const val DEFAULT_DIGITS = 6
    const val ROLLOVER_SAFETY_MS = 2000L

    data class Secret(
        val key: ByteArray,
        val period: Int = DEFAULT_PERIOD,
        val digits: Int = DEFAULT_DIGITS,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Secret) return false
            return key.contentEquals(other.key) && period == other.period && digits == other.digits
        }

        override fun hashCode(): Int {
            var result = key.contentHashCode()
            result = 31 * result + period
            result = 31 * result + digits
            return result
        }
    }

    class TotpException(message: String) : IllegalArgumentException(message)

    fun parseSecret(raw: String): Secret {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw TotpException("TOTP secret is empty.")

        var period = DEFAULT_PERIOD
        var digits = DEFAULT_DIGITS
        var secretValue = trimmed

        if (trimmed.lowercase().startsWith("otpauth://")) {
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                throw TotpException("Invalid otpauth:// URI.")
            }
            val query = uri.rawQuery.orEmpty()
            val params = query.split("&")
                .mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null
                    else part.substring(0, idx).lowercase() to URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                }
                .toMap()
            params["secret"]?.takeIf { it.isNotBlank() }?.let { secretValue = it }
            params["period"]?.toIntOrNull()?.takeIf { it > 0 }?.let { period = it }
            params["digits"]?.toIntOrNull()?.takeIf { it > 0 }?.let { digits = it }
        }

        val key = decodeBase32(secretValue)
        if (key.size < 10) throw TotpException("TOTP secret is too short.")
        return Secret(key = key, period = period, digits = digits)
    }

    fun normalizedSecret(payload: String): String {
        val trimmed = payload.trim()
        if (trimmed.lowercase().startsWith("otpauth-migration://")) {
            throw TotpException("QR is not a standard TOTP secret or otpauth:// link.")
        }
        parseSecret(trimmed)
        return trimmed
    }

    fun code(secret: Secret, nowMs: Long = System.currentTimeMillis()): String =
        generate(secret.key, secret.digits, secret.period, nowMs / 1000L)

    fun millisRemaining(period: Int, nowMs: Long = System.currentTimeMillis()): Long {
        val periodMs = period * 1000L
        val elapsed = Math.floorMod(nowMs, periodMs)
        return periodMs - elapsed
    }

    fun generate(key: ByteArray, digits: Int, period: Int, epochSeconds: Long): String {
        val counter = Math.floorDiv(epochSeconds, period.toLong())
        val counterBytes = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val hash = mac.doFinal(counterBytes)
        val offset = hash[hash.size - 1].toInt() and 0x0f
        val binary =
            ((hash[offset].toInt() and 0x7f) shl 24) or
                ((hash[offset + 1].toInt() and 0xff) shl 16) or
                ((hash[offset + 2].toInt() and 0xff) shl 8) or
                (hash[offset + 3].toInt() and 0xff)
        val modulus = 10.0.pow(digits).toInt()
        val otp = binary % modulus
        return otp.toString().padStart(digits, '0')
    }

    fun decodeBase32(input: String): ByteArray {
        val cleaned = input.filter { !it.isWhitespace() && it != '=' }
        if (cleaned.isEmpty()) throw TotpException("TOTP secret is empty.")

        val out = ByteArray((cleaned.length * 5) / 8)
        var outIdx = 0
        var buffer = 0
        var bits = 0

        for (ch in cleaned) {
            val value = when (ch.uppercaseChar()) {
                in 'A'..'Z' -> ch.uppercaseChar() - 'A'
                in '2'..'7' -> (ch - '2') + 26
                else -> throw TotpException("TOTP secret is not valid Base32.")
            }
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[outIdx++] = ((buffer shr bits) and 0xff).toByte()
            }
        }
        return if (outIdx == out.size) out else out.copyOf(outIdx)
    }
}
