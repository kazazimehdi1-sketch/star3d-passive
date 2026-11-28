package com.example.passive.ml

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Lightweight, zero-permission persistent ML brain snapshot stored in app external storage
 * (`getExternalFilesDir(null)/star3d_ml_brain.json`, falling back to `filesDir`).
 * Saves ONLY compact learned weights (~1.5 KB): jack passband curve, motion-shake suppression
 * weights, soil baseline, and confirmed +x class prototypes — never bloated scan logs or audio.
 */
data class ExperientialBrainSnapshot(
    val version: Int = 2,
    val updatedAtMs: Long = 0L,
    val sampleCount: Int = 0,
    val cumulativeCalibSamples: Int = 0,
    val calibrationSessionsCount: Int = 0,
    val learnedCleanFrames: Int = 0,
    val learnedMotionRejects: Int = 0,
    val learnedAreaReanchors: Int = 0,
    val confirmedPinpoints: Int = 0,
    val jackCutoffHz: Float = 82000f,
    val meanFeat: FloatArray = FloatArray(5),
    val diagStd: FloatArray = FloatArray(5) { 0.34f },
    val passbandWeights: FloatArray = FloatArray(4) { 1.0f },
    val motionNoiseBias: FloatArray = FloatArray(5),
    val salinityIonicBaseline: FloatArray = FloatArray(4),
    val conductivePrototype: FloatArray = FloatArray(5),
    val ferrousPrototype: FloatArray = FloatArray(5),
    val voidPrototype: FloatArray = FloatArray(5),
    val conductiveCount: Int = 0,
    val ferrousCount: Int = 0,
    val voidCount: Int = 0,
    val soilBaselinePreview: FloatArray = FloatArray(48)
)

class MlBrainStorage(private val context: Context) {

    fun getBrainFile(): File {
        val extDir = runCatching { context.getExternalFilesDir(null) }.getOrNull()
        val targetDir = extDir ?: context.filesDir
        if (!targetDir.exists()) targetDir.mkdirs()
        return File(targetDir, FILE_NAME)
    }

    fun getDisplayStoragePath(): String {
        val f = getBrainFile()
        val inExternal = f.absolutePath.contains("Android/data") || f.absolutePath.contains("emulated")
        return if (inExternal) "External/${f.name}" else "Internal/${f.name}"
    }

    fun existsOnDisk(): Boolean = runCatching { getBrainFile().exists() && getBrainFile().length() > 16L }.getOrDefault(false)

    @Synchronized
    fun save(snapshot: ExperientialBrainSnapshot): Boolean {
        return try {
            val json = JSONObject().apply {
                put("version", snapshot.version)
                put("updatedAtMs", snapshot.updatedAtMs)
                put("sampleCount", snapshot.sampleCount)
                put("cumulativeCalibSamples", snapshot.cumulativeCalibSamples)
                put("calibrationSessionsCount", snapshot.calibrationSessionsCount)
                put("learnedCleanFrames", snapshot.learnedCleanFrames)
                put("learnedMotionRejects", snapshot.learnedMotionRejects)
                put("learnedAreaReanchors", snapshot.learnedAreaReanchors)
                put("confirmedPinpoints", snapshot.confirmedPinpoints)
                put("jackCutoffHz", snapshot.jackCutoffHz.toDouble())
                put("meanFeat", snapshot.meanFeat.toJsonArray())
                put("diagStd", snapshot.diagStd.toJsonArray())
                put("passbandWeights", snapshot.passbandWeights.toJsonArray())
                put("motionNoiseBias", snapshot.motionNoiseBias.toJsonArray())
                put("salinityIonicBaseline", snapshot.salinityIonicBaseline.toJsonArray())
                put("conductivePrototype", snapshot.conductivePrototype.toJsonArray())
                put("ferrousPrototype", snapshot.ferrousPrototype.toJsonArray())
                put("voidPrototype", snapshot.voidPrototype.toJsonArray())
                put("conductiveCount", snapshot.conductiveCount)
                put("ferrousCount", snapshot.ferrousCount)
                put("voidCount", snapshot.voidCount)
                put("soilBaselinePreview", snapshot.soilBaselinePreview.toJsonArray())
            }
            val file = getBrainFile()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun load(): ExperientialBrainSnapshot? {
        return try {
            val file = getBrainFile()
            if (!file.exists() || file.length() < 16L) return null
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val sampleCount = json.optInt("sampleCount", 0)
            val cumulativeDefault = sampleCount.coerceAtLeast(0)
            val sessionsDefault = if (sampleCount >= 4) 1 else 0
            ExperientialBrainSnapshot(
                version = json.optInt("version", 1),
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                sampleCount = sampleCount,
                cumulativeCalibSamples = json.optInt("cumulativeCalibSamples", cumulativeDefault),
                calibrationSessionsCount = json.optInt("calibrationSessionsCount", sessionsDefault),
                learnedCleanFrames = json.optInt("learnedCleanFrames", 0),
                learnedMotionRejects = json.optInt("learnedMotionRejects", 0),
                learnedAreaReanchors = json.optInt("learnedAreaReanchors", 0),
                confirmedPinpoints = json.optInt("confirmedPinpoints", 0),
                jackCutoffHz = json.optDouble("jackCutoffHz", 82000.0).toFloat(),
                meanFeat = json.optJSONArray("meanFeat").toFloatArray(5, 0f),
                diagStd = json.optJSONArray("diagStd").toFloatArray(5, 0.34f),
                passbandWeights = json.optJSONArray("passbandWeights").toFloatArray(4, 1.0f),
                motionNoiseBias = json.optJSONArray("motionNoiseBias").toFloatArray(5, 0f),
                salinityIonicBaseline = json.optJSONArray("salinityIonicBaseline").toFloatArray(4, 0f),
                conductivePrototype = json.optJSONArray("conductivePrototype").toFloatArray(5, 0f),
                ferrousPrototype = json.optJSONArray("ferrousPrototype").toFloatArray(5, 0f),
                voidPrototype = json.optJSONArray("voidPrototype").toFloatArray(5, 0f),
                conductiveCount = json.optInt("conductiveCount", 0),
                ferrousCount = json.optInt("ferrousCount", 0),
                voidCount = json.optInt("voidCount", 0),
                soilBaselinePreview = json.optJSONArray("soilBaselinePreview").toFloatArray(48, 0f)
            )
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    fun clear(): Boolean {
        return try {
            val file = getBrainFile()
            if (file.exists()) file.delete() else true
        } catch (_: Throwable) {
            false
        }
    }

    private fun FloatArray.toJsonArray(): JSONArray = JSONArray().also { arr ->
        for (v in this) {
            arr.put(if (v.isFinite()) v.toDouble() else 0.0)
        }
    }

    private fun JSONArray?.toFloatArray(expectedSize: Int, defaultValue: Float): FloatArray {
        val out = FloatArray(expectedSize) { defaultValue }
        if (this == null) return out
        val n = minOf(expectedSize, length())
        for (i in 0 until n) {
            val v = optDouble(i, defaultValue.toDouble()).toFloat()
            out[i] = if (v.isFinite()) v else defaultValue
        }
        return out
    }

    companion object {
        private const val FILE_NAME = "star3d_ml_brain.json"
    }
}
