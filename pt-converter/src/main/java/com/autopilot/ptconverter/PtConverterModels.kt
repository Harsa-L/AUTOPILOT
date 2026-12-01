package com.autopilot.ptconverter

import kotlinx.serialization.Serializable

@Serializable
enum class PtPrecision(val label: String) {
  FP32("FP32 (Full Precision)"),
  FP16("FP16 (Half Weights)"),
}

@Serializable
data class PtConversionConfig(
  val precision: PtPrecision = PtPrecision.FP32,
  val inputWidth: Int = 640,
  val inputHeight: Int = 640,
  val maxArchiveSizeMb: Int = 256,
  val verifyWithLiteRt: Boolean = true,
  val fallbackNchwToNhwc: Boolean = true,
)

@Serializable
data class PtTensorInfo(
  val name: String,
  val shape: List<Int>,
  val dtype: String,
  val elementCount: Long,
) {
  fun shapeString(): String =
    if (shape.isEmpty()) "[]" else shape.joinToString("×", prefix = "[", postfix = "]")
}

@Serializable
data class PtArchiveInspection(
  val fileName: String,
  val fileSizeBytes: Long,
  val detectedFormat: String,
  val familyHint: String,
  val tensorCount: Int,
  val parameterCount: Long,
  val hasTorchScriptCode: Boolean,
  val classNames: Map<Int, String> = emptyMap(),
  val sampleTensors: List<PtTensorInfo> = emptyList(),
  val issues: List<String> = emptyList(),
  val canAttemptConversion: Boolean = false,
)

@Serializable
enum class PtConversionStage(val label: String) {
  IDLE("Idle"),
  SANDBOX_PREP("Preparing Sandbox"),
  INSPECTING_ARCHIVE("Inspecting .pt Archive"),
  READING_STORAGES("Reading Tensor Storages"),
  LOWERING_GRAPH("Lowering Topology & Folding Conv+BN"),
  SERIALIZING_TFLITE("Writing TFLite v3 FlatBuffer"),
  VERIFYING_LITERT("Verifying LiteRT Compilation"),
  COMPLETED("Completed"),
  FAILED("Failed"),
}

@Serializable
data class PtConversionProgress(
  val stage: PtConversionStage = PtConversionStage.IDLE,
  val progressFraction: Float = 0f,
  val statusMessage: String = "Select a .pt checkpoint to inspect & convert",
  val auditLogs: List<String> = emptyList(),
)

@Serializable
data class PtConversionResult(
  val success: Boolean,
  val jobId: String,
  val outputFilePath: String? = null,
  val outputFileName: String? = null,
  val outputSizeBytes: Long = 0L,
  val verifiedByLiteRt: Boolean = false,
  val liteRtAccelerator: String? = null,
  val inputShape: List<Int> = emptyList(),
  val outputShape: List<Int> = emptyList(),
  val extractedClasses: List<String> = emptyList(),
  val auditLogs: List<String> = emptyList(),
  val failureReason: String? = null,
)
