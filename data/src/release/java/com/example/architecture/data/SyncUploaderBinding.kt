package com.example.architecture.data

import android.content.Context
import java.io.IOException

/** No production service or credentials are configured. */
internal fun createSyncUploader(context: Context): SyncUploader = SyncUploader { throw IOException("Production sync is not configured") }
