package org.fossify.voicerecorder.interfaces

import android.net.Uri
import org.fossify.voicerecorder.helpers.LocationLookupHelper
import java.io.File

interface MemoryHostActivity {
    fun requestCaptureGps(onResult: (LocationLookupHelper.GpsResult?) -> Unit)
    fun requestTakePhoto(onResult: (File?) -> Unit)
    fun requestPickImages(allowMultiple: Boolean, onResult: (List<Uri>) -> Unit)
    fun requestPickFiles(onResult: (List<Uri>) -> Unit)
    fun requestBluetoothConnectPermission(onResult: (Boolean) -> Unit)
}
