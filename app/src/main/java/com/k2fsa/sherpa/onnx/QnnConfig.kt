// From sherpa-onnx v2.0.3 (https://github.com/k2-fsa/sherpa-onnx, sherpa-onnx/kotlin-api/QnnConfig.kt.kt), unchanged below this line.
// Licensed under the Apache License, Version 2.0; see NOTICE in this folder.
package com.k2fsa.sherpa.onnx

data class QnnConfig(
    var backendLib: String = "",
    var contextBinary: String = "",
    var systemLib: String = "",
    var htpPerfMode: Boolean = false,
)
