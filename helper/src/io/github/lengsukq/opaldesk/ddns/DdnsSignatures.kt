package io.github.lengsukq.opaldesk.ddns

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object DdnsSignatures {
    fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
        .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
    fun query(values: Map<String, String>): String = values.toSortedMap().entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
    private fun bytes(s: String) = s.toByteArray(StandardCharsets.UTF_8)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    private fun sha256(s: String) = hex(MessageDigest.getInstance("SHA-256").digest(bytes(s)))
    private fun hmac(algorithm: String, key: ByteArray, message: String): ByteArray = Mac.getInstance(algorithm).run {
        init(SecretKeySpec(key, algorithm))
        doFinal(bytes(message))
    }

    fun aliForm(action: String, params: Map<String, String>, accessId: String, secret: String, now: Instant, nonce: String): String {
        val all = params + mapOf("Action" to action, "Version" to "2015-01-09", "Format" to "JSON",
            "AccessKeyId" to accessId, "SignatureMethod" to "HMAC-SHA1", "SignatureVersion" to "1.0",
            "SignatureNonce" to nonce, "Timestamp" to DateTimeFormatter.ISO_INSTANT.format(now))
        val signing = "POST&%2F&" + encode(query(all))
        val signature = Base64.getEncoder().encodeToString(hmac("HmacSHA1", bytes("$secret&"), signing))
        return query(all + ("Signature" to signature))
    }

    fun tencentHeaders(action: String, payload: String, accessId: String, secret: String, epochSeconds: Long): Map<String, String> {
        val host = "dnspod.tencentcloudapi.com"
        val contentType = "application/json; charset=utf-8"
        val date = Instant.ofEpochSecond(epochSeconds).atOffset(ZoneOffset.UTC).toLocalDate().toString()
        val signedHeaders = "content-type;host;x-tc-action"
        val canonicalHeaders = "content-type:$contentType\nhost:$host\nx-tc-action:${action.lowercase(Locale.ROOT)}\n"
        val canonical = "POST\n/\n\n$canonicalHeaders\n$signedHeaders\n${sha256(payload)}"
        val credentialScope = "$date/dnspod/tc3_request"
        val stringToSign = "TC3-HMAC-SHA256\n$epochSeconds\n$credentialScope\n${sha256(canonical)}"
        val dayKey = hmac("HmacSHA256", bytes("TC3$secret"), date)
        val serviceKey = hmac("HmacSHA256", dayKey, "dnspod")
        val signingKey = hmac("HmacSHA256", serviceKey, "tc3_request")
        val signature = hex(hmac("HmacSHA256", signingKey, stringToSign))
        return mapOf("Content-Type" to contentType, "X-TC-Action" to action, "X-TC-Timestamp" to epochSeconds.toString(),
            "X-TC-Version" to "2021-03-23",
            "Authorization" to "TC3-HMAC-SHA256 Credential=$accessId/$credentialScope, SignedHeaders=$signedHeaders, Signature=$signature")
    }
}
