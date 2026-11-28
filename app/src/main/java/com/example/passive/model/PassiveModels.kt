package com.example.passive.model

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import com.example.passive.geo.UtmCoordinate
import com.example.ui.theme.AmberGold
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSafe
import com.example.ui.theme.FerrousCrimson
import com.example.ui.theme.MineralViolet

/**
 * Honest 4-Category Geophysical Anomaly Separation (Post-STFT Magnitude + Phase):
 * 1) CONDUCTIVE (Non-Ferrous Eddy + Positive Phase Lead: Copper, Silver, Gold, Bronze)
 * 2) FERROUS (Ferromagnetic Inductive Load + Phase Lag: Iron, Steel, Magnetite)
 * 3) VOID_DIELECTRIC (Broadband Attenuation / Dielectric Contrast: Cavity, Sarooj, Compact Pottery)
 * 4) BASELINE (Calibrated Natural Soil Equilibrium)
 */
enum class AnomalyCategory(
    val id: Int,
    val persianName: String,
    val englishName: String,
    val shortCode: String,
    val accentColor: Color
) {
    BASELINE(0, "خاک طبیعی / متعادل", "Baseline Soil", "SOIL", EmeraldSafe),
    CONDUCTIVE(1, "رسانای غیرآهنی", "Conductive / Metal", "COND", AmberGold),
    FERROUS(2, "آهن / فرومغناطیس", "Ferrous / Iron", "IRON", FerrousCrimson),
    VOID_DIELECTRIC(3, "حفره / ساروج عایق", "Void / Dielectric", "VOID", ElectricCyan);

    fun displayLabel(bilingual: Boolean): String =
        if (bilingual) "$shortCode · $persianName" else englishName
}

/**
 * Secondary sub-material spectral signature hints (compatibility & fine phase breakdown).
 */
enum class TargetClass(
    val id: Int,
    val persianName: String,
    val englishName: String,
    val shortCode: String,
    val accentColor: Color
) {
    NATURAL_GROUND(0, "خاک طبیعی / متعادل", "Natural Soil", "SOIL", EmeraldSafe),
    GOLD(1, "طلا / رسانای خالص", "Au-Range Conductive", "AU", AmberGold),
    SILVER(2, "نقره / رسانای بالا", "Ag-Range Conductive", "AG", Color(0xFFE2E8F0)),
    BRONZE(3, "برنز / آلیاژ میانی", "Bronze Alloy", "BRZ", Color(0xFFD97706)),
    BRASS(4, "برنج / آلیاژ مس-روی", "Brass Alloy", "BRS", Color(0xFFFACC15)),
    COPPER(5, "مس / رسانای پهن‌باند", "Cu-Range Conductive", "CU", Color(0xFFEA580C)),
    LEAD(6, "سرب / فلز سنگین", "Heavy Metal", "PB", Color(0xFF64748B)),
    ZINC(7, "روی / رسانای سبک", "Mid-Low Conductor", "ZN", Color(0xFF94A3B8)),
    POTTERY(8, "سفال / کانی پخته", "Baked Clay / Pottery", "POT", Color(0xFFC2410C)),
    SAROOJ(9, "ساروج / ملات عایق", "Sarooj / Dense Mortar", "SRJ", MineralViolet),
    VOID_CAVITY(10, "حفره / فضای خالی", "Air Void / Cavity", "VOID", ElectricCyan),
    IRON(11, "آهن / فرومغناطیس", "Ferrous / Iron", "FE", FerrousCrimson)
}

enum class AutoCalibStage(val persianName: String, val englishName: String) {
    IDLE("آماده کالیبراسیون", "Ready"),
    PASSBAND_SCAN("۱. اسکن باند عبوری جک SM-X115...", "1. Scanning Jack Passband..."),
    SOIL_FINGERPRINT("۲. ثبت طیف و فاز پایه‌ی خاک...", "2. Learning Soil & Phase..."),
    MOTION_LEARN("۳. تطبیق ضدتکان شتاب‌سنج...", "3. Learning Hand Motion..."),
    LOCKED("کالیبره و خودتجربه‌گر فعال ✓", "Calibrated & Locked ✓")
}

