// From sherpa-onnx v2.0.3 (https://github.com/k2-fsa/sherpa-onnx, sherpa-onnx/kotlin-api/HomophoneReplacerConfig.kt.kt), unchanged below this line.
// Licensed under the Apache License, Version 2.0; see NOTICE in this folder.
package com.k2fsa.sherpa.onnx

data class HomophoneReplacerConfig(
    var dictDir: String = "", // unused
    var lexicon: String = "",
    var ruleFsts: String = "",
)
