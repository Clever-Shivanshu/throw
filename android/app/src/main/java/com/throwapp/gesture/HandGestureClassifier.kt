package com.throwapp.gesture

import com.google.mediapipe.tasks.components.containers.Landmark
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class GestureType {
    OPEN_PALM,
    CLOSED_FIST,
    UNKNOWN
}

enum class AirTransitionEvent {
    NONE,
    ARMED_GRAB,    // Holding Open Palm -> close fist to SEND
    ARMED_DROP,    // Holding Closed Fist -> open palm to RECEIVE
    GRAB_SEND,     // Completed OPEN_PALM -> CLOSED_FIST
    DROP_RECEIVE   // Completed CLOSED_FIST -> OPEN_PALM
}

data class FrameGestureResult(
    val gesture: GestureType,
    val confidence: Float,
    val poseHint: String
)

data class StabilizedGestureState(
    val gesture: GestureType,
    val confidence: Float,
    val handDetected: Boolean,
    val handedness: String,
    val poseHint: String,
    val newlyConfirmed: Boolean,
    val transitionEvent: AirTransitionEvent = AirTransitionEvent.NONE
)

class HandGestureClassifier {

    private data class Vec3(val x: Float, val y: Float, val z: Float) {
        operator fun minus(other: Vec3) = Vec3(x - other.x, y - other.y, z - other.z)
        fun length(): Float = sqrt(x * x + y * y + z * z)
        fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z
        fun cross(other: Vec3): Vec3 = Vec3(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x
        )
    }

    fun classify(
        normLandmarks: List<NormalizedLandmark>,
        worldLandmarks: List<Landmark>?
    ): FrameGestureResult {
        if (normLandmarks.size < 21) {
            return FrameGestureResult(GestureType.UNKNOWN, 0f, "No hand detected")
        }

        val pts3D = if (worldLandmarks != null && worldLandmarks.size >= 21) {
            worldLandmarks.map { Vec3(it.x(), it.y(), it.z()) }
        } else {
            normLandmarks.map { Vec3(it.x(), it.y(), it.z()) }
        }

        val wrist = pts3D[0]
        val middleMcp = pts3D[9]
        val indexMcp = pts3D[5]
        val pinkyMcp = pts3D[17]

        val palmScale = max((middleMcp - wrist).length(), 0.02f)

        val indexExt = fingerExtensionScore(pts3D, wrist, palmScale, mcp = 5, pip = 6, dip = 7, tip = 8)
        val middleExt = fingerExtensionScore(pts3D, wrist, palmScale, mcp = 9, pip = 10, dip = 11, tip = 12)
        val ringExt = fingerExtensionScore(pts3D, wrist, palmScale, mcp = 13, pip = 14, dip = 15, tip = 16)
        val pinkyExt = fingerExtensionScore(pts3D, wrist, palmScale, mcp = 17, pip = 18, dip = 19, tip = 20)

        val fingerScores = floatArrayOf(indexExt, middleExt, ringExt, pinkyExt)
        val avgFingerExt = fingerScores.average().toFloat()
        val minFingerExt = fingerScores.minOrNull() ?: 0f
        val maxFingerExt = fingerScores.maxOrNull() ?: 0f
        val extendedCount = fingerScores.count { it >= 0.56f }
        val curledCount = fingerScores.count { it <= 0.36f }

        val thumbScore = thumbExtensionScore(pts3D, palmScale, indexMcp, pinkyMcp)

        val v1 = indexMcp - wrist
        val v2 = pinkyMcp - wrist
        val normal = v1.cross(v2)
        val normalLen = max(normal.length(), 1e-5f)
        val palmFacingZ = kotlin.math.abs(normal.z / normalLen)

        val palmWidth2D = dist2D(normLandmarks[5], normLandmarks[17])
        val palmLen2D = max(dist2D(normLandmarks[0], normLandmarks[9]), 1e-4f)
        val palmSpanRatio2D = palmWidth2D / palmLen2D

        val gapIM = dist2D(normLandmarks[8], normLandmarks[12])
        val gapMR = dist2D(normLandmarks[12], normLandmarks[16])
        val gapRP = dist2D(normLandmarks[16], normLandmarks[20])
        val avgTipGapNorm = ((gapIM + gapMR + gapRP) / 3f) / max(palmLen2D, palmWidth2D)

        // Reject sideways flat-hand orientation
        val isFingersExtended = extendedCount >= 3 && avgFingerExt >= 0.60f
        val isEdgeOnOrientation = palmFacingZ < 0.36f || palmSpanRatio2D < 0.30f
        val isTightlyPressedFlat = avgTipGapNorm < 0.14f && palmFacingZ < 0.50f

        if (isFingersExtended && (isEdgeOnOrientation || isTightlyPressedFlat)) {
            return FrameGestureResult(
                GestureType.UNKNOWN,
                0.28f,
                "Sideways hand orientation — face palm to camera"
            )
        }

        // OPEN PALM (relaxed, angled desk/handheld, or wide spread)
        if (extendedCount == 4 && minFingerExt >= 0.46f && thumbScore >= 0.34f && palmFacingZ >= 0.36f) {
            val spreadScore = ((avgTipGapNorm - 0.14f) / 0.28f).coerceIn(0f, 1f)
            val facingScore = ((palmFacingZ - 0.36f) / 0.48f).coerceIn(0f, 1f)
            val conf = (0.45f * avgFingerExt + 0.20f * thumbScore + 0.20f * facingScore + 0.15f * spreadScore)
                .coerceIn(0.62f, 0.99f)
            if (avgTipGapNorm >= 0.14f) {
                return FrameGestureResult(GestureType.OPEN_PALM, conf, "Open palm — close fist to SEND")
            }
        }

        if (avgFingerExt >= 0.64f && extendedCount >= 3 && thumbScore >= 0.38f &&
            palmFacingZ >= 0.40f && avgTipGapNorm >= 0.17f
        ) {
            val conf = (0.55f * avgFingerExt + 0.25f * thumbScore + 0.20f * palmFacingZ)
                .coerceIn(0.60f, 0.96f)
            return FrameGestureResult(GestureType.OPEN_PALM, conf, "Open palm — close fist to SEND")
        }

        // CLOSED FIST (fingers curled, thumb across or beside)
        if (curledCount >= 4 || (curledCount >= 3 && avgFingerExt <= 0.34f && maxFingerExt <= 0.48f)) {
            if (thumbScore <= 0.68f) {
                val curlStrength = (1f - avgFingerExt).coerceIn(0f, 1f)
                val thumbTuck = (1f - (thumbScore * 0.7f)).coerceIn(0f, 1f)
                val conf = (0.72f * curlStrength + 0.28f * thumbTuck).coerceIn(0.64f, 0.99f)
                return FrameGestureResult(GestureType.CLOSED_FIST, conf, "Closed fist — open palm to RECEIVE")
            }
        }

        val hint = when {
            extendedCount in 1..2 -> "Hold full open palm or close fist"
            else -> "Neutral / transitioning"
        }
        return FrameGestureResult(GestureType.UNKNOWN, 0.25f, hint)
    }

