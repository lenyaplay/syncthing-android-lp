package com.nutomic.syncthingandroid

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class SyncthingTestApi(
    private val baseUrl: String,
    private val apiKey: String
) {
    private val sslSocketFactory by lazy { createTrustAllSslContext().socketFactory }
    fun isHealthy(): Boolean = try {
        val request = request("GET", "/rest/noauth/health")
        request.first == 200
    } catch (_: IOException) {
        false
    }

    fun getDeviceId(): String {
        val (_, body) = request("GET", "/rest/system/status")
        return JSONObject(body).getString("myID")
    }

    fun getConfigDir(): String {
        val (_, body) = request("GET", "/rest/system/paths")
        return JSONObject(body).getString("baseDir-config")
    }

    fun addFolder(folderId: String, path: String, sharedWithDeviceIds: List<String>) {
        val devices = JSONArray().apply {
            sharedWithDeviceIds.forEach { id ->
                put(JSONObject().put("deviceID", id))
            }
        }
        val payload = JSONObject()
            .put("id", folderId)
            .put("label", folderId)
            .put("path", path)
            .put("type", "sendreceive")
            .put("devices", devices)

        val (code, body) = request("PUT", "/rest/config/folders/$folderId", payload.toString())
        check(code in 200..299) { "Failed to add folder '$folderId' on $baseUrl (HTTP $code): $body" }
    }

    fun getFolderStatus(folderId: String): JSONObject {
        val (code, body) = request("GET", "/rest/db/status?folder=$folderId")
        check(code == 200) { "Failed to get status for '$folderId' (HTTP $code): $body" }
        return JSONObject(body)
    }

    private fun request(method: String, path: String, jsonBody: String? = null): Pair<Int, String> {
        val conn = URI.create("$baseUrl$path").toURL().openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = sslSocketFactory
            conn.setHostnameVerifier { _, _ -> true }
        }
        return try {
            conn.requestMethod = method
            conn.connectTimeout = 2_000
            conn.readTimeout = 5_000
            conn.setRequestProperty("X-API-Key", apiKey)
            if (jsonBody != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.readText().orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private fun createTrustAllSslContext(): SSLContext {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                    Unit

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
                    Unit

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            return SSLContext.getInstance("TLS").apply {
                init(null, trustAll, SecureRandom())
            }
        }
    }
}