enum class SweepDirection(val persianName: String, val englishName: String) {
    FORWARD("رفت ➔", "Forward ➔"),
    RETURN("برگشت ⬅", "Return ⬅")
}

enum class ForwardReturnPhase(val persianName: String, val englishName: String) {
    SEARCHING("جستجوی اولیه", "Searching"),
    FORWARD_BEEP("بوق رفت ثبت شد ➔", "Forward Hit ➔"),
    READY_RETURN("آماده بوق برگشت ⬅", "Ready Return ⬅"),
    CROSS_PLUS_AUTO("ورود خودکار به + × ✓", "Auto + × Triggered ✓")
}

enum class ShapeType(val persianName: String, val englishName: String, val detailLabel: String) {
    SCANNING("در حال اسکن", "Scanning", "منتظر ورود به شعاع هدف"),
    POINT_COMPACT("نقطه‌ای / متقارن", "Compact Point", "سکه، ظرف یا هدف دایره‌ای"),
    LINEAR_WALL("خطی / دیواره‌ای", "Linear / Wall", "رگه، دیواره یا کانال کشیده"),
    ANGULAR_CHAMBER("اتاقک / تالار", "Chamber / Broad", "ساختار وسیع در اسکن ضربدری")
}

enum class SoilType(val persianName: String, val depthAttenuationFactor: Float) {
    DRY_SANDY("ماسه و خاک خشک (نفوذ بالا)", 1.25f),
    ALLUVIAL_LOAM("خاک آبرفتی معتدل", 1.0f),
    ROCKY_LIMESTONE("سنگ آهک / صخره‌ای", 1.12f),
    MOIST_CLAY("رس مرطوب / شوره‌زار (میرایی زیاد)", 0.78f)
}

enum class PassiveViewMode(val persianName: String, val englishName: String) {
    THERMAL_CAMERA("دوربین حرارتی + رادار زنده", "Thermal Camera + Radar"),
    SURFACE_3D("نمای سه‌بعدی سطح", "3D Surface Map"),
    HYBRID_SPLIT("ترکیبی (حرارتی + سه‌بعدی)", "Hybrid Split View")
}

enum class ThermalPalette(val persianName: String, val englishName: String) {
    IRONBOW("طیف آهن‌تاب (Ironbow)", "Ironbow"),
    LAVA("طیف گدازه (Lava)", "Lava"),
    ARCTIC("طیف قطبی (Arctic)", "Arctic")
}

enum class AntennaProfile(val persianName: String, val detailLabel: String) {
    AIR_CORE_WIDEBAND(
        "کویل دایره‌ای ۸۰ دور بدون هسته فلزی",
        "سیم لاکی روی هسته پلاستیکی + دسته چوبی (۱۹۲kHz / ۹۶kHz نایکوئیست)"
    ),
    IRON_ROD_70CM_FLAT_COIL(
        "آنتن میله‌ای / سیم‌پیچ تخت",
        "حالت کلاسیک"
    )
}

enum class SampleRateMode(val persianName: String, val detailLabel: String) {
    HIGH_RATE_192K(
        "۱۹۲kHz واقعی ← باند ۹۶kHz نایکوئیست",
        "دریافت مستقیم خام UNPROCESSED"
    ),
    AUTO_HARDWARE(
        "خودکار سخت‌افزاری",
        "انتخاب بالاترین نرخ جک SM-X115"
    ),
    NATIVE_48K(
        "۴۸kHz استاندارد",
        "۲۴kHz نایکوئیست"
    )
}

enum class CrossScanStage(val persianName: String, val axisCode: String) {
    IDLE("آماده اسکن", "0/4"),
    PASS_1_BASE("محور ۱: رفت اصلی (۰°)", "1/4"),
    PASS_2_CROSS("محور ۲: اسکن ضربدری (۹۰°)", "2/4"),
    PASS_3_STAR_A("محور ۳: قطر ستاره‌ای (+۴۵°)", "3/4"),
    PASS_4_STAR_B("محور ۴: قطر ستاره‌ای (-۴۵°)", "4/4"),
    STAR_CROSS_LOCKED("تایید متقاطع ✓", "4/4 ✓")
}

