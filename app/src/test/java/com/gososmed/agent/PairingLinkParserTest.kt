package com.gososmed.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingLinkParserTest {

    @Test
    fun acceptsProdAppLinkWithPlayTwaSurfaceAndReturnTo() {
        val result = PairingLinkParser.parseUri(
            "https://pair.bamsbung.id/pair-agent?env=prod&code=ab12cd34&return_to=byod&surface=play_twa",
            isDebug = false
        )
        assertTrue(result is PairingLinkParser.Result.Valid)
        val link = (result as PairingLinkParser.Result.Valid).link
        assertEquals("AB12CD34", link.code)
        assertEquals(BuildConfig.PROD_WS_URL, link.wsUrl)
        assertEquals(PairingLinkParser.TargetEnv.PROD, link.env)
        assertTrue(link.explicitEnv)
        assertEquals(PairingLinkParser.ReturnTarget.BYOD, link.returnTarget)
        assertEquals(PairingLinkParser.ClientSurface.PLAY_TWA, link.surface)
        assertEquals("https://app.bamsbung.id/byod?paired=1&source=play_twa", link.buildReturnUrl())
        assertFalse(link.requiresUserConfirmation)
    }

    @Test
    fun acceptsDevAppLinkAndMapsToDevServerAndTwaPackage() {
        val result = PairingLinkParser.parseUri(
            "https://dev-pair.bamsbung.id/pair-agent?code=DEV99887&return_to=byod",
            isDebug = false
        )
        assertTrue(result is PairingLinkParser.Result.Valid)
        val link = (result as PairingLinkParser.Result.Valid).link
        assertEquals("DEV99887", link.code)
        assertEquals(BuildConfig.DEV_WS_URL, link.wsUrl)
        assertEquals(PairingLinkParser.TargetEnv.DEV, link.env)
        assertEquals("id.bamsbung.app.dev", link.env.twaPackage)
        assertTrue(link.explicitEnv)
        assertEquals("https://dev-app.bamsbung.id/byod?paired=1", link.buildReturnUrl())
    }

    @Test
    fun rejectsUntrustedWsHostInReleaseAndDebug() {
        val releaseRes = PairingLinkParser.parseUri(
            "gososmed://pair?ws=wss%3A%2F%2Fevil.example%2Fv1%2Fagent%2Fws&code=12345678",
            isDebug = false
        )
        assertTrue(releaseRes is PairingLinkParser.Result.Rejected)
        assertEquals(
            PairingLinkParser.RejectReason.UNTRUSTED_WS_HOST,
            (releaseRes as PairingLinkParser.Result.Rejected).reason
        )

        val debugRes = PairingLinkParser.parseUri(
            "gososmed://pair?ws=wss%3A%2F%2Fevil.example%2Fv1%2Fagent%2Fws&code=12345678",
            isDebug = true
        )
        assertTrue(debugRes is PairingLinkParser.Result.Rejected)
        assertEquals(
            PairingLinkParser.RejectReason.UNTRUSTED_WS_HOST,
            (debugRes as PairingLinkParser.Result.Rejected).reason
        )
    }

    @Test
    fun rejectsCleartextWsInReleaseAndAllowsTrustedLegacyWs() {
        val cleartext = PairingLinkParser.parseUri(
            "gososmed://pair?ws=ws%3A%2F%2Fapi.bamsbung.id%2Fv1%2Fagent%2Fws&code=AB12CD34",
            isDebug = false
        )
        assertTrue(cleartext is PairingLinkParser.Result.Rejected)
        assertEquals(
            PairingLinkParser.RejectReason.INVALID_WS_SCHEME,
            (cleartext as PairingLinkParser.Result.Rejected).reason
        )

        val trustedLegacy = PairingLinkParser.parseUri(
            "gososmed://pair?ws=wss%3A%2F%2Fdev-api.bamsbung.id%2Fv1%2Fagent%2Fws&code=AB12CD34",
            isDebug = false
        )
        assertTrue(trustedLegacy is PairingLinkParser.Result.Valid)
        val link = (trustedLegacy as PairingLinkParser.Result.Valid).link
        assertEquals(BuildConfig.DEV_WS_URL, link.wsUrl)
        assertEquals(PairingLinkParser.TargetEnv.DEV, link.env)
        assertTrue(link.explicitEnv)
    }

    @Test
    fun rejectsUnexpectedWsPathOnTrustedHost() {
        val badPath = PairingLinkParser.parseUri(
            "gososmed://pair?ws=wss%3A%2F%2Fapi.bamsbung.id%2Fevil&code=AB12CD34",
            isDebug = false
        )
        assertTrue(badPath is PairingLinkParser.Result.Rejected)
        assertEquals(
            PairingLinkParser.RejectReason.INVALID_WS_PATH,
            (badPath as PairingLinkParser.Result.Rejected).reason
        )
    }

    @Test
    fun blocksOpenRedirectOnReturnTo() {
        val result = PairingLinkParser.parseUri(
            "https://pair.bamsbung.id/pair-agent?env=prod&code=AB12CD34&return_to=https%3A%2F%2Fphishing.site",
            isDebug = false
        )
        assertTrue(result is PairingLinkParser.Result.Valid)
        val link = (result as PairingLinkParser.Result.Valid).link
        assertEquals(PairingLinkParser.ReturnTarget.NONE, link.returnTarget)
        assertNull(link.buildReturnUrl())
    }

    @Test
    fun debugLanRequiresExplicitUserConfirmationAndReleaseRejectsIt() {
        val url = "gososmed://pair?ws=ws%3A%2F%2F192.168.1.50%3A8080%2Fv1%2Fagent%2Fws&code=AB12CD34"
        val releaseRes = PairingLinkParser.parseUri(url, isDebug = false)
        assertTrue(releaseRes is PairingLinkParser.Result.Rejected)

        val debugRes = PairingLinkParser.parseUri(url, isDebug = true)
        assertTrue(debugRes is PairingLinkParser.Result.Valid)
        val link = (debugRes as PairingLinkParser.Result.Valid).link
        assertTrue(link.requiresUserConfirmation)
        assertEquals("ws://192.168.1.50:8080/v1/agent/ws", link.wsUrl)
    }

    @Test
    fun rejectsMalformedCodeAndHandlesQrPayloadsSafely() {
        val badCode = PairingLinkParser.parseUri(
            "gososmed://pair?env=prod&code=bad-code!",
            isDebug = false
        )
        assertTrue(badCode is PairingLinkParser.Result.Rejected)
        assertEquals(
            PairingLinkParser.RejectReason.INVALID_CODE_FORMAT,
            (badCode as PairingLinkParser.Result.Rejected).reason
        )

        val qrAppLink = PairingLinkParser.parseQrPayload(
            "https://pair.bamsbung.id/pair-agent?env=prod&code=QR123456",
            isDebug = false
        )
        assertTrue(qrAppLink is PairingLinkParser.Result.Valid)
        assertEquals("QR123456", (qrAppLink as PairingLinkParser.Result.Valid).link.code)

        val qrRawCode = PairingLinkParser.parseQrPayload("XY98ZT76", isDebug = false)
        assertTrue(qrRawCode is PairingLinkParser.Result.Valid)
        assertFalse((qrRawCode as PairingLinkParser.Result.Valid).link.explicitEnv)

        val qrEvilUrl = PairingLinkParser.parseQrPayload("https://evil.example/pair?code=12345678", isDebug = false)
        assertTrue(qrEvilUrl is PairingLinkParser.Result.Rejected)
    }
}
