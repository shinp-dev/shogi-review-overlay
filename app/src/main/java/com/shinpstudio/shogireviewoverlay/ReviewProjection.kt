package com.shinpstudio.shogireviewoverlay

import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build

internal object ReviewProjection {
    val appWindowOnly: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN

    fun consentIntent(manager: MediaProjectionManager): Intent =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN -> {
                val config = MediaProjectionConfig.Builder()
                    .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY, false)
                    .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_APP_CONTENT, false)
                    .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_APP, true)
                    .setInitiallySelectedSource(MediaProjectionConfig.PROJECTION_SOURCE_APP)
                    .build()
                manager.createScreenCaptureIntent(config)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else -> manager.createScreenCaptureIntent()
        }
}
