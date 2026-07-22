package com.krossreg.frostbooksplayer.core.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceCatalogAccessTest {

    @Test
    fun `every catalog voice is exposed by its language`() {
        val selectableVoiceNames = VoiceCatalog.languageCodes()
            .flatMap(VoiceCatalog::byLanguage)
            .map(Voice::name)
            .toSet()

        assertEquals(VoiceCatalog.ALL.map(Voice::name).toSet(), selectableVoiceNames)
    }
}
