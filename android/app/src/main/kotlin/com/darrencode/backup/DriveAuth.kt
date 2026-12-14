package com.darrencode.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.system.Os
import androidx.core.net.toUri
import com.darrencode.util.Environment
import com.darrencode.util.Logger
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** A sign-in problem in plain words, safe to show on the Backup screen. */
class DriveAuthException(message: String) : Exception(message)

/**
 * Native Google Drive sign-in for backups, the same flow the bundled
 * StyxRoom scripts run in Python (`drive_auth.py`): OAuth 2.0 installed-app
 * with PKCE, the narrow `drive.file` scope, and a loopback redirect the
 * browser comes back to on this phone.
 *
 * It reuses the same OAuth client and writes the same credentials file
 * (`~/.config/darrencode/drive-credentials.json`, mode 0600, keys
 * `client_id`, `client_secret`, `refresh_token`), so a sign-in here is a
 * sign-in for `drive_sync.py` and the other way round. The client ID is
 * read from the bundled extension's `drive_oauth_client.json` at runtime;
 * it is deliberately not copied into this file, so the JSON stays the one
 * place a developer configures the client. That also means sign-in needs
 * the extension unpacked on the device, which first-run setup does; until
 * then [beginSignIn] fails with a plain message instead of a broken
 * Google page.
 *
 * The client is assumed to be a Desktop app type, which is what lets
 * Google redirect to a loopback address on any port. An Android or Web
 * client type would refuse the redirect, and no code here can fix that.
 *
 * Threading: every function here does file or network work except
 * [cancelSignIn]. [beginSignIn] is quick (one small file read, one socket
 * bind) but still belongs off the main thread. [awaitSignIn],
 * [signedInAccount] and [signOut] block; never call them on the main
 * thread. Tokens are never logged and never put in an error message.
 */
object DriveAuth {

    private const val TAG = "DriveAuth"

    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val REVOKE_URL = "https://oauth2.googleapis.com/revoke"
    private const val ABOUT_URL =
        "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)"

    /** How long [awaitSignIn] waits for the browser to come back. */
    const val DEFAULT_TIMEOUT_MILLIS = 300_000L

    private const val HTTP_TIMEOUT_MILLIS = 30_000
    private const val REVOKE_TIMEOUT_MILLIS = 10_000

    // File modes as the Python script sets them: credentials 0600 inside a
    // 0700 directory. Kotlin has no octal literals, so these are binary.
    private const val MODE_CREDENTIALS = 0b110_000_000
    private const val MODE_CREDENTIALS_DIR = 0b111_000_000

    /** One in-progress sign-in: the loopback server and its secrets. */
    private class PendingSignIn(
        val server: ServerSocket,
        val clientId: String,
        val clientSecret: String,
        val verifier: String,
        val state: String,
        val redirectUri: String,
    ) {
        @Volatile var cancelled: Boolean = false
    }

    @Volatile
    private var pending: PendingSignIn? = null

    // -- Sign-in ----------------------------------------------------------------

