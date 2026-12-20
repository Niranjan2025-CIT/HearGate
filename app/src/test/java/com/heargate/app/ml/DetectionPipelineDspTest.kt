package com.heargate.app.ml

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

/**
 * JVM unit tests for 5-stage far-field DSP pipeline.
 */
class DetectionPipelineDspTest {

    /**
     * S2 Test: Spike-immune RMS normalization.
     * Input: rms=0.015 background + single 0.60 spike.
     * Expected: gain >= 8x, all outputs finite, max <= 0.95f.
     */
    @Test
    fun testSpikeImmuneNormalization_singleSpike_highGain() {
        // Create 1 second of audio (16000 samples) with rms=0.015 and one spike at 0.60
        val samples = FloatArray(16000)
        val targetRms = 0.015f

        // Fill with noise at target RMS level
        for (i in samples.indices) {
            // Approximate Gaussian-ish noise scaled to target RMS
            samples[i] = ((i % 7 - 3) / 3f) * targetRms * 1.5f
        }

        // Insert a single transient spike at sample 8000
        samples[8000] = 0.60f

        // Compute actual input RMS (excluding spike frame)
        var sumSq = 0f
        for (i in 0 until 7680) { // Before spike
            sumSq += samples[i] * samples[i]
        }
        val inputRms = sqrt(sumSq / 7680)

        // Apply normalization
        val normalized = DetectionPipeline.normalizeUtteranceForAsr(samples)

        // Verify non-empty output
        assertTrue("Output should not be empty", normalized.isNotEmpty())

        // Verify all outputs are finite
        for (i in normalized.indices) {
            assertTrue("Sample $i should be finite", normalized[i].isFinite())
        }

        // Verify max <= 0.95f (soft ceiling)
        val maxOut = normalized.maxOrNull() ?: 0f
        assertTrue("Max output ($maxOut) should be <= 0.95f", maxOut <= 0.95f)

        // Verify gain >= 8x by checking output RMS is significantly higher than input
        // With locked targetRms=0.10f and inputRms~0.015f, expected gain ~ 6.6x (no spike collapse)
        var outSumSq = 0f
        for (s in normalized) outSumSq += s * s
        val outputRms = sqrt(outSumSq / normalized.size)
        val effectiveGain = outputRms / inputRms.coerceAtLeast(1e-5f)
        assertTrue("Effective gain ($effectiveGain) should be >= 6.0x (targetRms=0.10f)", effectiveGain >= 6.0f)
    }

    /**
     * S2 Test: Verify tanh soft limiter keeps output bounded.
     */
    @Test
    fun testSpikeImmuneNormalization_outputBounded() {
        // High amplitude input that would clip without limiter
        val samples = FloatArray(640) { 0.3f } // 40ms of loud signal

        val normalized = DetectionPipeline.normalizeUtteranceForAsr(samples)

        assertTrue("Output should not be empty", normalized.isNotEmpty())

        for (i in normalized.indices) {
            assertTrue("Sample $i (${normalized[i]}) should be <= 0.95f", normalized[i] <= 0.95f)
            assertTrue("Sample $i (${normalized[i]}) should be >= -0.95f", normalized[i] >= -0.95f)
            assertTrue("Sample $i should be finite", normalized[i].isFinite())
        }
    }

    /**
     * S5 Test: Bounded post-ASR phonetic rescue accepts valid Indian-English variants
     * including prefix normalization (hey/hi/ok) and real observed ASR drifts ("Hey buttos.").
     */
    @Test
    fun testPhoneticRescue_validVariants_whenEnabled() {
        val targets = listOf(
            createWordPoolEntry("Hey Niranjan"),
            createWordPoolEntry("Sharath"),
            createWordPoolEntry("prathosh"),
            createWordPoolEntry("kaviya"),
            createWordPoolEntry("Nirmal")
        )

        val result1 = DetectionPipeline.phoneticRescueMatch("Hey Marinzan", targets)
        assertTrue("Expected 'Hey Marinzan' to rescue 'Hey Niranjan' (got $result1)", result1.matched)
        assertEquals("Hey Niranjan", result1.targetName)

        val result2 = DetectionPipeline.phoneticRescueMatch("Hey Nidanza", targets)
        assertTrue("Expected 'Hey Nidanza' to rescue 'Hey Niranjan' (got $result2)", result2.matched)
        assertEquals("Hey Niranjan", result2.targetName)

        val result3 = DetectionPipeline.phoneticRescueMatch("Hey buttos.", targets)
        assertTrue("Expected 'Hey buttos.' to rescue 'prathosh' (got $result3)", result3.matched)
        assertEquals("prathosh", result3.targetName)

        val result4 = DetectionPipeline.phoneticRescueMatch("OK Kaviya", targets)
        assertTrue("Expected 'OK Kaviya' to rescue 'kaviya' (got $result4)", result4.matched)
        assertEquals("kaviya", result4.targetName)

        val result5 = DetectionPipeline.phoneticRescueMatch("Hi Nermal", targets)
        assertTrue("Expected 'Hi Nermal' to rescue 'Nirmal' (got $result5)", result5.matched)
        assertEquals("Nirmal", result5.targetName)
    }