    private fun fingerExtensionScore(
        pts: List<Vec3>,
        wrist: Vec3,
        palmScale: Float,
        mcp: Int,
        pip: Int,
        dip: Int,
        tip: Int
    ): Float {
        val pMcp = pts[mcp]
        val pPip = pts[pip]
        val pDip = pts[dip]
        val pTip = pts[tip]

        val pipAngle = angleDegrees(pMcp - pPip, pTip - pPip)
        val dipAngle = angleDegrees(pPip - pDip, pTip - pDip)
        val angleScore = (((pipAngle - 95f) / 75f) * 0.7f + ((dipAngle - 105f) / 65f) * 0.3f)
            .coerceIn(0f, 1f)

        val wristToTip = (pTip - wrist).length()
        val wristToPip = max((pPip - wrist).length(), 1e-4f)
        val radialRatio = ((wristToTip / wristToPip - 0.92f) / 0.38f).coerceIn(0f, 1f)

        val mcpToTip = (pTip - pMcp).length() / palmScale
        val reachScore = ((mcpToTip - 0.50f) / 0.55f).coerceIn(0f, 1f)

        return (0.45f * angleScore + 0.30f * radialRatio + 0.25f * reachScore).coerceIn(0f, 1f)
    }

    private fun thumbExtensionScore(
        pts: List<Vec3>,
        palmScale: Float,
        indexMcp: Vec3,
        pinkyMcp: Vec3
    ): Float {
        val cmc = pts[1]
        val mcp = pts[2]
        val ip = pts[3]
        val tip = pts[4]

        val straightDeg = angleDegrees(cmc - mcp, tip - mcp)
        val straightIpDeg = angleDegrees(mcp - ip, tip - ip)
        val angleScore = (((straightDeg - 110f) / 60f) * 0.6f + ((straightIpDeg - 115f) / 55f) * 0.4f)
            .coerceIn(0f, 1f)

        val distIndex = (tip - indexMcp).length() / palmScale
        val distPinky = (tip - pinkyMcp).length() / palmScale
        val abductionScore = (((distIndex - 0.38f) / 0.42f) * 0.55f + ((distPinky - 0.90f) / 0.55f) * 0.45f)
            .coerceIn(0f, 1f)

        return (0.40f * angleScore + 0.60f * abductionScore).coerceIn(0f, 1f)
    }