enum class PinpointAxisStage(
    val axisIndex: Int,
    val axisAngleDeg: Float,
    val persianName: String,
    val englishName: String
) {
    IDLE(-1, 0f, "غیرفعال", "Idle"),
    AXIS_PLUS_A(0, 0f, "بعلاوه (+) محور عمودی ۰°", "Plus (+) Vertical 0°"),
    AXIS_PLUS_B(1, 90f, "بعلاوه (+) محور افقی ۹۰°", "Plus (+) Horizontal 90°"),
    AXIS_CROSS_A(2, 45f, "ضربدر (×) قطر +۴۵°", "Cross (×) Diag +45°"),
    AXIS_CROSS_B(3, 135f, "ضربدر (×) قطر -۴۵°", "Cross (×) Diag -45°"),
    COMPLETED(4, 0f, "نقطه‌زنی تکمیل شد ✓", "Pinpoint Complete ✓")
}

data class PinpointPoleSample(
    val stage: PinpointAxisStage,
    val poleIndex: Int, // 0 = Edge A, 1 = Center, 2 = Edge B
    val relX: Float,    // -1..+1 on ground overlay
    val relY: Float,    // -1..+1 on ground overlay
    val strength: Float,
    val category: AnomalyCategory,
    val targetClass: TargetClass,
    val headingDeg: Float
)

data class PinpointScanState(
    val active: Boolean = false,
    val stage: PinpointAxisStage = PinpointAxisStage.IDLE,
    val stepInAxis: Int = 0,
    val dwellProgress: Float = 0f,
    val axesConfirmed: Int = 0,
    val totalAxesCompleted: Int = 0,
    val capturedPoles: List<PinpointPoleSample> = emptyList(),
    val strongestCenterX: Float = 0f,
    val strongestCenterY: Float = 0f,
    val gridSizeMeters: Float = 2.0f,
    val strongestCenterXMeters: Float = 0f,
    val strongestCenterYMeters: Float = 0f,
    val strongestScore: Float = 0f,
    val strongestCategory: AnomalyCategory = AnomalyCategory.BASELINE,
    val strongestClass: TargetClass = TargetClass.NATURAL_GROUND,
    val confirmedMultiAxis: Boolean = false,
    val statusHint: String = ""
)

/**
 * Single-click Calibration & Dynamic Auto-Optimize State Machine managed by PassiveViewModel.
 */
sealed interface CalibrationState {
    data object Idle : CalibrationState

    data class SamplingVariance(
        val progressFrames: Int,
        val targetFrames: Int,
        val liveSensorVariance: Float,
        val liveMotionVariance: Float
    ) : CalibrationState

    data class OptimizingFilters(
        val measuredVariance: Float,
        val adaptedNoiseGate: Float,
        val adaptedMahalCutoff: Float,
        val adaptedSalinityStrength: Float
    ) : CalibrationState

    data class Locked(
        val measuredVariance: Float,
        val adaptedNoiseGate: Float,
        val adaptedMahalCutoff: Float,
        val adaptedSalinityStrength: Float,
        val soilStabilityLabel: String
    ) : CalibrationState

    data class Error(val reason: String) : CalibrationState
}

data class LockedTargetPoint(
    val id: Long,
    val timestampMs: Long,
    val utm: UtmCoordinate?,
    val targetClass: TargetClass,
    val shapeType: ShapeType,
    val estDepthCm: Float,
    val peakMahal: Float,
    val starCrossVerified: Boolean,
    val axesCompleted: Int,
    val gridX: Int,
    val gridY: Int
)

data class SdStorageStatus(
    val mounted: Boolean = false,
    val pathLabel: String = "",
    val usedBytes: Long = 0L,
    val quotaBytes: Long = 10L * 1024L * 1024L * 1024L,
    val savedCount: Int = 0
)