    /**
     * Starts a sign-in: binds the loopback port Google will redirect to
     * and returns the browser intent to open. Pass an Activity context to
     * [Intent] launching as usual; the caller does `startActivity` on the
     * returned intent, then calls [awaitSignIn] on a background thread.
     * Starting a second sign-in cancels the first.
     */
    fun beginSignIn(context: Context): Result<Intent> {
        val configFile = clientConfigFile(context)
            ?: return failure("Drive sign-in is not set up on this install yet.")
        val config = try {
            parseDriveClientConfig(configFile.readText())
        } catch (e: Exception) {
            Logger.w(TAG, "Drive client config could not be read: ${e.javaClass.simpleName}")
            null
        } ?: return failure("Drive sign-in is not set up on this install yet.")
        val (clientId, clientSecret) = config

        cancelSignIn()
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            }
        } catch (e: IOException) {
            Logger.w(TAG, "Could not open loopback port: ${e.javaClass.simpleName}")
            return failure("Could not open a local port for the sign-in reply. Try again.")
        }
        val verifier = randomUrlSafe(32)
        val state = randomUrlSafe(16)
        val redirectUri = "http://127.0.0.1:${server.localPort}"
        pending = PendingSignIn(server, clientId, clientSecret, verifier, state, redirectUri)
        val url = driveAuthUrl(clientId, redirectUri, verifier, state)
        return Result.success(Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    /**
     * Waits for the browser to come back to the loopback port, exchanges
     * the code for tokens and stores the refresh token. Blocks the calling
     * thread for up to [timeoutMillis]; never call on the main thread.
     *
     * On success the value is the masked account address (for example
     * `k***@gmail.com`) when Drive answers with one, or null when the
     * sign-in worked but the account lookup did not. On failure the
     * exception message is plain words for the Backup screen.
     */
    fun awaitSignIn(
        context: Context,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): Result<String?> {
        val session = pending
            ?: return failure("No sign-in is in progress. Tap Sign in first.")
        try {
            val code = waitForCode(session, timeoutMillis)
            val tokens = exchangeCode(session, code)
            val refreshToken = tokens.refreshToken
                ?: storedCredentials(context)?.refreshToken
                ?: throw DriveAuthException(
                    "Google did not return a sign-in token to keep. Remove DarrenCode " +
                        "at myaccount.google.com/permissions, then sign in again."
                )
            saveCredentials(
                credentialsFile(context),
                DriveCredentials(session.clientId, session.clientSecret, refreshToken),
            )
            Logger.i(TAG, "Drive sign-in finished")
            val masked = try {
                maskEmailAddress(fetchAccountEmail(tokens.accessToken))
            } catch (e: Exception) {
                // The sign-in is saved either way; the account label is a
                // nicety, and failing the whole sign-in over it would send
                // the user round the browser again for nothing.
                Logger.w(TAG, "Drive account lookup after sign-in failed: ${e.javaClass.simpleName}")
                null
            }
            return Result.success(masked)
        } catch (e: DriveAuthException) {
            return Result.failure(e)
        } catch (e: Exception) {
            Logger.w(TAG, "Drive sign-in failed: ${e.javaClass.simpleName}")
            return failure("Google sign-in failed. Check the connection and try again.")
        } finally {
            if (pending === session) pending = null
            runCatching { session.server.close() }
        }
    }

    /** Gives up on an in-progress sign-in. Safe to call when none is running. */
    fun cancelSignIn() {
        val session = pending ?: return
        pending = null
        session.cancelled = true
        runCatching { session.server.close() }
    }

    private fun waitForCode(session: PendingSignIn, timeoutMillis: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            if (session.cancelled) throw DriveAuthException("Sign-in was cancelled.")
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw DriveAuthException(
                    "Timed out waiting for the Google sign-in. " +
                        "Tap Sign in and finish in the browser."
                )
            }
            session.server.soTimeout = remaining.coerceIn(1_000L, 5_000L).toInt()
            val socket = try {
                session.server.accept()
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (session.cancelled) throw DriveAuthException("Sign-in was cancelled.")
                throw DriveAuthException("The sign-in reply could not be received. Try again.")
            }
            val query = socket.use { handleCallback(it) } ?: continue
            val error = query["error"]
            if (error != null) {
                throw DriveAuthException(
                    if (error == "access_denied") {
                        "Google sign-in was cancelled or refused. Tap Sign in to try again."
                    } else {
                        "Google sign-in failed ($error). Tap Sign in to try again."
                    }
                )
            }
            val returnedState = query["state"].orEmpty()
            val stateMatches = MessageDigest.isEqual(
                returnedState.toByteArray(Charsets.UTF_8),
                session.state.toByteArray(Charsets.UTF_8),
            )
            if (!stateMatches) {
                throw DriveAuthException(
                    "The sign-in reply did not match this attempt. Tap Sign in to try again."
                )
            }
            val code = query["code"].orEmpty()
            if (code.isEmpty()) {
                throw DriveAuthException("Google sent no sign-in code. Tap Sign in to try again.")
            }
            return code
        }
    }

    /**
     * Answers one loopback request. Returns the query parameters when the
     * request is the sign-in reply (it carries a code or an error), or
     * null for anything else (a favicon fetch, a probe), so the wait goes
     * on instead of ending on a stray request. Same rule as the Python
     * handler.
     */
    private fun handleCallback(socket: Socket): Map<String, String>? {
        socket.soTimeout = 5_000
        val requestLine = try {
            BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readLine()
        } catch (e: IOException) {
            null
        } ?: return null
        val target = requestLine.split(' ').getOrNull(1) ?: return null
        val query = parseOAuthRedirectQuery(target)
        val isCallback = "code" in query || "error" in query
        val body = if (isCallback) {
            "<html><body><h1>Signed in.</h1>" +
                "<p>You can close this tab and go back to DarrenCode.</p>" +
                "</body></html>"
        } else {
            "Not found."
        }
        val status = if (isCallback) "200 OK" else "404 Not Found"
        val bytes = body.toByteArray(Charsets.UTF_8)
        try {
            socket.getOutputStream().apply {
                write(
                    ("HTTP/1.1 $status\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                )
                write(bytes)
                flush()
            }
        } catch (e: IOException) {
            // The browser went away; the code, if any, is already parsed.
        }
        return if (isCallback) query else null
    }

    private class Tokens(val accessToken: String, val refreshToken: String?)

    private fun exchangeCode(session: PendingSignIn, code: String): Tokens {
        val params = linkedMapOf(
            "code" to code,
            "client_id" to session.clientId,
            "redirect_uri" to session.redirectUri,
            "grant_type" to "authorization_code",
            "code_verifier" to session.verifier,
        )
        if (session.clientSecret.isNotEmpty()) params["client_secret"] = session.clientSecret
        val payload = postForm(TOKEN_URL, params, "Google sign-in")
        val accessToken = payload.optString("access_token")
        if (accessToken.isEmpty()) {
            throw DriveAuthException("Google returned no access token. Tap Sign in to try again.")
        }
        return Tokens(accessToken, payload.optString("refresh_token").ifEmpty { null })
    }

    // -- Account and sign-out -----------------------------------------------------

    /** Whether a stored sign-in exists. Reads the file; no network. */
    fun isSignedIn(context: Context): Boolean = storedCredentials(context) != null

    /**
     * The masked account address for the stored sign-in, or null when
     * nobody is signed in or Drive cannot be reached. Network on the
     * calling thread; the Backup screen should treat null as "signed in,
     * account unknown" when [isSignedIn] is true, not as signed out.
     */
    fun signedInAccount(context: Context): String? {
        val credentials = storedCredentials(context) ?: return null
        return try {
            maskEmailAddress(fetchAccountEmail(refreshAccessToken(credentials)))
        } catch (e: Exception) {
            Logger.w(TAG, "Drive account lookup failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Signs out: best-effort revoke at Google, then deletes the stored
     * credentials. The delete happens even when the revoke cannot reach
     * Google, because the local sign-in is what this app controls; a
     * revoke that failed leaves the grant listed at
     * myaccount.google.com/permissions until the user removes it there.
     * Network on the calling thread. Returns true when no credentials
     * file remains.
     */
    fun signOut(context: Context): Boolean {
        cancelSignIn()
        val file = credentialsFile(context)
        val credentials = storedCredentials(context)
        if (credentials != null) {
            try {
                postForm(
                    REVOKE_URL,
                    mapOf("token" to credentials.refreshToken),
                    "Google sign-out",
                    timeoutMillis = REVOKE_TIMEOUT_MILLIS,
                    expectJson = false,
                )
            } catch (e: Exception) {
                Logger.w(TAG, "Drive revoke did not finish: ${e.javaClass.simpleName}")
            }
        }
        val deleted = !file.exists() || file.delete()
        Logger.i(TAG, "Drive sign-out finished")
        return deleted
    }

    private fun refreshAccessToken(credentials: DriveCredentials): String {
        val params = linkedMapOf(
            "client_id" to credentials.clientId,
            "refresh_token" to credentials.refreshToken,
            "grant_type" to "refresh_token",
        )
        if (credentials.clientSecret.isNotEmpty()) {
            params["client_secret"] = credentials.clientSecret
        }
        val payload = postForm(TOKEN_URL, params, "Google Drive sign-in check")
        val accessToken = payload.optString("access_token")
        if (accessToken.isEmpty()) {
            throw DriveAuthException("Google returned no access token.")
        }
        return accessToken
    }

    private fun fetchAccountEmail(accessToken: String): String? {
        val payload = getJson(ABOUT_URL, accessToken)
        return payload.optJSONObject("user")?.optString("emailAddress")?.ifEmpty { null }
    }

    // -- Files ----------------------------------------------------------------------

    internal fun credentialsFile(context: Context): File =
        File(BackupManager.homeDir(context), ".config/darrencode/drive-credentials.json")

    /**
     * The bundled extension's OAuth client config, once unpacked. Same
     * lookup as [BackupManager]'s Drive script: newest StyxRoom extension
     * directory that carries the file.
     */
    internal fun clientConfigFile(context: Context): File? {
        val extensionsDir = File(Environment.getExtensionsDir(context))
        val candidates = extensionsDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("darrencode.darrencode-superhive") }
            ?.sortedByDescending { it.name }
            ?: return null
        for (dir in candidates) {
            val config = File(dir, "scripts/drive_oauth_client.json")
            if (config.isFile) return config
        }
        return null
    }

    private fun storedCredentials(context: Context): DriveCredentials? {
        val file = credentialsFile(context)
        if (!file.isFile) return null
        return try {
            parseDriveCredentials(file.readText())
        } catch (e: Exception) {
            Logger.w(TAG, "Stored Drive credentials could not be read: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun saveCredentials(file: File, credentials: DriveCredentials) {
        val parent = file.parentFile ?: throw DriveAuthException("Could not save the sign-in.")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw DriveAuthException("Could not save the sign-in on this phone.")
        }
        chmodQuietly(parent, MODE_CREDENTIALS_DIR)
        try {
            if (!file.exists()) file.createNewFile()
            // Narrow the mode before the token lands in the file, so there
            // is no moment where it sits in a wider-readable file. Android
            // app-private storage is already 0600 by default; this keeps
            // the promise the Python script makes, and drive_sync.py
            // refuses a group- or world-readable credentials file.
            chmodQuietly(file, MODE_CREDENTIALS)
            file.writeText(driveCredentialsJson(credentials) + "\n")
            chmodQuietly(file, MODE_CREDENTIALS)
        } catch (e: IOException) {
            Logger.w(TAG, "Could not save Drive credentials: ${e.javaClass.simpleName}")
            throw DriveAuthException("Could not save the sign-in on this phone.")
        }
    }

    private fun chmodQuietly(file: File, mode: Int) {
        try {
            Os.chmod(file.absolutePath, mode)
        } catch (e: Exception) {
            Logger.w(TAG, "Could not set permissions on ${file.name}: ${e.javaClass.simpleName}")
        }
    }

    // -- HTTP -------------------------------------------------------------------------

    /**
     * POSTs a form and parses the JSON answer. Errors become plain words
     * with the HTTP status and Google's own error description when it
     * sends one; request parameters (which include tokens) are never put
     * in a message or a log.
     */
    private fun postForm(
        url: String,
        params: Map<String, String>,
        what: String,
        timeoutMillis: Int = HTTP_TIMEOUT_MILLIS,
        expectJson: Boolean = true,
    ): JSONObject {
        val connection = openConnection(url, timeoutMillis)
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.outputStream.use { it.write(formEncode(params).toByteArray(Charsets.UTF_8)) }
            return readJsonResponse(connection, what, expectJson)
        } catch (e: DriveAuthException) {
            throw e
        } catch (e: IOException) {
            throw DriveAuthException(
                "$what could not reach Google. Check the connection and try again."
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun getJson(url: String, accessToken: String): JSONObject {
        val connection = openConnection(url, HTTP_TIMEOUT_MILLIS)
        try {
            connection.requestMethod = "GET"
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            return readJsonResponse(connection, "Google Drive account check", expectJson = true)
        } catch (e: DriveAuthException) {
            throw e
        } catch (e: IOException) {
            throw DriveAuthException("Google Drive could not be reached.")
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, timeoutMillis: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMillis
            readTimeout = timeoutMillis
            setRequestProperty("User-Agent", "DarrenCode")
        }

    private fun readJsonResponse(
        connection: HttpURLConnection,
        what: String,
        expectJson: Boolean,
    ): JSONObject {
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (status !in 200..299) {
            val detail = try {
                val parsed = JSONObject(body)
                parsed.optString("error_description").ifEmpty { parsed.optString("error") }
            } catch (e: Exception) {
                ""
            }
            throw DriveAuthException(
                if (detail.isEmpty()) {
                    "$what failed (HTTP $status). Try again."
                } else {
                    "$what failed (HTTP $status): $detail"
                }
            )
        }
        if (!expectJson || body.isBlank()) return JSONObject()
        return try {
            JSONObject(body)
        } catch (e: Exception) {
            throw DriveAuthException("$what failed: Google's answer could not be read. Try again.")
        }
    }

    private fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun <T> failure(message: String): Result<T> =
        Result.failure(DriveAuthException(message))
}

/**
 * The stored Drive sign-in, in the exact shape `drive_auth.py` writes.
 * Not a data class: the generated `toString` would print the refresh
 * token into any log line that touched it.
 */
internal class DriveCredentials(
    val clientId: String,
    val clientSecret: String,
    val refreshToken: String,
) {
    override fun toString(): String =
        "DriveCredentials(clientId=$clientId, clientSecret=<redacted>, refreshToken=<redacted>)"

    override fun equals(other: Any?): Boolean =
        other is DriveCredentials &&
            clientId == other.clientId &&
            clientSecret == other.clientSecret &&
            refreshToken == other.refreshToken

    override fun hashCode(): Int {
        var result = clientId.hashCode()
        result = 31 * result + clientSecret.hashCode()
        result = 31 * result + refreshToken.hashCode()
        return result
    }
}

// -- Pure helpers, unit tested without Android --------------------------------------

/** S256 PKCE challenge for a verifier: base64url SHA-256, no padding. */
internal fun drivePkceChallenge(verifier: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

/** The Google sign-in URL, same parameters as `drive_auth.py` builds. */
internal fun driveAuthUrl(
    clientId: String,
    redirectUri: String,
    verifier: String,
    state: String,
): String {
    val params = linkedMapOf(
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "response_type" to "code",
        "scope" to "https://www.googleapis.com/auth/drive.file",
        "access_type" to "offline",
        "prompt" to "consent",
        "code_challenge" to drivePkceChallenge(verifier),
        "code_challenge_method" to "S256",
        "state" to state,
    )
    return "https://accounts.google.com/o/oauth2/v2/auth?" + formEncode(params)
}

/** `kim@example.com` becomes `k***@example.com`. Anything unusable becomes `***`. */
internal fun maskEmailAddress(email: String?): String? {
    val trimmed = email?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val at = trimmed.lastIndexOf('@')
    if (at <= 0 || at == trimmed.length - 1) return "***"
    return "${trimmed[0]}***@${trimmed.substring(at + 1)}"
}

/** The credentials file body: the three keys `drive_sync.py` reads, indented. */
internal fun driveCredentialsJson(credentials: DriveCredentials): String =
    JSONObject()
        .put("client_id", credentials.clientId)
        .put("client_secret", credentials.clientSecret)
        .put("refresh_token", credentials.refreshToken)
        .toString(2)

/**
 * Parses a credentials file body. Null when it is not JSON or carries no
 * client ID or refresh token, matching `load_stored_credentials` in the
 * Python script, which treats those as "not signed in".
 */
internal fun parseDriveCredentials(json: String): DriveCredentials? {
    val parsed = try {
        JSONObject(json)
    } catch (e: Exception) {
        return null
    }
    val clientId = parsed.optString("client_id").trim()
    val refreshToken = parsed.optString("refresh_token").trim()
    if (clientId.isEmpty() || refreshToken.isEmpty()) return null
    return DriveCredentials(clientId, parsed.optString("client_secret").trim(), refreshToken)
}

/**
 * Parses the bundled `drive_oauth_client.json`. Null when the client ID
 * is missing or still the placeholder, so sign-in refuses in plain words
 * instead of sending the user to a broken Google page.
 */
internal fun parseDriveClientConfig(json: String): Pair<String, String>? {
    val parsed = try {
        JSONObject(json)
    } catch (e: Exception) {
        return null
    }
    val clientId = parsed.optString("client_id").trim()
    if (clientId.isEmpty() || clientId == "REPLACE-ME.apps.googleusercontent.com") return null
    return clientId to parsed.optString("client_secret").trim()
}

/** Query parameters of a loopback redirect target such as `/?code=...&state=...`. */
internal fun parseOAuthRedirectQuery(target: String): Map<String, String> {
    val query = target.substringAfter('?', "")
    if (query.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val key = urlDecode(pair.substringBefore('='))
        val value = urlDecode(pair.substringAfter('=', ""))
        if (key.isNotEmpty() && key !in result) result[key] = value
    }
    return result
}

internal fun formEncode(params: Map<String, String>): String =
    params.entries.joinToString("&") { (key, value) ->
        "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
    }

private fun urlDecode(value: String): String = try {
    URLDecoder.decode(value, "UTF-8")
} catch (e: Exception) {
    value
}
