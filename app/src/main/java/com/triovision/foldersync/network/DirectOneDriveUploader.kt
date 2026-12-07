package com.triovision.foldersync.network

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class DirectOneDriveUploader(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val simpleUploadLimitBytes = 4L * 1024 * 1024

    suspend fun uploadFile(
        accessToken: String,
        targetRootPath: String,
        exactFolderName: String,
        fileName: String,
        fileUri: Uri,
        mimeType: String,
        sizeBytes: Long
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanRoot = targetRootPath.trim('/')
            val cleanFolder = exactFolderName.trim('/')
            val encodedSegments = listOf(cleanRoot, cleanFolder, fileName)
                .filter { it.isNotEmpty() }
                .flatMap { it.split("/") }
                .filter { it.isNotEmpty() }
                .joinToString("/") { Uri.encode(it) }

            if (sizeBytes <= simpleUploadLimitBytes) {
                performSimpleUpload(accessToken, encodedSegments, fileUri, mimeType)
            } else {
                performChunkedUpload(accessToken, encodedSegments, fileUri, sizeBytes)
            }
        }
    }

    private fun performSimpleUpload(
        accessToken: String,
        encodedRemotePath: String,
        fileUri: Uri,
        mimeType: String
    ) {
        val url = "https://graph.microsoft.com/v1.0/me/drive/root:/$encodedRemotePath:/content"
        val body = object : RequestBody() {
            override fun contentType() = mimeType.toMediaTypeOrNull()
            override fun writeTo(sink: BufferedSink) {
                val stream = context.contentResolver.openInputStream(fileUri)
                    ?: throw IOException("Unable to open file stream for $fileUri")
                stream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        sink.write(buffer, 0, read)
                    }
                }
            }
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $accessToken")
            .put(body)
            .build()

        client.newCall(request).execute().use { res ->
            if (!res.isSuccessful) {
                throw IOException("OneDrive upload failed (${res.code}): ${res.body?.string().orEmpty()}")
            }
        }
    }

    private fun performChunkedUpload(
        accessToken: String,
        encodedRemotePath: String,
        fileUri: Uri,
        totalSize: Long
    ) {
        val sessionUrl = "https://graph.microsoft.com/v1.0/me/drive/root:/$encodedRemotePath:/createUploadSession"
        val sessionPayload = JSONObject().put(
            "item",
            JSONObject().put("@microsoft.graph.conflictBehavior", "replace")
        ).toString()

        val sessionReq = Request.Builder()
            .url(sessionUrl)
            .addHeader("Authorization", "Bearer $accessToken")
            .post(sessionPayload.toRequestBody("application/json".toMediaType()))
            .build()

        val uploadUrl: String = client.newCall(sessionReq).execute().use { res ->
            val bodyStr = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("Upload session failed (${res.code}): $bodyStr")
            }
            JSONObject(bodyStr).getString("uploadUrl")
        }

        val chunkSize = 5 * 1024 * 1024
        val stream = context.contentResolver.openInputStream(fileUri)
            ?: throw IOException("Unable to open file stream for $fileUri")

        stream.use { input ->
            val buffer = ByteArray(chunkSize)
            var offset = 0L
            while (offset < totalSize) {
                var bytesRead = 0
                while (bytesRead < chunkSize) {
                    val count = input.read(buffer, bytesRead, chunkSize - bytesRead)
                    if (count == -1) break
                    bytesRead += count
                }
                if (bytesRead <= 0) break

                val end = offset + bytesRead - 1
                val chunkBody = buffer.copyOf(bytesRead)
                    .toRequestBody("application/octet-stream".toMediaType())

                val chunkReq = Request.Builder()
                    .url(uploadUrl)
                    .addHeader("Content-Range", "bytes $offset-$end/$totalSize")
                    .put(chunkBody)
                    .build()

                client.newCall(chunkReq).execute().use { chunkRes ->
                    if (!chunkRes.isSuccessful && chunkRes.code != 202) {
                        throw IOException("Chunk upload failed (${chunkRes.code})")
                    }
                }
                offset += bytesRead
            }
        }
    }
}