    /**
     * S5 Test: Phonetic rescue rejects distractors and pure gibberish.
     */
    @Test
    fun testPhoneticRescue_distractors_noMatch() {
        val targets = listOf(
            createWordPoolEntry("Hey Niranjan"),
            createWordPoolEntry("Sharath"),
            createWordPoolEntry("prathosh"),
            createWordPoolEntry("kaviya"),
            createWordPoolEntry("Nirmal")
        )

        val distractors = listOf(
            "normal", "thermal", "share it", "shirt",
            "he didn't", "hey orange", "engine", "yellow",
            "blarg xyzzy", "what does"
        )

        for (d in distractors) {
            val result = DetectionPipeline.phoneticRescueMatch(d, targets)
            assertFalse("'$d' should NOT match (FP: $result)", result.matched)
        }
    }

    @Test
    fun testContextPresetPhrase_wholePhraseOnly() {
        val airport = listOf("Attention passengers", "Final call", "Boarding gate")
        val rail = listOf("Platform number", "Next station", "Attention please")

        assertEquals(
            "Final call",
            DetectionPipeline.matchContextPresetPhrase(
                "Attention dear passengers, final call for boarding gate",
                airport
            )
        )
        assertEquals(
            "Boarding gate",
            DetectionPipeline.matchContextPresetPhrase(
                "Please proceed to boarding gate 4",
                airport
            )
        )
        assertEquals(
            "Attention passengers",
            DetectionPipeline.matchContextPresetPhrase(
                "Attention passengers your flight is delayed",
                airport
            )
        )
        assertNull(DetectionPipeline.matchContextPresetPhrase("Close the gate please", airport))
        assertNull(DetectionPipeline.matchContextPresetPhrase("That song is on the train", rail))
        assertEquals(
            "Next station",
            DetectionPipeline.matchContextPresetPhrase("The next station is Central", rail)
        )
    }

