package org.pacer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pacer.motion.PaceDraft
import org.pacer.motion.PlanDraft

/**
 * The one-tap scheme cards show a name and one plain-language line per preset, looked up by
 * the preset id. A missing or blank description would show an empty grey line under the
 * name, and a Chinese table still holding the English line would read as untranslated.
 *
 * Pure JVM: it only touches the two Strings objects, so it runs without an Android runtime.
 */
class PresetDescTest {

    @Test
    fun `every step preset is described in both languages`() {
        val tables = mapOf(
            "en" to EnglishStrings.planPresetDescs,
            "zh" to ChineseStrings.planPresetDescs,
        )
        for ((language, table) in tables) {
            assertEquals(language, PlanDraft.PRESETS.map { it.id }.toSet(), table.keys)
            for ((id, desc) in table) {
                assertTrue("$language/$id is blank", desc.isNotBlank())
            }
        }
    }

    @Test
    fun `every pace preset is described in both languages`() {
        val tables = mapOf(
            "en" to EnglishStrings.pacePresetDescs,
            "zh" to ChineseStrings.pacePresetDescs,
        )
        for ((language, table) in tables) {
            assertEquals(language, PaceDraft.PRESETS.map { it.id }.toSet(), table.keys)
            for ((id, desc) in table) {
                assertTrue("$language/$id is blank", desc.isNotBlank())
            }
        }
    }

    @Test
    fun `the two languages do not reuse a description by accident`() {
        for (preset in PlanDraft.PRESETS) {
            val en = EnglishStrings.planPresetDescs.getValue(preset.id)
            val zh = ChineseStrings.planPresetDescs.getValue(preset.id)
            assertTrue("${preset.id} is untranslated ($zh)", en != zh)
        }
        for (preset in PaceDraft.PRESETS) {
            val en = EnglishStrings.pacePresetDescs.getValue(preset.id)
            val zh = ChineseStrings.pacePresetDescs.getValue(preset.id)
            assertTrue("${preset.id} is untranslated ($zh)", en != zh)
        }
    }

    @Test
    fun `the scheme heading and folds are present and translated`() {
        for (strings in listOf(EnglishStrings, ChineseStrings)) {
            assertTrue(strings.runSchemeSection.isNotBlank())
            assertTrue(strings.runSchemeHint.isNotBlank())
            assertTrue(strings.moreOptionsClosed.isNotBlank())
            assertTrue(strings.moreOptionsOpen.isNotBlank())
        }
        assertTrue(hasChinese(ChineseStrings.runSchemeSection))
        assertTrue(hasChinese(ChineseStrings.runSchemeHint))
    }

    private fun hasChinese(text: String): Boolean = text.any { it in '\u4E00'..'\u9FFF' }
}
