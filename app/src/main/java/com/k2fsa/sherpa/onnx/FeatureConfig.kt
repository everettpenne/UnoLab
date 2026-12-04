// From sherpa-onnx v2.0.3 (https://github.com/k2-fsa/sherpa-onnx, sherpa-onnx/kotlin-api/FeatureConfig.kt.kt), unchanged below this line.
// Licensed under the Apache License, Version 2.0; see NOTICE in this folder.
package com.k2fsa.sherpa.onnx

data class FeatureConfig(
    var sampleRate: Int = 16000,
    var featureDim: Int = 80,
    var dither: Float = 0.0f
)

fun getFeatureConfig(sampleRate: Int, featureDim: Int): FeatureConfig {
    return FeatureConfig(sampleRate = sampleRate, featureDim = featureDim)
}