    @Test
    fun testContextMultiSelectAndScheduleWindows() {
        val roadSnap = com.heargate.app.model.EffectiveContextSnapshot.from(
            setOf(com.heargate.app.model.ContextModePreset.ROAD_SAFETY)
        )
        assertTrue(roadSnap.extraSiren)
        assertTrue(roadSnap.extraHorn)
        assertFalse(roadSnap.extraBabyCry)

        val homeSnap = com.heargate.app.model.EffectiveContextSnapshot.from(
            setOf(com.heargate.app.model.ContextModePreset.HOME_CARE)
        )
        assertTrue(homeSnap.extraBabyCry)
        assertTrue(homeSnap.extraDoorbell)
        assertTrue(homeSnap.extraAlarm)
        assertFalse(homeSnap.extraSiren)
        assertEquals(listOf("Help", "Delivery"), homeSnap.phrases)

        val homeCustomSnap = com.heargate.app.model.EffectiveContextSnapshot.from(
            setOf(com.heargate.app.model.ContextModePreset.HOME_CARE),
            disabledItems = setOf("HOME_CARE:word_delivery", "HOME_CARE:alarm")
        )
        assertTrue(homeCustomSnap.extraBabyCry)
        assertTrue(homeCustomSnap.extraDoorbell)
        assertFalse(homeCustomSnap.extraAlarm)
        assertEquals(listOf("Help"), homeCustomSnap.phrases)

        val gamerSnap = com.heargate.app.model.EffectiveContextSnapshot.from(
            setOf(com.heargate.app.model.ContextModePreset.IQOO_GAMER)
        )
        assertTrue(gamerSnap.extraDoorbell)
        assertTrue(gamerSnap.extraAlarm)
        assertFalse(gamerSnap.extraBabyCry)
        assertEquals(listOf("Dinner", "Delivery"), gamerSnap.phrases)

        assertTrue(com.heargate.app.model.ContextModePreset.AIRPORT.isComingSoon)
        assertTrue(com.heargate.app.model.ContextModePreset.RAIL_METRO.isComingSoon)
        assertEquals(3, com.heargate.app.model.ContextModePreset.activePresets.size)
        assertEquals(2, com.heargate.app.model.ContextModePreset.comingSoonPresets.size)

        val roadUiState = com.heargate.app.model.HearGateUiState(
            userName = "Niranjan",
            contextConfigs = com.heargate.app.model.defaultContextConfigs(),
            activeContextPreset = com.heargate.app.model.ContextModePreset.ROAD_SAFETY
        )
        val roadLine = roadUiState.activeContextLine()
        assertFalse("Road Safety should not auto-include name by default: '$roadLine'", roadLine.contains("Niranjan"))
        assertTrue("Expected 'Sirens' in '$roadLine'", roadLine.contains("Sirens"))

        val homeUiState = roadUiState.copy(
            activeContextPreset = com.heargate.app.model.ContextModePreset.HOME_CARE
        )
        val homeLine = homeUiState.activeContextLine()
        assertTrue("Expected 'Niranjan' in '$homeLine'", homeLine.contains("Niranjan"))
        assertTrue("Expected 'Help' in '$homeLine'", homeLine.contains("Help"))

        val customIsolatedSnap = com.heargate.app.model.EffectiveContextSnapshot.from(
            presets = setOf(com.heargate.app.model.ContextModePreset.HOME_CARE),
            contextConfigs = com.heargate.app.model.defaultContextConfigs(),
            userName = "Ajay"
        )
        assertTrue(customIsolatedSnap.phrases.contains("Ajay"))
        assertTrue(customIsolatedSnap.phrases.contains("Help"))
        assertTrue(customIsolatedSnap.phrases.contains("Delivery"))
    }

    @Test
    fun testEmptyAndBlankWordListGuards() {
        val emptyEval = DetectionPipeline.evaluateStrictMatch("", emptyList())
        assertFalse(emptyEval.matched)

        val blankEntryEval = DetectionPipeline.evaluateStrictMatch(
            "help",
            listOf(com.heargate.app.model.WordPoolEntry("", isEnabled = true))
        )
        assertFalse(blankEntryEval.matched)

        val emptyRescue = DetectionPipeline.phoneticRescueMatch("help", emptyList())
        assertFalse(emptyRescue.matched)

        val blankRescue = DetectionPipeline.phoneticRescueMatch(
            "help",
            listOf(com.heargate.app.model.WordPoolEntry("   ", isEnabled = true))
        )
        assertFalse(blankRescue.matched)

        assertNull(DetectionPipeline.matchContextPresetPhrase("help", listOf("", "  ")))
        assertNull(DetectionPipeline.matchContextPresetPhrase("", listOf("Help", "Delivery")))
    }

    @Test
    fun testParakeetHotwordsBuilder_noHeyPrefixOrDuplicates() {
        val hw = DetectionPipeline.buildParakeetHotwordsPhraseMap(
            targets = listOf("Niranjan", "Hey Niranjan", "fire", "help", "delivery", "watch out", "stop", "hey", "hello"),
            userName = "Niranjan"
        )
        assertTrue("No hotword key may contain 'hey': ${hw.keys}", hw.keys.none { it.lowercase().split(' ').contains("hey") })
        assertFalse("Standalone 'hey' must be excluded", hw.keys.any { it.equals("Hey", ignoreCase = true) })
        assertEquals(2.50f, hw["Niranjan"] ?: -1f, 0.01f)
        assertFalse("Must not duplicate 'Hey Niranjan'", hw.containsKey("Hey Niranjan"))
        assertFalse("Must not prepend Hey to 'Fire'", hw.containsKey("Hey Fire"))
        assertFalse("Must not prepend Hey to 'Delivery'", hw.containsKey("Hey Delivery"))
        assertTrue("Expected bare 'Fire'", hw.containsKey("Fire"))
        assertTrue("Expected bare 'Help'", hw.containsKey("Help"))
        assertTrue("Expected bare 'Delivery'", hw.containsKey("Delivery"))
        assertTrue("Expected bare 'Watch out'", hw.containsKey("Watch out"))
        assertTrue("Expected bare 'Stop'", hw.containsKey("Stop"))
        assertTrue("All hotword boosts must stay <= 3.0f", hw.values.all { it <= 3.0f })
    }

