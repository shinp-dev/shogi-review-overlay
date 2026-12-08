package com.shinpstudio.shogireviewoverlay

import com.shinpstudio.shogireviewoverlay.AppWindowCapture.Availability
import com.shinpstudio.shogireviewoverlay.AppWindowCapture.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class AppWindowCaptureTest {
    private val portrait = Size(1080, 2400)

    @Test fun waitsUntilAndroidReportsTheSelectedAppsSize() {
        assertEquals(Availability.WAITING, Availability.forWindow(null, portrait, visible = true))
    }

    @Test fun overlaysAreAvailableOnlyWhileTheSelectedAppIsVisibleAndFullscreen() {
        assertEquals(Availability.READY, Availability.forWindow(portrait, portrait, visible = true))
        assertEquals(Availability.HIDDEN, Availability.forWindow(portrait, portrait, visible = false))
        val splitScreen = Size(1080, 1200)
        assertEquals(Availability.WINDOWED, Availability.forWindow(splitScreen, portrait, visible = true))
    }

    @Test fun rotationRequiresMatchingDimensionsBeforeReusingTheScreenCoordinates() {
        val landscape = Size(2400, 1080)
        assertEquals(Availability.WINDOWED, Availability.forWindow(portrait, landscape, visible = true))
        assertEquals(Availability.READY, Availability.forWindow(landscape, landscape, visible = true))
    }
}
