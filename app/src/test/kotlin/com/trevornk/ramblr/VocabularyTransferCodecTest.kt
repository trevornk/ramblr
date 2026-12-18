package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VocabularyTransferCodecTest {

    @Test
    fun roundtripPreservesAccentsDelimitersCaseAndOmitsInternalIds() {
        val terms = listOf("café", "naïve", "fast.ai", "C++", "FastHTML", "São Paulo")
        val corrections = listOf(
            CorrectionMapping("11111111-1111-1111-1111-111111111111", "c plus plus", "C++", null),
            CorrectionMapping("22222222-2222-2222-2222-222222222222", "cafe", "café", "com.uninstalled.app_1"),
            CorrectionMapping("33333333-3333-3333-3333-333333333333", "std::vector", "std::vector<T>", null),
        )

        val encoded = VocabularyTransferCodec.encode(terms, corrections) as TransferEncodeResult.Encoded
        val wireText = encoded.bytes.toString(Charsets.UTF_8)
        assertFalse("Internal IDs must not appear on disk", wireText.contains("11111111"))
        assertFalse("Internal ID field must not appear on disk", wireText.contains("\"id\""))

        val decoded = VocabularyTransferCodec.decode(encoded.bytes) as TransferDecodeResult.Valid
        assertEquals(VocabularyTransferCodec.FORMAT_VERSION, decoded.document.version)
        assertEquals(terms, decoded.document.terms)
        assertEquals(
            listOf(
                PortableCorrectionRule("c plus plus", "C++", null),
                PortableCorrectionRule("cafe", "café", "com.uninstalled.app_1"),
                PortableCorrectionRule("std::vector", "std::vector<T>", null),
            ),
            decoded.document.corrections,
        )
    }

    @Test
    fun rejectsDuplicateKeysInRootAndRuleObjects() {
        val rootDup = """{"version":1,"version":1,"terms":[],"corrections":[]}""".toByteArray()
        val rootRes = VocabularyTransferCodec.decode(rootDup) as TransferDecodeResult.Invalid
        assertEquals(TransferCodecError.DUPLICATE_KEY, rootRes.error)

        val ruleDup = """
            {"version":1,"terms":[],"corrections":[{"heard":"foo","heard":"bar","intended":"baz","targetPackage":null}]}
        """.trimIndent().toByteArray()
        val ruleRes = VocabularyTransferCodec.decode(ruleDup) as TransferDecodeResult.Invalid
        assertEquals(TransferCodecError.DUPLICATE_KEY, ruleRes.error)
    }

    @Test
    fun rejectsUnknownFieldsIncludingIdAndExplicitTypeMismatches() {
        val withId = """
            {"version":1,"terms":[],"corrections":[{"id":"11111111-1111-1111-1111-111111111111","heard":"foo","intended":"bar","targetPackage":null}]}
        """.trimIndent().toByteArray()
        assertEquals(
            TransferCodecError.UNKNOWN_FIELD,
            (VocabularyTransferCodec.decode(withId) as TransferDecodeResult.Invalid).error,
        )

        val stringVersion = """{"version":"1","terms":[],"corrections":[]}""".toByteArray()
        assertEquals(
            TransferCodecError.INVALID_TYPE,
            (VocabularyTransferCodec.decode(stringVersion) as TransferDecodeResult.Invalid).error,
        )

        val floatVersion = """{"version":1.0,"terms":[],"corrections":[]}""".toByteArray()
        assertEquals(
            TransferCodecError.INVALID_TYPE,
            (VocabularyTransferCodec.decode(floatVersion) as TransferDecodeResult.Invalid).error,
        )

        val unsupportedVersion = """{"version":2,"terms":[],"corrections":[]}""".toByteArray()
        assertEquals(
            TransferCodecError.UNSUPPORTED_VERSION,
            (VocabularyTransferCodec.decode(unsupportedVersion) as TransferDecodeResult.Invalid).error,
        )
    }

    @Test
    fun scopeValidationAllowsUninstalledValidPackageAndNeverBroadensBlankOrPaddedScope() {
        val valid = """
            {"version":1,"terms":[],"corrections":[{"heard":"foo","intended":"bar","targetPackage":"org.example.not_installed"}]}
        """.trimIndent().toByteArray()
        val ok = VocabularyTransferCodec.decode(valid) as TransferDecodeResult.Valid
        assertEquals("org.example.not_installed", ok.document.corrections.single().targetPackage)

        for (badScope in listOf("", "   ", " com.example.app", "com.example.app ", "notapackage", "com..bad")) {
            val payload = """
                {"version":1,"terms":[],"corrections":[{"heard":"foo","intended":"bar","targetPackage":"$badScope"}]}
            """.trimIndent().toByteArray()
            val result = VocabularyTransferCodec.decode(payload) as TransferDecodeResult.Invalid
            assertEquals("Expected INVALID_SCOPE for '$badScope'", TransferCodecError.INVALID_SCOPE, result.error)
        }
    }

    @Test
    fun rejectsMalformedEscapesUnpairedSurrogatesAndNonstandardJson() {
        val invalidTerms = listOf(
            """"\x20"""", """"\'"""", """"\u００４１"""", """"\uD800"""", """"\uDC00"""",
            """"\uD800\u0041"""", """"raw${'\n'}line"""", """"word",""",
        )
        for (term in invalidTerms) {
            val payload = """{"version":1,"terms":[$term],"corrections":[]}""".toByteArray()
            assertEquals(TransferCodecError.MALFORMED_JSON, (VocabularyTransferCodec.decode(payload) as TransferDecodeResult.Invalid).error)
        }
        val valid = """{"version":1,"terms":["\uD83D\uDE80","🛰️","a\/b"],"corrections":[]}"""
        val decoded = VocabularyTransferCodec.decode(valid.toByteArray()) as TransferDecodeResult.Valid
        assertEquals(listOf("🚀", "🛰️", "a/b"), decoded.document.terms)

        val escapedDuplicate = """{"version":1,"\u0076ersion":1,"terms":[],"corrections":[]}"""
        assertEquals(
            TransferCodecError.DUPLICATE_KEY,
            (VocabularyTransferCodec.decode(escapedDuplicate.toByteArray()) as TransferDecodeResult.Invalid).error,
        )
        for (invalid in listOf(
            """{"version":01,"terms":[],"corrections":[]}""",
            """{"version":1,"terms":[],"corrections":[]}{}""",
            """{'version':1,"terms":[],"corrections":[]}""",
            """{"version":/* comment */1,"terms":[],"corrections":[]}""",
        )) {
            assertEquals(TransferCodecError.MALFORMED_JSON, (VocabularyTransferCodec.decode(invalid.toByteArray()) as TransferDecodeResult.Invalid).error)
        }
    }

    @Test
    fun missingScopeDoesNotDefaultToGlobal() {
        val payload = """{"version":1,"terms":[],"corrections":[{"heard":"alpha","intended":"Alpha"}]}"""
        assertEquals(
            TransferCodecError.MISSING_FIELD,
            (VocabularyTransferCodec.decode(payload.toByteArray()) as TransferDecodeResult.Invalid).error,
        )
    }

    @Test
    fun rejectsInvalidUtf8OverLimitPayloadAndControlCharsInTerms() {
        val badUtf8 = byteArrayOf(0x7B, 0xFF.toByte(), 0x7D)
        assertEquals(
            TransferCodecError.INVALID_UTF8,
            (VocabularyTransferCodec.decode(badUtf8) as TransferDecodeResult.Invalid).error,
        )

        val limits = TransferLimits(maxPayloadBytes = 32)
        val tooBig = """{"version":1,"terms":["a-very-long-term-name"],"corrections":[]}""".toByteArray()
        assertEquals(
            TransferCodecError.PAYLOAD_TOO_LARGE,
            (VocabularyTransferCodec.decode(tooBig, limits) as TransferDecodeResult.Invalid).error,
        )

        val multilineTerm = """{"version":1,"terms":["line1\nline2"],"corrections":[]}""".toByteArray()
        assertEquals(
            TransferCodecError.INVALID_TERM,
            (VocabularyTransferCodec.decode(multilineTerm) as TransferDecodeResult.Invalid).error,
        )
        assertTrue(VocabularyTransferCodec.decode("""{"version":1,"terms":["  Solveit  "],"corrections":[]}""".toByteArray())
            .let { it is TransferDecodeResult.Valid && it.document.terms == listOf("Solveit") })
    }
}
