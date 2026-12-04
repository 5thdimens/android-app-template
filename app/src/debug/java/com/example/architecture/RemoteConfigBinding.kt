package com.example.architecture

import com.example.architecture.data.LocalTestConfigSource
import com.example.architecture.domain.RemoteConfigSource

internal fun remoteConfigSourceForBuild(): RemoteConfigSource = LocalTestConfigSource()
