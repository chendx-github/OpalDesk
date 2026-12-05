package io.github.lengsukq.opaldesk.ddns

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import java.net.URL
import java.time.Instant
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** The only network surface: hard-coded HTTPS provider endpoints; no redirects, raw errors or credential logging. */
internal class DdnsHttpRequest(val method: String, val url: String, val headers: Map<String, String> = emptyMap(), val body: String? = null) {
    override fun toString() = "DdnsHttpRequest($method)"
}
internal fun interface DdnsTransport {
    suspend fun execute(request: DdnsHttpRequest): String
}

internal class HttpsDdnsTransport(private val active: () -> Boolean) : DdnsTransport {
    override suspend fun execute(request: DdnsHttpRequest): String = runInterruptible(Dispatchers.IO) {
        if (!active()) throw CancellationException()
        val connection = URL(request.url).openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.requestMethod = request.method
            request.headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            request.body?.let {
                val data = it.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(data.size)
                if (!active()) throw CancellationException()
                connection.outputStream.use { stream -> stream.write(data) }
            }
            if (!active()) throw CancellationException()
            if (connection.responseCode !in 200..299) throw DdnsFailure(DdnsError.API_REJECTED)
            connection.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > 256 * 1024) throw DdnsFailure(DdnsError.API_REJECTED)
                    out.write(buffer, 0, n)
                }
                out.toString("UTF-8")
            }
        } catch (e: CancellationException) { throw e }
        catch (e: DdnsFailure) { throw e }
        catch (_: Exception) { throw DdnsFailure(DdnsError.NETWORK) }
        finally { connection.disconnect() }
    }
}

/** Only modifies an existing, enabled, exact-name AAAA record. The Cloudflare proxy must already be off. */
internal class DdnsApi(private val transport: DdnsTransport) {
    suspend fun update(config: DdnsConfig, rawAddress: String) {
        val c = DdnsValidation.validate(config)
        val address = DdnsValidation.normalizeIpv6(rawAddress) ?: throw DdnsFailure(DdnsError.NO_ADDRESS)
        try {
            when (c.provider) {
                DdnsProvider.CLOUDFLARE -> cloudflare(c, address)
                DdnsProvider.ALIYUN -> aliyun(c, address)
                DdnsProvider.DNSPOD -> dnspod(c, address)
                DdnsProvider.DUCKDNS -> duckdns(c, address)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: DdnsFailure) { throw e }
        catch (_: Exception) { throw DdnsFailure(DdnsError.API_REJECTED) }
    }

    private fun checkRecord(type: String, name: String?, expected: String) {
        if (type != "AAAA" || name != expected) throw DdnsFailure(DdnsError.RECORD_MISMATCH)
    }

    private suspend fun cloudflare(c: DdnsConfig, address: String) {
        val url = "https://api.cloudflare.com/client/v4/zones/${c.zone}/dns_records/${c.recordId}"
        val headers = mapOf("Authorization" to "Bearer ${c.secret}", "Content-Type" to "application/json")
        suspend fun request(method: String, body: String? = null): JSONObject {
            val res = JSONObject(transport.execute(DdnsHttpRequest(method, url, headers, body)))
            if (!res.optBoolean("success")) throw DdnsFailure(DdnsError.API_REJECTED)
            return res.getJSONObject("result")
        }
        val record = request("GET")
        if (!record.getString("id").equals(c.recordId, ignoreCase = true)) throw DdnsFailure(DdnsError.RECORD_MISMATCH)
        checkRecord(record.getString("type"), DdnsValidation.hostname(record.getString("name")), c.hostname)
        if (record.getBoolean("proxied")) throw DdnsFailure(DdnsError.PROXIED)
        if (DdnsValidation.sameAddress(record.getString("content"), address)) return
        val updated = request("PATCH", JSONObject().put("content", address).toString())
        checkRecord(updated.getString("type"), DdnsValidation.hostname(updated.getString("name")), c.hostname)
        if (updated.getBoolean("proxied") || !DdnsValidation.sameAddress(updated.getString("content"), address)) throw DdnsFailure(DdnsError.API_REJECTED)
    }

    private suspend fun aliyun(c: DdnsConfig, address: String) {
        suspend fun request(action: String, params: Map<String, String>): JSONObject {
            val body = DdnsSignatures.aliForm(action, params, c.accessId, c.secret, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), UUID.randomUUID().toString())
            val res = JSONObject(transport.execute(DdnsHttpRequest("POST", "https://alidns.aliyuncs.com/",
                mapOf("Content-Type" to "application/x-www-form-urlencoded"), body)))
            if (res.has("Code") || !res.has("RequestId")) throw DdnsFailure(DdnsError.API_REJECTED)
            return res
        }
        val record = request("DescribeDomainRecordInfo", mapOf("RecordId" to c.recordId))
        if (record.getString("RecordId") != c.recordId) throw DdnsFailure(DdnsError.RECORD_MISMATCH)
        val rr = record.getString("RR")
        checkRecord(record.getString("Type"), DdnsValidation.recordName(record.getString("DomainName"), rr), c.hostname)
        if (record.getString("Status") != "Enable" || record.optBoolean("Locked")) throw DdnsFailure(DdnsError.DISABLED_RECORD)
        if (DdnsValidation.sameAddress(record.getString("Value"), address)) return
        val result = request("UpdateDomainRecord", mapOf("RecordId" to c.recordId, "RR" to rr, "Type" to "AAAA",
            "Value" to address, "TTL" to record.getInt("TTL").toString(), "Line" to record.getString("Line")))
        if (result.getString("RecordId") != c.recordId) throw DdnsFailure(DdnsError.API_REJECTED)
    }

