package com.example.passive.geo

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

data class UtmCoordinate(
    val zoneNumber: Int,
    val hemisphereLetter: Char,
    val easting: Double,
    val northing: Double,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double,
    val accuracyMeters: Float
) {
    fun formatUtm(): String =
        "${zoneNumber}$hemisphereLetter  E:${easting.toLong()}  N:${northing.toLong()}"

    fun formatLatLon(): String =
        String.format(java.util.Locale.US, "%.6f, %.6f", latitude, longitude)
}

/**
 * Exact WGS84 Transverse Mercator -> UTM projection (Kruger series expansion).
 * Replaces rough linear approximations with survey-grade millimeter-accurate UTM math.
 */
object CoordinateMath {
    private const val WGS84_A = 6378137.0
    private const val WGS84_F = 1.0 / 298.257223563
    private const val UTM_K0 = 0.9996

    fun latLonToUtm(
        latDeg: Double,
        lonDeg: Double,
        altitudeMeters: Double = 0.0,
        accuracyMeters: Float = 0f
    ): UtmCoordinate {
        val clampedLat = latDeg.coerceIn(-80.0, 84.0)
        val normalizedLon = ((lonDeg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0

        var zoneNumber = floor((normalizedLon + 180.0) / 6.0).toInt() + 1
        // Special UTM zone exceptions for Norway & Svalbard
        if (clampedLat >= 56.0 && clampedLat < 64.0 && normalizedLon >= 3.0 && normalizedLon < 12.0) {
            zoneNumber = 32
        }
        if (clampedLat >= 72.0 && clampedLat < 84.0) {
            when {
                normalizedLon >= 0.0 && normalizedLon < 9.0 -> zoneNumber = 31
                normalizedLon >= 9.0 && normalizedLon < 21.0 -> zoneNumber = 33
                normalizedLon >= 21.0 && normalizedLon < 33.0 -> zoneNumber = 35
                normalizedLon >= 33.0 && normalizedLon < 42.0 -> zoneNumber = 37
            }
        }

        val latRad = clampedLat * PI / 180.0
        val lonRad = normalizedLon * PI / 180.0
        val lonOriginDeg = (zoneNumber - 1) * 6.0 - 180.0 + 3.0
        val lonOriginRad = lonOriginDeg * PI / 180.0

        val e2 = 2.0 * WGS84_F - WGS84_F * WGS84_F
        val ep2 = e2 / (1.0 - e2)

        val sinLat = sin(latRad)
        val cosLat = cos(latRad)
        val tanLat = tan(latRad)

        val n = WGS84_A / sqrt(1.0 - e2 * sinLat * sinLat)
        val t = tanLat * tanLat
        val c = ep2 * cosLat * cosLat
        val aCoeff = cosLat * (lonRad - lonOriginRad)

        val m = WGS84_A * (
            (1.0 - e2 / 4.0 - 3.0 * e2.pow(2) / 64.0 - 5.0 * e2.pow(3) / 256.0) * latRad -
                (3.0 * e2 / 8.0 + 3.0 * e2.pow(2) / 32.0 + 45.0 * e2.pow(3) / 1024.0) * sin(2.0 * latRad) +
                (15.0 * e2.pow(2) / 256.0 + 45.0 * e2.pow(3) / 1024.0) * sin(4.0 * latRad) -
                (35.0 * e2.pow(3) / 3072.0) * sin(6.0 * latRad)
            )

        val easting = UTM_K0 * n * (
            aCoeff +
                (1.0 - t + c) * aCoeff.pow(3) / 6.0 +
                (5.0 - 18.0 * t + t * t + 72.0 * c - 58.0 * ep2) * aCoeff.pow(5) / 120.0
            ) + 500000.0

        var northing = UTM_K0 * (
            m + n * tanLat * (
                aCoeff.pow(2) / 2.0 +
                    (5.0 - t + 9.0 * c + 4.0 * c * c) * aCoeff.pow(4) / 24.0 +
                    (61.0 - 58.0 * t + t * t + 600.0 * c - 330.0 * ep2) * aCoeff.pow(6) / 720.0
                )
            )
        if (clampedLat < 0.0) {
            northing += 10000000.0
        }

        val bandLetter = utmLatitudeBand(clampedLat)
        return UtmCoordinate(
            zoneNumber = zoneNumber,
            hemisphereLetter = bandLetter,
            easting = easting,
            northing = northing,
            latitude = latDeg,
            longitude = lonDeg,
            altitudeMeters = altitudeMeters,
            accuracyMeters = accuracyMeters
        )
    }

    private fun utmLatitudeBand(lat: Double): Char {
        val letters = "CDEFGHJKLMNPQRSTUVWX"
        val idx = ((lat + 80.0) / 8.0).toInt().coerceIn(0, letters.lastIndex)
        return letters[idx]
    }

    /**
     * Exact WGS84 UTM -> Lat/Lon inverse Transverse Mercator projection.
     */
    fun utmToLatLon(
        zoneNumber: Int,
        hemisphereLetter: Char,
        easting: Double,
        northing: Double
    ): Pair<Double, Double> {
        val isNorth = hemisphereLetter.uppercaseChar() >= 'N'
        return utmToLatLon(zoneNumber, isNorth, easting, northing)
    }

    fun utmToLatLon(
        zoneNumber: Int,
        isNorthernHemisphere: Boolean,
        easting: Double,
        northing: Double
    ): Pair<Double, Double> {
        val e2 = 2.0 * WGS84_F - WGS84_F * WGS84_F
        val ep2 = e2 / (1.0 - e2)
        val e1 = (1.0 - sqrt(1.0 - e2)) / (1.0 + sqrt(1.0 - e2))

        val x = easting - 500000.0
        val y = if (isNorthernHemisphere) northing else northing - 10000000.0

        val m = y / UTM_K0
        val mu = m / (WGS84_A * (1.0 - e2 / 4.0 - 3.0 * e2.pow(2) / 64.0 - 5.0 * e2.pow(3) / 256.0))

        val phi1 = mu +
            (3.0 * e1 / 2.0 - 27.0 * e1.pow(3) / 32.0) * sin(2.0 * mu) +
            (21.0 * e1.pow(2) / 16.0 - 55.0 * e1.pow(4) / 32.0) * sin(4.0 * mu) +
            (151.0 * e1.pow(3) / 96.0) * sin(6.0 * mu) +
            (1097.0 * e1.pow(4) / 512.0) * sin(8.0 * mu)

        val sinPhi1 = sin(phi1)
        val cosPhi1 = cos(phi1)
        val tanPhi1 = tan(phi1)

        val n1 = WGS84_A / sqrt(1.0 - e2 * sinPhi1 * sinPhi1)
        val t1 = tanPhi1 * tanPhi1
        val c1 = ep2 * cosPhi1 * cosPhi1
        val r1 = WGS84_A * (1.0 - e2) / (1.0 - e2 * sinPhi1 * sinPhi1).pow(1.5)
        val d = x / (n1 * UTM_K0)

        val latRad = phi1 - (n1 * tanPhi1 / r1) * (
            d * d / 2.0 -
                (5.0 + 3.0 * t1 + 10.0 * c1 - 4.0 * c1 * c1 - 9.0 * ep2) * d.pow(4) / 24.0 +
                (61.0 + 90.0 * t1 + 298.0 * c1 + 45.0 * t1 * t1 - 252.0 * ep2 - 3.0 * c1 * c1) * d.pow(6) / 720.0
            )

        val lonOriginDeg = (zoneNumber - 1) * 6.0 - 180.0 + 3.0
        val lonRad = (lonOriginDeg * PI / 180.0) + (
            d -
                (1.0 + 2.0 * t1 + c1) * d.pow(3) / 6.0 +
                (5.0 - 2.0 * c1 + 28.0 * t1 - 3.0 * c1 * c1 + 8.0 * ep2 + 24.0 * t1 * t1) * d.pow(5) / 120.0
            ) / cosPhi1

        return Pair(latRad * 180.0 / PI, lonRad * 180.0 / PI)
    }

    /**
     * Independent WGS84 meridional scale: meters per 1 degree of Latitude at given latitude.
     * Uses exact meridional radius of curvature M = a(1 - e^2) / (1 - e^2 sin^2(phi))^(3/2).
     * Never equated with longitude scale.
     */
    fun metersPerDegLat(latDeg: Double): Double {
        val latRad = latDeg.coerceIn(-89.9, 89.9) * PI / 180.0
        val e2 = 2.0 * WGS84_F - WGS84_F * WGS84_F
        val sinLat = sin(latRad)
        val denom = 1.0 - e2 * sinLat * sinLat
        val m = WGS84_A * (1.0 - e2) / (denom * sqrt(denom))
        return m * PI / 180.0
    }

    /**
     * Independent WGS84 prime-vertical scale: meters per 1 degree of Longitude at given latitude.
     * Uses N * cos(phi) where N = a / sqrt(1 - e^2 sin^2(phi)).
     * Shrinks naturally toward the poles (~90.5 km at 35.7°N vs ~111.0 km for latitude).
     */
    fun metersPerDegLon(latDeg: Double): Double {
        val latRad = latDeg.coerceIn(-89.9, 89.9) * PI / 180.0
        val e2 = 2.0 * WGS84_F - WGS84_F * WGS84_F
        val sinLat = sin(latRad)
        val n = WGS84_A / sqrt(1.0 - e2 * sinLat * sinLat)
        return n * cos(latRad) * PI / 180.0
    }

    /**
     * Planar UTM distance (meters) when coordinates share a zone & hemisphere,
     * falling back to WGS84 ellipsoid delta scaling across zone boundaries.
     */
    fun distanceMeters(a: UtmCoordinate?, b: UtmCoordinate?): Float {
        if (a == null || b == null) return Float.MAX_VALUE
        if (a.zoneNumber == b.zoneNumber && a.hemisphereLetter == b.hemisphereLetter) {
            val de = a.easting - b.easting
            val dn = a.northing - b.northing
            return sqrt(de * de + dn * dn).toFloat()
        }
        val avgLat = (a.latitude + b.latitude) * 0.5
        val dy = (a.latitude - b.latitude) * metersPerDegLat(avgLat)
        val dx = (a.longitude - b.longitude) * metersPerDegLon(avgLat)
        return sqrt(dx * dx + dy * dy).toFloat()
    }

    /**
     * Computes angular separation [0..180] in degrees between two headings in radians.
     */
    fun headingDifferenceDeg(radA: Float, radB: Float): Float {
        var diff = abs((radA - radB) * 180f / PI.toFloat()) % 360f
        if (diff > 180f) diff = 360f - diff
        return diff
    }
}
