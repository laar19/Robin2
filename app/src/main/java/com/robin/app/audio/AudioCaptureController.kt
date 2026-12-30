package com.robin.app.audio

import kotlinx.coroutines.flow.StateFlow
import java.io.File

interface AudioCaptureController {
    val rmsLevel: StateFlow<Float>
    var pcmCallback: ((buffer: ShortArray, readSize: Int) -> Unit)?

    fun start(): Result<File>
    fun stop(): File?
    fun cancel()
}