    private fun angleDegrees(a: Vec3, b: Vec3): Float {
        val la = a.length()
        val lb = b.length()
        if (la < 1e-5f || lb < 1e-5f) return 0f
        val cos = (a.dot(b) / (la * lb)).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(cos.toDouble())).toFloat()
    }

    private fun dist2D(a: NormalizedLandmark, b: NormalizedLandmark): Float {
        val dx = a.x() - b.x()
        val dy = a.y() - b.y()
        return sqrt(dx * dx + dy * dy)
    }
}

/**
 * Huawei Air-Grab / Air-Drop style dynamic transition detector:
 * - OPEN_PALM -> CLOSED_FIST within 2.8s triggers GRAB_SEND
 * - CLOSED_FIST -> OPEN_PALM within 2.8s triggers DROP_RECEIVE
 */
class TemporalGestureSmoother {
    companion object {
        private const val WINDOW_SIZE = 3
        private const val POSE_MIN_VOTES = 2
        private const val POSE_THRESHOLD = 0.55f
        private const val INSTANT_TRIGGER_CONF = 0.65f
        private const val ARM_WINDOW_MS = 3200L
        private const val TRIGGER_COOLDOWN_MS = 1600L
        private const val HAND_LOSS_GRACE_MS = 450L
    }

    private val history = ArrayDeque<FrameGestureResult>(WINDOW_SIZE)
    private var stablePose: GestureType = GestureType.UNKNOWN
    private var smoothedConfidence: Float = 0f
    private var lastHandSeenMs: Long = 0L

    private var armedPose: GestureType = GestureType.UNKNOWN
    private var armedAtMs: Long = 0L
    private var cooldownUntilMs: Long = 0L

    @Synchronized
    fun reset() {
        history.clear()
        stablePose = GestureType.UNKNOWN
        smoothedConfidence = 0f
        lastHandSeenMs = 0L
        armedPose = GestureType.UNKNOWN
        armedAtMs = 0L
        cooldownUntilMs = 0L
    }