data class ConfirmedLockRecord(
    val id: Long,
    val timestampMs: Long,
    val anomalyCategory: AnomalyCategory,
    val targetClass: TargetClass,
    val shapeType: ShapeType,
    val estDepthCm: Float,
    val peakMahal: Float,
    val phaseShiftDeg: Float,
    val phaseLockCoherence: Float,
    val confidence: Float,
    val axesConfirmed: Int,
    val utm: UtmCoordinate?,
    val metersPerDegLat: Double,
    val metersPerDegLon: Double,
    val headingDeg: Float,
    val pitchDeg: Float,
    val rollDeg: Float,
    val magFluxDeltaUt: Float,
    val stepCount: Int,
    val imagePath: String? = null
)

data class PendingLockCandidate(
    val id: Long,
    val timestampMs: Long,
    val anomalyCategory: AnomalyCategory,
    val targetClass: TargetClass,
    val shapeType: ShapeType,
    val estDepthCm: Float,
    val peakMahal: Float,
    val phaseShiftDeg: Float,
    val phaseLockCoherence: Float,
    val confidence: Float,
    val axesConfirmed: Int,
    val utm: UtmCoordinate?,
    val metersPerDegLat: Double,
    val metersPerDegLon: Double,
    val headingDeg: Float,
    val pitchDeg: Float,
    val rollDeg: Float,
    val magFluxDeltaUt: Float,
    val stepCount: Int,
    val thermalSnapshot: Bitmap? = null
)

data class AudioDebugDiagnostics(
    val inputStreamSource: String = "IDLE",
    val routedDeviceName: String = "None",
    val sensitivityStatus: String = "STANDBY",
    val sensitivityDbfs: Float = -120f,
    val rawRms: Float = 0f,
    val rawPeak: Float = 0f,
    val isUnprocessedSupported: Boolean = false,
    val audioModeLabel: String = "MODE_NORMAL",
    val osMicMuted: Boolean = false,
    val permissionGranted: Boolean = true,
    val isOsBlocked: Boolean = false,
    val osBlockReason: String? = null,
    val encodingLabel: String = "PCM_FLOAT",
    val sampleRateHz: Int = 48000,
    val activeOtherRecorders: Int = 0,
    val isCaptureActive: Boolean = false
)