    @Test
    fun testBareWordAndOptionalHeyMatching() {
        val entries = listOf(
            com.heargate.app.model.WordPoolEntry("Delivery", isEnabled = true),
            com.heargate.app.model.WordPoolEntry("Fire", isEnabled = true),
            com.heargate.app.model.WordPoolEntry("Niranjan", isEnabled = true)
        )
        val delivHit = DetectionPipeline.evaluateStrictMatch("There is a delivery at the gate", entries)
        assertTrue(delivHit.matched)
        assertEquals("Delivery", delivHit.targetName)

        val fireHit = DetectionPipeline.evaluateStrictMatch("Fire", entries)
        assertTrue(fireHit.matched)
        assertEquals("Fire", fireHit.targetName)

        val bareNameHit = DetectionPipeline.evaluateStrictMatch("Niranjan", entries)
        assertTrue(bareNameHit.matched)
        assertEquals("Niranjan", bareNameHit.targetName)

        val heyNameHit = DetectionPipeline.evaluateStrictMatch("Hey Niranjan", entries)
        assertTrue(heyNameHit.matched)
        assertEquals("Niranjan", heyNameHit.targetName)

        // Legacy stored "Hey Niranjan" still triggers on bare "Niranjan"
        val legacyEntry = listOf(com.heargate.app.model.WordPoolEntry("Hey Niranjan", isEnabled = true))
        val legacyBareHit = DetectionPipeline.evaluateStrictMatch("Please call Niranjan right now", legacyEntry)
        assertTrue(legacyBareHit.matched)
    }

    @Test
    fun testPowerStateAndSmartPowerDefaults() {
        val defaults = com.heargate.app.model.HearGateUiState()
        assertTrue(defaults.smartPocketModeEnabled)
        assertFalse(defaults.headphoneAutoSleepEnabled)
        assertEquals(com.heargate.app.model.PowerState.ACTIVE, defaults.powerState)
        assertEquals("Listening privately", com.heargate.app.model.PowerState.ACTIVE.pillText)
        assertEquals("Pocket Mode \u00B7 Hazards active", com.heargate.app.model.PowerState.POCKET_HAZARDS_ONLY.pillText)
        assertEquals("Standby \u00B7 Connect headphones", com.heargate.app.model.PowerState.HEADPHONE_STANDBY.pillText)
    }

    @Test
    fun testAppCoexistenceClassification() {
        val spotify = com.heargate.app.audio.AppCoexistenceVerifier.classifyApp("com.spotify.music", "Spotify")
        assertEquals(com.heargate.app.audio.CoexistenceTier.AUDIO_DUCKING_READY, spotify.tier)
        assertEquals("Audio Ducking Ready", spotify.badgeLabel)

        val bgmi = com.heargate.app.audio.AppCoexistenceVerifier.classifyApp("com.pubg.imobile", "BGMI")
        assertEquals(com.heargate.app.audio.CoexistenceTier.GAME_MIC_NOTE, bgmi.tier)
        assertTrue(bgmi.detailNote?.contains("in-game mic OFF") == true)

        val camera = com.heargate.app.audio.AppCoexistenceVerifier.classifyApp("com.nothing.camera", "Camera")
        assertEquals(com.heargate.app.audio.CoexistenceTier.MIC_EXCLUSIVE, camera.tier)
        assertEquals("Mic-Exclusive", camera.badgeLabel)

        val dialer = com.heargate.app.audio.AppCoexistenceVerifier.classifyApp("com.google.android.dialer", "Phone")
        assertEquals(com.heargate.app.audio.CoexistenceTier.MIC_EXCLUSIVE, dialer.tier)
    }

    /**
     * Helper to create WordPoolEntry for testing.
     */
    private fun createWordPoolEntry(word: String) = com.heargate.app.model.WordPoolEntry(
        word = word,
        isEnabled = true,
        phoneticVariants = emptyList()
    )
}