    @Synchronized
    fun update(
        handDetected: Boolean,
        handedness: String,
        frameResult: FrameGestureResult,
        nowMs: Long
    ): StabilizedGestureState {
        if (!handDetected) {
            if (lastHandSeenMs == 0L || nowMs - lastHandSeenMs > HAND_LOSS_GRACE_MS) {
                history.clear()
                stablePose = GestureType.UNKNOWN
                smoothedConfidence = 0f
                armedPose = GestureType.UNKNOWN
                armedAtMs = 0L
                return StabilizedGestureState(
                    gesture = GestureType.UNKNOWN,
                    confidence = 0f,
                    handDetected = false,
                    handedness = "",
                    poseHint = "Show hand in frame",
                    newlyConfirmed = false,
                    transitionEvent = AirTransitionEvent.NONE
                )
            }
            return StabilizedGestureState(
                gesture = stablePose,
                confidence = smoothedConfidence,
                handDetected = false,
                handedness = handedness,
                poseHint = "Tracking lost briefly",
                newlyConfirmed = false,
                transitionEvent = AirTransitionEvent.NONE
            )
        }

        lastHandSeenMs = nowMs
        if (history.size >= WINDOW_SIZE) {
            history.removeFirst()
        }
        history.addLast(frameResult)

        smoothedConfidence = if (smoothedConfidence == 0f) {
            frameResult.confidence
        } else {
            smoothedConfidence * 0.50f + frameResult.confidence * 0.50f
        }

        val palmVotes = history.count { it.gesture == GestureType.OPEN_PALM && it.confidence >= POSE_THRESHOLD }
        val fistVotes = history.count { it.gesture == GestureType.CLOSED_FIST && it.confidence >= POSE_THRESHOLD }
        val unknownVotes = history.count { it.gesture == GestureType.UNKNOWN }

        val prevPose = stablePose
        val instantPalm = frameResult.gesture == GestureType.OPEN_PALM && frameResult.confidence >= INSTANT_TRIGGER_CONF
        val instantFist = frameResult.gesture == GestureType.CLOSED_FIST && frameResult.confidence >= INSTANT_TRIGGER_CONF

        stablePose = when {
            (armedPose == GestureType.CLOSED_FIST && instantPalm) || palmVotes >= POSE_MIN_VOTES || (frameResult.gesture == GestureType.OPEN_PALM && frameResult.confidence >= 0.72f) ->
                GestureType.OPEN_PALM
            (armedPose == GestureType.OPEN_PALM && instantFist) || fistVotes >= POSE_MIN_VOTES || (frameResult.gesture == GestureType.CLOSED_FIST && frameResult.confidence >= 0.72f) ->
                GestureType.CLOSED_FIST
            unknownVotes >= 3 -> GestureType.UNKNOWN
            else -> prevPose
        }

        // Expire armed pose if user held too long without completing grab/drop
        if (armedPose != GestureType.UNKNOWN && nowMs - armedAtMs > ARM_WINDOW_MS) {
            armedPose = GestureType.UNKNOWN
            armedAtMs = 0L
        }

        var transition = AirTransitionEvent.NONE
        var newlyConfirmed = false
        var hint = frameResult.poseHint

        if (nowMs >= cooldownUntilMs) {
            when {
                // OPEN_PALM -> CLOSED_FIST = GRAB_SEND
                armedPose == GestureType.OPEN_PALM && stablePose == GestureType.CLOSED_FIST -> {
                    transition = AirTransitionEvent.GRAB_SEND
                    newlyConfirmed = true
                    armedPose = GestureType.UNKNOWN
                    armedAtMs = 0L
                    cooldownUntilMs = nowMs + TRIGGER_COOLDOWN_MS
                    hint = "GRABBED → SENDING"
                }

                // CLOSED_FIST -> OPEN_PALM = DROP_RECEIVE
                armedPose == GestureType.CLOSED_FIST && stablePose == GestureType.OPEN_PALM -> {
                    transition = AirTransitionEvent.DROP_RECEIVE
                    newlyConfirmed = true
                    armedPose = GestureType.UNKNOWN
                    armedAtMs = 0L
                    cooldownUntilMs = nowMs + TRIGGER_COOLDOWN_MS
                    hint = "DROPPED → RECEIVING"
                }

                // Arm OPEN_PALM for Grab
                stablePose == GestureType.OPEN_PALM -> {
                    if (armedPose != GestureType.OPEN_PALM) {
                        armedPose = GestureType.OPEN_PALM
                        armedAtMs = nowMs
                    } else {
                        // Refresh arm timestamp slightly while hand stays open so user isn't rushed
                        armedAtMs = nowMs
                    }
                    transition = AirTransitionEvent.ARMED_GRAB
                    hint = "Open Palm armed — close fist to SEND"
                }

                // Arm CLOSED_FIST for Drop
                stablePose == GestureType.CLOSED_FIST -> {
                    if (armedPose != GestureType.CLOSED_FIST) {
                        armedPose = GestureType.CLOSED_FIST
                        armedAtMs = nowMs
                    } else {
                        armedAtMs = nowMs
                    }
                    transition = AirTransitionEvent.ARMED_DROP
                    hint = "Closed Fist armed — open palm to RECEIVE"
                }
            }
        } else {
            hint = "Cooldown — hold steady"
        }

        val outConfidence = if (stablePose == GestureType.UNKNOWN) {
            min(smoothedConfidence, 0.45f)
        } else {
            val matching = history.filter { it.gesture == stablePose }
            if (matching.isNotEmpty()) {
                matching.map { it.confidence }.average().toFloat().coerceIn(0f, 1f)
            } else {
                smoothedConfidence.coerceIn(0f, 1f)
            }
        }

        return StabilizedGestureState(
            gesture = stablePose,
            confidence = outConfidence,
            handDetected = true,
            handedness = handedness,
            poseHint = hint,
            newlyConfirmed = newlyConfirmed,
            transitionEvent = transition
        )
    }
}