data class ScanMetrics(
    val mahalDistance: Float = 0f,
    val actualSampleRate: Int = 48000,
    val stftWindowSize: Int = 2048,
    val stftLatencyMs: Float = 5.3f,
    val anomalyCategory: AnomalyCategory = AnomalyCategory.BASELINE,
    val targetClass: TargetClass = TargetClass.NATURAL_GROUND,
    val subHint: String = "",
    val phaseShiftDeg: Float = 0f,
    val phaseLockCoherence: Float = 0f,
    val confidence: Float = 0f,
    val estDepthCm: Float = 0f,
    val signalExcessDb: Float = 0f,
    val shapeType: ShapeType = ShapeType.SCANNING,
    val calibProgress: Int = 0,
    val calibTarget: Int = 96,
    val autoCalibStage: AutoCalibStage = AutoCalibStage.IDLE,
    val isCalibrated: Boolean = false,
    val effectiveThreshold: Float = 3.8f,
    val radiusThreshold: Float = 2.8f,
    val jackCutoffHz: Float = 82000f,
    val liveSignalLevel: Float = 0f,
    val ambientNoiseLevel: Float = 0f,
    val indoorMainsNoise: Boolean = false,
    val mainsHumRatio: Float = 0f,
    val isJackConnected: Boolean = false,
    val internalMicBlocked: Boolean = false,
    val antennaBlocked: Boolean = false,
    val motionFrozen: Boolean = false,
    val areaJumpSuppressed: Boolean = false,
    val acousticRejected: Boolean = false,
    val radiusDetected: Boolean = false,
    val alarmActive: Boolean = false,
    val sweepDirection: SweepDirection = SweepDirection.FORWARD,
    val activeSoftwareGain: Float = 2.8f,
    val crossScanStage: CrossScanStage = CrossScanStage.IDLE,
    val axesCompletedCount: Int = 0,
    val headingDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val magFluxDeltaUt: Float = 0f,
    val hasMagnetometer: Boolean = false,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val ramUsagePercent: Int = 0,
    val ramAutoTrimmed: Boolean = false,
    val ringFillPercent: Int = 0,
    val ringOverruns: Long = 0L,
    val polarity: Float = 0f,
    val sensorVariance: Float = 0f,
    val learnedExperienceCycles: Int = 0,
    val calibrationSessionsCount: Int = 0,
    val forwardReturnPhase: ForwardReturnPhase = ForwardReturnPhase.SEARCHING,
    val altitudeMeters: Double = 0.0,
    val metersPerDegLat: Double = 110950.0,
    val metersPerDegLon: Double = 90540.0,
    val stepCount: Int = 0,
    val gyroAvailable: Boolean = false,
    val bandEnergies: FloatArray = FloatArray(4),
    val spectrumPreview: FloatArray = FloatArray(48),
    val soilBaselinePreview: FloatArray = FloatArray(48)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScanMetrics) return false
        return mahalDistance == other.mahalDistance &&
            actualSampleRate == other.actualSampleRate &&
            stftWindowSize == other.stftWindowSize &&
            stftLatencyMs == other.stftLatencyMs &&
            anomalyCategory == other.anomalyCategory &&
            targetClass == other.targetClass &&
            subHint == other.subHint &&
            phaseShiftDeg == other.phaseShiftDeg &&
            phaseLockCoherence == other.phaseLockCoherence &&
            confidence == other.confidence &&
            estDepthCm == other.estDepthCm &&
            signalExcessDb == other.signalExcessDb &&
            shapeType == other.shapeType &&
            calibProgress == other.calibProgress &&
            calibTarget == other.calibTarget &&
            autoCalibStage == other.autoCalibStage &&
            isCalibrated == other.isCalibrated &&
            effectiveThreshold == other.effectiveThreshold &&
            radiusThreshold == other.radiusThreshold &&
            jackCutoffHz == other.jackCutoffHz &&
            liveSignalLevel == other.liveSignalLevel &&
            ambientNoiseLevel == other.ambientNoiseLevel &&
            indoorMainsNoise == other.indoorMainsNoise &&
            mainsHumRatio == other.mainsHumRatio &&
            isJackConnected == other.isJackConnected &&
            internalMicBlocked == other.internalMicBlocked &&
            antennaBlocked == other.antennaBlocked &&
            motionFrozen == other.motionFrozen &&
            areaJumpSuppressed == other.areaJumpSuppressed &&
            acousticRejected == other.acousticRejected &&
            radiusDetected == other.radiusDetected &&
            alarmActive == other.alarmActive &&
            sweepDirection == other.sweepDirection &&
            activeSoftwareGain == other.activeSoftwareGain &&
            crossScanStage == other.crossScanStage &&
            axesCompletedCount == other.axesCompletedCount &&
            headingDeg == other.headingDeg &&
            pitchDeg == other.pitchDeg &&
            rollDeg == other.rollDeg &&
            magFluxDeltaUt == other.magFluxDeltaUt &&
            hasMagnetometer == other.hasMagnetometer &&
            batteryPercent == other.batteryPercent &&
            isCharging == other.isCharging &&
            ramUsagePercent == other.ramUsagePercent &&
            ramAutoTrimmed == other.ramAutoTrimmed &&
            ringFillPercent == other.ringFillPercent &&
            ringOverruns == other.ringOverruns &&
            polarity == other.polarity &&
            sensorVariance == other.sensorVariance &&
            learnedExperienceCycles == other.learnedExperienceCycles &&
            calibrationSessionsCount == other.calibrationSessionsCount &&
            forwardReturnPhase == other.forwardReturnPhase &&
            altitudeMeters == other.altitudeMeters &&
            metersPerDegLat == other.metersPerDegLat &&
            metersPerDegLon == other.metersPerDegLon &&
            stepCount == other.stepCount &&
            gyroAvailable == other.gyroAvailable &&
            bandEnergies.contentEquals(other.bandEnergies) &&
            spectrumPreview.contentEquals(other.spectrumPreview) &&
            soilBaselinePreview.contentEquals(other.soilBaselinePreview)
    }

    override fun hashCode(): Int {
        var result = mahalDistance.hashCode()
        result = 31 * result + actualSampleRate
        result = 31 * result + stftWindowSize
        result = 31 * result + stftLatencyMs.hashCode()
        result = 31 * result + anomalyCategory.hashCode()
        result = 31 * result + targetClass.hashCode()
        result = 31 * result + subHint.hashCode()
        result = 31 * result + phaseShiftDeg.hashCode()
        result = 31 * result + phaseLockCoherence.hashCode()
        result = 31 * result + confidence.hashCode()
        result = 31 * result + estDepthCm.hashCode()
        result = 31 * result + signalExcessDb.hashCode()
        result = 31 * result + shapeType.hashCode()
        result = 31 * result + calibProgress
        result = 31 * result + calibTarget
        result = 31 * result + autoCalibStage.hashCode()
        result = 31 * result + isCalibrated.hashCode()
        result = 31 * result + effectiveThreshold.hashCode()
        result = 31 * result + radiusThreshold.hashCode()
        result = 31 * result + jackCutoffHz.hashCode()
        result = 31 * result + liveSignalLevel.hashCode()
        result = 31 * result + ambientNoiseLevel.hashCode()
        result = 31 * result + indoorMainsNoise.hashCode()
        result = 31 * result + mainsHumRatio.hashCode()
        result = 31 * result + isJackConnected.hashCode()
        result = 31 * result + internalMicBlocked.hashCode()
        result = 31 * result + antennaBlocked.hashCode()
        result = 31 * result + motionFrozen.hashCode()
        result = 31 * result + areaJumpSuppressed.hashCode()
        result = 31 * result + acousticRejected.hashCode()
        result = 31 * result + radiusDetected.hashCode()
        result = 31 * result + alarmActive.hashCode()
        result = 31 * result + sweepDirection.hashCode()
        result = 31 * result + activeSoftwareGain.hashCode()
        result = 31 * result + crossScanStage.hashCode()
        result = 31 * result + axesCompletedCount
        result = 31 * result + headingDeg.hashCode()
        result = 31 * result + pitchDeg.hashCode()
        result = 31 * result + rollDeg.hashCode()
        result = 31 * result + magFluxDeltaUt.hashCode()
        result = 31 * result + hasMagnetometer.hashCode()
        result = 31 * result + batteryPercent
        result = 31 * result + isCharging.hashCode()
        result = 31 * result + ramUsagePercent
        result = 31 * result + ramAutoTrimmed.hashCode()
        result = 31 * result + ringFillPercent
        result = 31 * result + ringOverruns.hashCode()
        result = 31 * result + polarity.hashCode()
        result = 31 * result + sensorVariance.hashCode()
        result = 31 * result + learnedExperienceCycles
        result = 31 * result + calibrationSessionsCount
        result = 31 * result + forwardReturnPhase.hashCode()
        result = 31 * result + altitudeMeters.hashCode()
        result = 31 * result + metersPerDegLat.hashCode()
        result = 31 * result + metersPerDegLon.hashCode()
        result = 31 * result + stepCount
        result = 31 * result + gyroAvailable.hashCode()
        result = 31 * result + bandEnergies.contentHashCode()
        result = 31 * result + spectrumPreview.contentHashCode()
        result = 31 * result + soilBaselinePreview.contentHashCode()
        return result
    }
}

