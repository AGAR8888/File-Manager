package org.fossify.filemanager

import com.github.ajalt.reprint.core.Reprint
import com.google.android.material.color.DynamicColors
import org.fossify.commons.FossifyApp

class App : FossifyApp() {
    override val isAppLockFeatureAvailable = true

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        Reprint.initialize(this)
    }
}
