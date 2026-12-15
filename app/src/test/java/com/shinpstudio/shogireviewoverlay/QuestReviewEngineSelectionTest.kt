package com.shinpstudio.shogireviewoverlay

import org.junit.Assert.assertEquals
import org.junit.Test

class QuestReviewEngineSelectionTest {
    @Test fun staysStockByDefaultOnPixel() {
        assertEquals(LabEngine.MATERIAL, LabEngines.engineFor(36, false, false))
    }
    @Test fun miniIsExplicitAndOnlyOutsideQuick() {
        assertEquals(LabEngine.MINI, LabEngines.engineFor(34, false, true))
        assertEquals(LabEngine.MATERIAL, LabEngines.engineFor(36, true, true))
        assertEquals(LabEngine.MATERIAL, LabEngines.engineFor(33, false, true))
    }
    @Test fun stockKeepsLegacyDurations() {
        for (ms in 400..3000 step 200) assertEquals(ms, LabEngines.materialBudget(ms))
        assertEquals(400, LabEngines.materialBudget(-1))
        assertEquals(3000, LabEngines.materialBudget(4000))
    }
}
