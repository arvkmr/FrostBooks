package com.krossreg.frostbooksplayer

import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the generated manifest against a botched regeneration. The values themselves come from
 * the model repository, so what is worth pinning here is that the manifest still covers every
 * asset the app downloads and that every entry is well formed -- a missing or malformed hash
 * would only surface as a failed download on a user's device.
 */
class PocketTtsAssetManifestTest {

    private val hexSha256 = Regex("^[0-9a-f]{64}$")

    @Test
    fun revisionIsAPinnedCommitRatherThanABranch() {
        assertTrue(
            "REVISION must be an immutable commit, not a branch name",
            Regex("^[0-9a-f]{40}$").matches(PocketTtsAssetManifest.REVISION),
        )
    }

    @Test
    fun everySelectableLanguageHasACompleteModelSet() {
        PocketTtsLanguage.entries.forEach { language ->
            val bytes = PocketTtsAssetManifest.modelDownloadBytes(language.modelPath)
            assertTrue(
                "${language.modelPath} has no manifest entries",
                bytes > 0,
            )
        }
    }

    @Test
    fun englishModelSetMatchesTheAdvertisedDownloadSize() {
        val bytes = PocketTtsAssetManifest.modelDownloadBytes(PocketTtsLanguage.ENGLISH.modelPath)
        val megabytes = bytes / (1024 * 1024)
        // The confirmation dialog quotes this number; a manifest that silently lost a file would
        // otherwise show a plausible-looking but wrong size.
        assertTrue("English model set is $megabytes MB, which is not plausible", megabytes in 100..250)
    }

    @Test
    fun everyModelEntryIsWellFormed() {
        val modelFiles = listOf(
            "bos_before_voice.npy",
            "bundle.json",
            "flow_lm_flow_int8.onnx",
            "flow_lm_main_int8.onnx",
            "mimi_decoder_int8.onnx",
            "mimi_encoder_int8.onnx",
            "text_conditioner_int8.onnx",
            "tokenizer.model",
        )
        PocketTtsLanguage.entries.forEach { language ->
            modelFiles.forEach { fileName ->
                val asset = PocketTtsAssetManifest.model(language.modelPath, fileName)
                    ?: error("${language.modelPath}/$fileName is missing from the manifest")
                assertTrue(
                    "${language.modelPath}/$fileName has a malformed hash: ${asset.sha256}",
                    hexSha256.matches(asset.sha256),
                )
                assertTrue("${language.modelPath}/$fileName has a non-positive size", asset.sizeBytes > 0)
            }
        }
    }

    @Test
    fun everyCatalogVoiceSourceIsCovered() {
        val missing = VoiceCatalog.ALL
            .map { it.wavUrl }
            .filter { it.isNotBlank() }
            .map { it.substringAfterLast('/') }
            .distinct()
            .filter { PocketTtsAssetManifest.voiceSource(it) == null }

        assertEquals("Voice sources missing from the manifest: $missing", emptyList<String>(), missing)
    }

    @Test
    fun voiceSourceUrlsPointAtThePinnedRevision() {
        VoiceCatalog.ALL.map { it.wavUrl }.filter { it.isNotBlank() }.forEach { url ->
            assertTrue(
                "$url is not pinned to the manifest revision",
                url.contains("/resolve/${PocketTtsAssetManifest.REVISION}/"),
            )
        }
    }
}