data class SpatialGridSnapshot(
    val size: Int = 20,
    val intensities: FloatArray = FloatArray(400),
    val polarities: FloatArray = FloatArray(400),
    val depthsCm: FloatArray = FloatArray(400),
    val terrainOffsetsCm: FloatArray = FloatArray(400),
    val classes: IntArray = IntArray(400),
    val pass1Path: BooleanArray = BooleanArray(400),
    val pass2CrossPath: BooleanArray = BooleanArray(400),
    val starDiagPath: BooleanArray = BooleanArray(400),
    val alarmLockedCells: BooleanArray = BooleanArray(400),
    val cursorX: Int = 10,
    val cursorY: Int = 10,
    val peakMahal: Float = 0f,
    val anomalyCellCount: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpatialGridSnapshot) return false
        return size == other.size &&
            cursorX == other.cursorX &&
            cursorY == other.cursorY &&
            peakMahal == other.peakMahal &&
            anomalyCellCount == other.anomalyCellCount &&
            intensities.contentEquals(other.intensities) &&
            polarities.contentEquals(other.polarities) &&
            depthsCm.contentEquals(other.depthsCm) &&
            terrainOffsetsCm.contentEquals(other.terrainOffsetsCm) &&
            classes.contentEquals(other.classes) &&
            pass1Path.contentEquals(other.pass1Path) &&
            pass2CrossPath.contentEquals(other.pass2CrossPath) &&
            starDiagPath.contentEquals(other.starDiagPath) &&
            alarmLockedCells.contentEquals(other.alarmLockedCells)
    }

    override fun hashCode(): Int {
        var result = size
        result = 31 * result + intensities.contentHashCode()
        result = 31 * result + polarities.contentHashCode()
        result = 31 * result + depthsCm.contentHashCode()
        result = 31 * result + terrainOffsetsCm.contentHashCode()
        result = 31 * result + classes.contentHashCode()
        result = 31 * result + pass1Path.contentHashCode()
        result = 31 * result + pass2CrossPath.contentHashCode()
        result = 31 * result + starDiagPath.contentHashCode()
        result = 31 * result + alarmLockedCells.contentHashCode()
        result = 31 * result + cursorX
        result = 31 * result + cursorY
        result = 31 * result + peakMahal.hashCode()
        result = 31 * result + anomalyCellCount
        return result
    }
}

