package com.myreader.core.skin

import org.junit.Assert.*
import org.junit.Test

class SkinContrastTest {
    @Test fun blackAndWhiteAndTransparent() {
        assertEquals(21.0, SkinContrast.ratio(0xff000000, 0xffffffff), 0.001)
        assertEquals(1.0, SkinContrast.ratio(0x00ffffff, 0xff000000), 0.001)
    }

    @Test fun changeOnlyTextWhenNecessary() {
        val light = BuiltInSkins.InkPaper.copy(textPrimaryColor = 0xfff9f9f9)
        val updated = SkinContrast.improve(light)
        assertEquals(light.copy(textPrimaryColor = 0xff000000), updated)
        assertTrue(SkinContrast.score(updated) >= 4.5)
        assertEquals(updated, SkinContrast.improve(updated))
    }

    @Test fun conflictingBackgroundsDoNotGetWorse() {
        val mixed = BuiltInSkins.InkPaper.copy(textPrimaryColor = 0xff767676,
            backgroundColor = 0xff000000, surfaceColor = 0xffffffff)
        assertEquals(mixed, SkinContrast.improve(mixed))
    }
}
