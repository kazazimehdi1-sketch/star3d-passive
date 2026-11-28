package com.example.passive.ml

import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import com.example.passive.geo.CoordinateMath
import com.example.passive.geo.UtmCoordinate
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.ConfirmedLockRecord
import com.example.passive.model.PendingLockCandidate
import com.example.passive.model.SdStorageStatus
import com.example.passive.model.ShapeType
import com.example.passive.model.TargetClass
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Dedicated 10 GB External MicroSD Lock Storage (Zero Broad Storage Permissions):
 * - Strictly selects removable secondary external storage via `Context.getExternalFilesDirs(null)`
 *   (`isExternalStorageRemovable && !isExternalStorageEmulated`), NEVER dumping 10 GB onto internal flash.
 * - Writes ONLY triple-confirmed real target locks (Forward+Return + Cross/Plus + Explicit User Confirmation).
 * - Enforces 10 GB FIFO quota cleanup automatically and NEVER logs RAM trims or intermediate sweeps.
 */
class SdLockStorage(private val context: Context) {

    fun findExternalMicroSdRoot(): File? {
        val dirs = runCatching { context.getExternalFilesDirs(null) }.getOrNull() ?: return null
        for (dir in dirs) {
            if (dir == null) continue
            val path = dir.absolutePath
            if (path.contains("/emulated/")) continue
            val removable = runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false)
            val emulated = runCatching { Environment.isExternalStorageEmulated(dir) }.getOrDefault(true)
            val state = runCatching { Environment.getExternalStorageState(dir) }.getOrNull()
            if (removable && !emulated && state == Environment.MEDIA_MOUNTED) {
                val lockFolder = File(dir, FOLDER_NAME)
                if (!lockFolder.exists()) lockFolder.mkdirs()
                if (lockFolder.exists() && lockFolder.canWrite()) {
                    return lockFolder
                }
            }
        }
        return null
    }

    fun getStatus(): SdStorageStatus {
        val root = findExternalMicroSdRoot()
            ?: return SdStorageStatus(
                mounted = false,
                pathLabel = "",
                usedBytes = 0L,
                quotaBytes = QUOTA_10_GB_BYTES,
                savedCount = 0
            )
        val files = root.listFiles().orEmpty()
        var totalBytes = 0L
        var count = 0
        for (f in files) {
            totalBytes += f.length()
            if (f.name.startsWith("lock_") && f.name.endsWith(".json")) count++
        }
        return SdStorageStatus(
            mounted = true,
            pathLabel = root.absolutePath,
            usedBytes = totalBytes,
            quotaBytes = QUOTA_10_GB_BYTES,
            savedCount = count
        )
    }

    @Synchronized
    fun saveConfirmedLock(
        candidate: PendingLockCandidate,
        customRootDir: File? = null
    ): Result<ConfirmedLockRecord> {
        val root = customRootDir ?: findExternalMicroSdRoot()
            ?: return Result.failure(IllegalStateException("SD_NOT_MOUNTED"))
        if (!root.exists()) root.mkdirs()

        return try {
            enforceQuotaFifo(root, reserveBytes = 512L * 1024L)

            var savedImagePath: String? = null
            val bmp = candidate.thermalSnapshot
            if (bmp != null && !bmp.isRecycled) {
                val imgFile = File(root, "lock_${candidate.id}_thermal.jpg")
                FileOutputStream(imgFile).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                    fos.flush()
                }
                savedImagePath = imgFile.absolutePath
            }

            val record = ConfirmedLockRecord(
                id = candidate.id,
                timestampMs = candidate.timestampMs,
                anomalyCategory = candidate.anomalyCategory,
                targetClass = candidate.targetClass,
                shapeType = candidate.shapeType,
                estDepthCm = candidate.estDepthCm,
                peakMahal = candidate.peakMahal,
                phaseShiftDeg = candidate.phaseShiftDeg,
                phaseLockCoherence = candidate.phaseLockCoherence,
                confidence = candidate.confidence,
                axesConfirmed = candidate.axesConfirmed,
                utm = candidate.utm,
                metersPerDegLat = candidate.metersPerDegLat,
                metersPerDegLon = candidate.metersPerDegLon,
                headingDeg = candidate.headingDeg,
                pitchDeg = candidate.pitchDeg,
                rollDeg = candidate.rollDeg,
                magFluxDeltaUt = candidate.magFluxDeltaUt,
                stepCount = candidate.stepCount,
                imagePath = savedImagePath
            )

            val json = JSONObject().apply {
                put("id", record.id)
                put("timestampMs", record.timestampMs)
                put("anomalyCategory", record.anomalyCategory.name)
                put("targetClass", record.targetClass.name)
                put("shapeType", record.shapeType.name)
                put("estDepthCm", record.estDepthCm.toDouble())
                put("peakMahal", record.peakMahal.toDouble())
                put("phaseShiftDeg", record.phaseShiftDeg.toDouble())
                put("phaseLockCoherence", record.phaseLockCoherence.toDouble())
                put("confidence", record.confidence.toDouble())
                put("axesConfirmed", record.axesConfirmed)
                put("metersPerDegLat", record.metersPerDegLat)
                put("metersPerDegLon", record.metersPerDegLon)
                put("headingDeg", record.headingDeg.toDouble())
                put("pitchDeg", record.pitchDeg.toDouble())
                put("rollDeg", record.rollDeg.toDouble())
                put("magFluxDeltaUt", record.magFluxDeltaUt.toDouble())
                put("stepCount", record.stepCount)
                put("imagePath", record.imagePath ?: "")
                record.utm?.let { u ->
                    put("lat", u.latitude)
                    put("lon", u.longitude)
                    put("altM", u.altitudeMeters)
                    put("accM", u.accuracyMeters.toDouble())
                    put("utmZone", u.zoneNumber)
                    put("utmBand", u.hemisphereLetter.toString())
                    put("utmE", u.easting)
                    put("utmN", u.northing)
                }
            }

            val jsonFile = File(root, "lock_${record.id}.json")
            val tmpFile = File(root, "lock_${record.id}.json.tmp")
            tmpFile.writeText(json.toString(2), Charsets.UTF_8)
            if (jsonFile.exists()) jsonFile.delete()
            tmpFile.renameTo(jsonFile)

            Result.success(record)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    @Synchronized
    fun loadConfirmedLocks(customRootDir: File? = null): List<ConfirmedLockRecord> {
        val root = customRootDir ?: findExternalMicroSdRoot() ?: return emptyList()
        val files = root.listFiles { f ->
            f.isFile && f.name.startsWith("lock_") && f.name.endsWith(".json")
        }?.sortedByDescending { it.lastModified() } ?: return emptyList()

        val result = ArrayList<ConfirmedLockRecord>(files.size)
        for (file in files) {
            runCatching {
                val j = JSONObject(file.readText(Charsets.UTF_8))
                val lat = if (j.has("lat")) j.optDouble("lat", Double.NaN) else Double.NaN
                val lon = if (j.has("lon")) j.optDouble("lon", Double.NaN) else Double.NaN
                val utm: UtmCoordinate? = if (!lat.isNaN() && !lon.isNaN()) {
                    CoordinateMath.latLonToUtm(
                        latDeg = lat,
                        lonDeg = lon,
                        altitudeMeters = j.optDouble("altM", 0.0),
                        accuracyMeters = j.optDouble("accM", 0.0).toFloat()
                    )
                } else null
                val imgPathRaw = j.optString("imagePath", "")
                val imgPath = imgPathRaw.takeIf { it.isNotEmpty() && File(it).exists() }
                result.add(
                    ConfirmedLockRecord(
                        id = j.optLong("id", 0L),
                        timestampMs = j.optLong("timestampMs", file.lastModified()),
                        anomalyCategory = runCatching {
                            AnomalyCategory.valueOf(j.optString("anomalyCategory", AnomalyCategory.CONDUCTIVE.name))
                        }.getOrDefault(AnomalyCategory.CONDUCTIVE),
                        targetClass = runCatching {
                            TargetClass.valueOf(j.optString("targetClass", TargetClass.NATURAL_GROUND.name))
                        }.getOrDefault(TargetClass.NATURAL_GROUND),
                        shapeType = runCatching {
                            ShapeType.valueOf(j.optString("shapeType", ShapeType.POINT_COMPACT.name))
                        }.getOrDefault(ShapeType.POINT_COMPACT),
                        estDepthCm = j.optDouble("estDepthCm", 0.0).toFloat(),
                        peakMahal = j.optDouble("peakMahal", 0.0).toFloat(),
                        phaseShiftDeg = j.optDouble("phaseShiftDeg", 0.0).toFloat(),
                        phaseLockCoherence = j.optDouble("phaseLockCoherence", 0.0).toFloat(),
                        confidence = j.optDouble("confidence", 0.0).toFloat(),
                        axesConfirmed = j.optInt("axesConfirmed", 0),
                        utm = utm,
                        metersPerDegLat = j.optDouble("metersPerDegLat", 110950.0),
                        metersPerDegLon = j.optDouble("metersPerDegLon", 90540.0),
                        headingDeg = j.optDouble("headingDeg", 0.0).toFloat(),
                        pitchDeg = j.optDouble("pitchDeg", 0.0).toFloat(),
                        rollDeg = j.optDouble("rollDeg", 0.0).toFloat(),
                        magFluxDeltaUt = j.optDouble("magFluxDeltaUt", 0.0).toFloat(),
                        stepCount = j.optInt("stepCount", 0),
                        imagePath = imgPath
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun deleteLock(id: Long, customRootDir: File? = null): Boolean {
        val root = customRootDir ?: findExternalMicroSdRoot() ?: return false
        val jsonOk = File(root, "lock_${id}.json").let { !it.exists() || it.delete() }
        val imgOk = File(root, "lock_${id}_thermal.jpg").let { !it.exists() || it.delete() }
        return jsonOk && imgOk
    }

    /**
     * Enforces dedicated quota ceiling (default 10 GB) by deleting oldest lock pairs FIFO.
     */
    fun enforceQuotaFifo(
        root: File,
        reserveBytes: Long = 0L,
        quotaLimitBytes: Long = QUOTA_10_GB_BYTES
    ) {
        val allFiles = root.listFiles().orEmpty()
        var currentBytes = allFiles.sumOf { it.length() }
        if (currentBytes + reserveBytes <= quotaLimitBytes) return

        val jsonFiles = allFiles
            .filter { it.isFile && it.name.startsWith("lock_") && it.name.endsWith(".json") }
            .sortedBy { it.lastModified() }

        for (jf in jsonFiles) {
            if (currentBytes + reserveBytes <= quotaLimitBytes) break
            val idPart = jf.name.removePrefix("lock_").removeSuffix(".json")
            val img = File(root, "lock_${idPart}_thermal.jpg")
            if (img.exists()) {
                val len = img.length()
                if (img.delete()) currentBytes -= len
            }
            val jLen = jf.length()
            if (jf.delete()) currentBytes -= jLen
        }
    }

    companion object {
        const val QUOTA_10_GB_BYTES: Long = 10L * 1024L * 1024L * 1024L
        private const val FOLDER_NAME = "Star3D_ConfirmedLocks"
    }
}
