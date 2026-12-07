package com.triovision.foldersync.auth

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.triovision.foldersync.data.SyncStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

class OneDriveOAuthManager(private val context: Context) {

    private val store = SyncStore(context)
    private val client = OkHttpClient()

    companion object {
        private const val BUILT_IN_CLIENT_ID = "d50ca740-c83f-4d1b-b616-12c519384f0c"
        const val REDIRECT_URI = "folderbridge://auth"
        private const val AUTH_ENDPOINT = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
        private const val TOKEN_ENDPOINT = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
        private const val SCOPES = "offline_access Files.ReadWrite User.Read"
    }

    fun startSignIn(): Result<Unit> {
        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        store.pkceCodeVerifier = verifier

        val authUri = Uri.parse(AUTH_ENDPOINT).buildUpon()
            .appendQueryParameter("client_id", BUILT_IN_CLIENT_ID)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("response_mode", "query")
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()

        return runCatching {
            val customTabs = CustomTabsIntent.Builder().build()
            customTabs.launchUrl(context, authUri)
        }
    }

    suspend fun handleAuthCallback(callbackUri: Uri): Result<String> = withContext(Dispatchers.IO) {
        val error = callbackUri.getQueryParameter("error_description")
            ?: callbackUri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            return@withContext Result.failure(IllegalStateException(error))
        }

        val code = callbackUri.getQueryParameter("code")
            ?: return@withContext Result.failure(IllegalStateException("Missing authorization code"))

        val form = FormBody.Builder()
            .add("client_id", BUILT_IN_CLIENT_ID)
            .add("scope", SCOPES)
            .add("code", code)
            .add("redirect_uri", REDIRECT_URI)
            .add("grant_type", "authorization_code")
            .add("code_verifier", store.pkceCodeVerifier)
            .build()

        exchangeToken(form)
    }

    suspend fun getValidAccessToken(): String? = withContext(Dispatchers.IO) {
        val currentToken = store.accessToken
        val now = System.currentTimeMillis()
        if (currentToken.isNotBlank() && (store.tokenExpiresAtMillis == 0L || now < store.tokenExpiresAtMillis - 60_000L)) {
            return@withContext currentToken
        }

        val refresh = store.refreshToken
        if (refresh.isBlank()) {
            return@withContext currentToken.ifBlank { null }
        }

        val form = FormBody.Builder()
            .add("client_id", BUILT_IN_CLIENT_ID)
            .add("scope", SCOPES)
            .add("refresh_token", refresh)
            .add("grant_type", "refresh_token")
            .build()

        val refreshed = exchangeToken(form)
        if (refreshed.isSuccess) store.accessToken else null
    }

    private fun exchangeToken(formBody: FormBody): Result<String> {
        return runCatching {
            val req = Request.Builder()
                .url(TOKEN_ENDPOINT)
                .post(formBody)
                .build()

            client.newCall(req).execute().use { res ->
                val bodyStr = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    throw IllegalStateException("Microsoft sign-in error (${res.code}): $bodyStr")
                }
                val json = JSONObject(bodyStr)
                val access = json.getString("access_token")
                val refresh = json.optString("refresh_token", store.refreshToken)
                val expiresIn = json.optLong("expires_in", 3600L)

                store.accessToken = access
                if (refresh.isNotBlank()) store.refreshToken = refresh
                store.tokenExpiresAtMillis = System.currentTimeMillis() + (expiresIn * 1000L)

                val profileLabel = fetchUserDisplayName(access)
                store.connectedAccountLabel = profileLabel
                profileLabel
            }
        }
    }

    private fun fetchUserDisplayName(token: String): String {
        return runCatching {
            val req = Request.Builder()
                .url("https://graph.microsoft.com/v1.0/me")
                .addHeader("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use "Microsoft OneDrive"
                val obj = JSONObject(res.body?.string().orEmpty())
                obj.optString("userPrincipalName")
                    .ifBlank { obj.optString("mail") }
                    .ifBlank { obj.optString("displayName", "Microsoft OneDrive") }
            }
        }.getOrDefault("Microsoft OneDrive")
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
