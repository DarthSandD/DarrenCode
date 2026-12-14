package com.darrencode.backup

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URLDecoder

/**
 * The Drive sign-in pieces that can be checked without a browser or a
 * network: the PKCE maths, the sign-in URL, the account masking, and the
 * credentials file shape shared with `drive_sync.py`. Token values here
 * are fixtures, and one test exists only to prove they never leak into a
 * string representation.
 */
class DriveAuthTest {

    @Test
    fun `pkce challenge matches the RFC 7636 test vector`() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            drivePkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
    }

    @Test
    fun `auth url carries the installed-app parameters`() {
        val url = driveAuthUrl(
            clientId = "client-123",
            redirectUri = "http://127.0.0.1:54321",
            verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
            state = "state-abc",
        )
        assertTrue(url.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        val params = url.substringAfter('?').split('&').associate { pair ->
            URLDecoder.decode(pair.substringBefore('='), "UTF-8") to
                URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
        }
        assertEquals("client-123", params["client_id"])
        assertEquals("http://127.0.0.1:54321", params["redirect_uri"])
        assertEquals("code", params["response_type"])
        assertEquals("https://www.googleapis.com/auth/drive.file", params["scope"])
        assertEquals("offline", params["access_type"])
        assertEquals("consent", params["prompt"])
        assertEquals("S256", params["code_challenge_method"])
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", params["code_challenge"])
        assertEquals("state-abc", params["state"])
        // The verifier itself never travels in the URL.
        assertFalse("dBjftJeZ4CVP" in url)
    }

    @Test
    fun `email masking keeps the first letter and the domain`() {
        assertEquals("k***@gmail.com", maskEmailAddress("kim@gmail.com"))
        assertEquals("a***@example.co.id", maskEmailAddress("a@example.co.id"))
        assertEquals("k***@gmail.com", maskEmailAddress("  kim@gmail.com  "))
        assertNull(maskEmailAddress(null))
        assertNull(maskEmailAddress(""))
        assertEquals("***", maskEmailAddress("not-an-email"))
        assertEquals("***", maskEmailAddress("@gmail.com"))
        assertEquals("***", maskEmailAddress("kim@"))
    }

    @Test
    fun `credentials json round trips in the shape drive_sync reads`() {
        val credentials = DriveCredentials("client-123", "", "refresh-fixture")
        val json = driveCredentialsJson(credentials)
        val parsed = JSONObject(json)
        assertEquals(
            setOf("client_id", "client_secret", "refresh_token"),
            parsed.keys().asSequence().toSet(),
        )
        assertEquals(credentials, parseDriveCredentials(json))
        assertEquals("client-123", parseDriveCredentials(json)?.clientId)
    }

    @Test
    fun `credentials without a refresh token read as not signed in`() {
        assertNull(parseDriveCredentials("""{"client_id": "x", "client_secret": ""}"""))
        assertNull(parseDriveCredentials("""{"refresh_token": "y"}"""))
        assertNull(parseDriveCredentials("not json"))
        assertNull(parseDriveCredentials("{}"))
    }

    @Test
    fun `credentials never print their tokens`() {
        val credentials = DriveCredentials("client-123", "secret-fixture", "refresh-fixture")
        val printed = credentials.toString()
        assertFalse("secret-fixture" in printed)
        assertFalse("refresh-fixture" in printed)
        assertTrue("<redacted>" in printed)
    }

    @Test
    fun `client config parses, and the placeholder refuses`() {
        assertEquals(
            "client-123" to "",
            parseDriveClientConfig("""{"client_id": "client-123", "client_secret": ""}"""),
        )
        assertEquals(
            "client-123" to "secret-fixture",
            parseDriveClientConfig("""{"client_id": "client-123", "client_secret": "secret-fixture"}"""),
        )
        assertNull(
            parseDriveClientConfig(
                """{"client_id": "REPLACE-ME.apps.googleusercontent.com", "client_secret": ""}"""
            )
        )
        assertNull(parseDriveClientConfig("""{"client_secret": ""}"""))
        assertNull(parseDriveClientConfig("not json"))
    }

    @Test
    fun `redirect query parses code, state and error, and ignores stray requests`() {
        assertEquals(
            mapOf("code" to "code-1", "state" to "state-abc"),
            parseOAuthRedirectQuery("/?code=code-1&state=state-abc"),
        )
        assertEquals(
            mapOf("error" to "access_denied"),
            parseOAuthRedirectQuery("/?error=access_denied"),
        )
        assertTrue(parseOAuthRedirectQuery("/favicon.ico").isEmpty())
        assertTrue(parseOAuthRedirectQuery("/").isEmpty())
        // Values arrive URL-encoded and are decoded once.
        assertEquals(
            mapOf("code" to "a/b+c"),
            parseOAuthRedirectQuery("/?code=a%2Fb%2Bc"),
        )
    }

    @Test
    fun `form encoding round trips`() {
        val encoded = formEncode(
            linkedMapOf(
                "grant_type" to "authorization_code",
                "redirect_uri" to "http://127.0.0.1:54321",
            )
        )
        val decoded = encoded.split('&').associate { pair ->
            URLDecoder.decode(pair.substringBefore('='), "UTF-8") to
                URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
        }
        assertEquals("authorization_code", decoded["grant_type"])
        assertEquals("http://127.0.0.1:54321", decoded["redirect_uri"])
    }
}