    private suspend fun dnspod(c: DdnsConfig, address: String) {
        suspend fun request(action: String, payload: JSONObject): JSONObject {
            val body = payload.toString()
            val headers = DdnsSignatures.tencentHeaders(action, body, c.accessId, c.secret, Instant.now().epochSecond)
            val result = JSONObject(transport.execute(DdnsHttpRequest("POST", "https://dnspod.tencentcloudapi.com/", headers, body))).getJSONObject("Response")
            if (result.has("Error") || !result.has("RequestId")) throw DdnsFailure(DdnsError.API_REJECTED)
            return result
        }
        fun identity() = JSONObject().put("Domain", c.zone).put("RecordId", c.recordId.toLong())
        val record = request("DescribeRecord", identity()).getJSONObject("RecordInfo")
        if (record.getLong("Id") != c.recordId.toLong()) throw DdnsFailure(DdnsError.RECORD_MISMATCH)
        val rr = record.getString("SubDomain")
        checkRecord(record.getString("RecordType"), DdnsValidation.recordName(c.zone, rr), c.hostname)
        if (record.getInt("Enabled") != 1) throw DdnsFailure(DdnsError.DISABLED_RECORD)
        if (DdnsValidation.sameAddress(record.getString("Value"), address)) return
        val payload = identity().put("SubDomain", rr).put("RecordType", "AAAA")
            .put("RecordLine", record.getString("RecordLine")).put("Value", address)
            .put("TTL", record.getInt("TTL")).put("Status", "ENABLE")
        if (!record.isNull("RecordLineId")) payload.put("RecordLineId", record.getString("RecordLineId"))
        if (!record.isNull("Weight")) payload.put("Weight", record.getInt("Weight"))
        val result = request("ModifyRecord", payload)
        if (result.getLong("RecordId") != c.recordId.toLong()) throw DdnsFailure(DdnsError.API_REJECTED)
    }

    private suspend fun duckdns(c: DdnsConfig, address: String) {
        // Official spec: explicit ipv6 disables IPv4 autodetection, never send ip or clear.
        val query = DdnsSignatures.query(mapOf("domains" to c.hostname.removeSuffix(".duckdns.org"),
            "token" to c.secret, "ipv6" to address, "verbose" to "true"))
        val response = transport.execute(DdnsHttpRequest("GET", "https://www.duckdns.org/update?$query"))
        val lines = response.trim().lines()
        if (lines.firstOrNull()?.trim() != "OK" || lines.size < 4
            || !DdnsValidation.sameAddress(lines[2].trim(), address)) throw DdnsFailure(DdnsError.API_REJECTED)
    }
}
