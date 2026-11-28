package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.example.passive.geo.CoordinateMath
import com.example.passive.ml.SdLockStorage
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.PendingLockCandidate
import com.example.passive.model.ShapeType
import com.example.passive.model.TargetClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SdLockStorageRobolectricTest {

    @Test
    fun sdLockStorage_savesAndLoadsConfirmedLock_enforcesFifoQuota_andRefusesInternalFallback() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = SdLockStorage(context)

        // Without an external removable SD mounted in default Robolectric, status must report mounted=false
        val unmounted = storage.getStatus()
        assertFalse("Must never fall back to internal memory when no removable microSD exists", unmounted.mounted)

        // Simulate mounted removable external SD directory
        val mockSdRoot = File(context.cacheDir, "mock_removable_sd_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        try {
            val bmp1 = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
            val cand1 = PendingLockCandidate(
                id = 1001L,
                timestampMs = 1700000001000L,
                anomalyCategory = AnomalyCategory.CONDUCTIVE,
                targetClass = TargetClass.GOLD,
                shapeType = ShapeType.POINT_COMPACT,
                estDepthCm = 62f,
                peakMahal = 7.4f,
                phaseShiftDeg = 28f,
                phaseLockCoherence = 0.91f,
                confidence = 0.89f,
                axesConfirmed = 4,
                utm = CoordinateMath.latLonToUtm(35.7000, 51.4000, altitudeMeters = 1205.0, accuracyMeters = 2.0f),
                metersPerDegLat = CoordinateMath.metersPerDegLat(35.7000),
                metersPerDegLon = CoordinateMath.metersPerDegLon(35.7000),
                headingDeg = 42f,
                pitchDeg = 3f,
                rollDeg = -1f,
                magFluxDeltaUt = 4.2f,
                stepCount = 24,
                thermalSnapshot = bmp1
            )

            val saved1 = storage.saveConfirmedLock(cand1, customRootDir = mockSdRoot)
            assertTrue("Saving confirmed lock to mounted SD root must succeed", saved1.isSuccess)
            val rec1 = saved1.getOrNull()!!
            assertNotNull("Thermal snapshot JPEG path must be saved", rec1.imagePath)
            assertTrue(File(rec1.imagePath!!).exists())

            val loaded = storage.loadConfirmedLocks(customRootDir = mockSdRoot)
            assertEquals(1, loaded.size)
            assertEquals(AnomalyCategory.CONDUCTIVE, loaded[0].anomalyCategory)
            assertEquals(62f, loaded[0].estDepthCm, 0.1f)
            assertEquals(24, loaded[0].stepCount)

            // Save second lock and test FIFO quota cleanup
            val json1 = File(mockSdRoot, "lock_1001.json")
            json1.setLastModified(1000L)

            val bmp2 = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
            val cand2 = cand1.copy(id = 1002L, timestampMs = 1700000005000L, thermalSnapshot = bmp2)
            val saved2 = storage.saveConfirmedLock(cand2, customRootDir = mockSdRoot)
            assertTrue(saved2.isSuccess)
            File(mockSdRoot, "lock_1002.json").setLastModified(5000L)

            // Enforce tight limit slightly above size of 1 lock -> must evict oldest (1001) FIFO
            val sizeOfOne = File(mockSdRoot, "lock_1002.json").length() +
                File(mockSdRoot, "lock_1002_thermal.jpg").length() + 64L
            storage.enforceQuotaFifo(mockSdRoot, reserveBytes = 0L, quotaLimitBytes = sizeOfOne)

            val afterFifo = storage.loadConfirmedLocks(customRootDir = mockSdRoot)
            assertEquals("FIFO cleanup must retain newest lock and evict oldest", 1, afterFifo.size)
            assertEquals(1002L, afterFifo[0].id)

            assertTrue(storage.deleteLock(1002L, customRootDir = mockSdRoot))
            assertTrue(storage.loadConfirmedLocks(customRootDir = mockSdRoot).isEmpty())
            bmp1.recycle()
            bmp2.recycle()
        } finally {
            mockSdRoot.deleteRecursively()
        }
    }
}