data class PassiveSettings(
    // Display & CameraX Real-Time Thermal LUT
    val viewMode: PassiveViewMode = PassiveViewMode.THERMAL_CAMERA,
    val thermalPalette: ThermalPalette = ThermalPalette.IRONBOW,
    val thermalBlendAlpha: Float = 0.55f,
    val thermalCameraLutEnabled: Boolean = true,
    val bilingualUi: Boolean = true,
    val pinpointGridSizeMeters: Float = 2.0f,

    // Autonomous Background DSP & Experiential ML Tuning (No manual UI sliders exposed)
    val baseMahalCutoff: Float = 3.8f,
    val calibTargetFrames: Int = 80,
    val autoFullCalibration: Boolean = true,
    val autoSmartFiltersAndBalance: Boolean = true,
    val soilType: SoilType = SoilType.ALLUVIAL_LOAM,

    // Antenna Profile, 192kHz (96kHz Nyquist) & Post-STFT Config
    val antennaProfile: AntennaProfile = AntennaProfile.AIR_CORE_WIDEBAND,
    val sampleRateMode: SampleRateMode = SampleRateMode.HIGH_RATE_192K,
    val stftWindowSize: Int = 2048,
    val savitzkyGolayBidirectional: Boolean = true,
    val softwareGainForward: Float = 2.8f,
    val softwareGainReturn: Float = 2.8f,

    // Pre-STFT & Post-STFT Filter Bank (managed autonomously in background)
    val highPassEnabled: Boolean = true,
    val highPassHz: Float = 80f,
    val lowPassEnabled: Boolean = true,
    val lowPassHz: Float = 82000f,
    val bandPassEnabled: Boolean = true,
    val bandPassLowHz: Float = 90f,
    val bandPassHighHz: Float = 80000f,
    val bandStopEnabled: Boolean = true,
    val bandStopCenterHz: Float = 1000f,
    val bandStopQ: Float = 12f,
    val cutoffFilterEnabled: Boolean = true,
    val cutoffFreqHz: Float = 82000f,
    val cutoffNoiseGate: Float = 0.020f,

    val ambientNoiseFilterEnabled: Boolean = true,
    val moistureSalinityFilterEnabled: Boolean = true,
    val salinityRejectionStrength: Float = 0.65f,
    val batteryFilterEnabled: Boolean = true,
    val enableRfNotches: Boolean = true,
    val cableFilterEnabled: Boolean = true,
    val enable50HzNotch: Boolean = true,

    // Hardware Guards, Speaker Audio & Battery Saver
    val requireAntennaConnection: Boolean = true,
    val enableAudioAlert: Boolean = true,
    val enableVibrationAlert: Boolean = false, // OFF by default to preserve tablet battery
    val autoCrossScanEnabled: Boolean = true,
    val autoTrimMemoryOnStop: Boolean = true,
    val autoTrimMemoryAt80Percent: Boolean = true
)
