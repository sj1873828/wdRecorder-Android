package org.fossify.voicerecorder

import org.fossify.commons.FossifyApp
import org.fossify.voicerecorder.extensions.config
import org.fossify.voicerecorder.helpers.DiagnosticLogger

class WdRecorderApp : FossifyApp() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.installUncaughtHandler(this)
        // Ensure fork/sideload/modded checks never trigger
        config.appRunCount = 1
        config.appSideloadingStatus = 2
    }
}
