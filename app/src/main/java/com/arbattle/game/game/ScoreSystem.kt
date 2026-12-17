package com.arbattle.game.game

/**
 * Score bookkeeping for the local player.
 *
 * Scores are **display only** until the server confirms them. The server's
 * `state` message carries the authoritative score and overwrites whatever this class
 * accumulated, so a desynced client can never inflate its own score.
 */
class ScoreSystem {

    /** Locally predicted score, shown immediately after a client-side hit prediction. */
    var predictedScore: Int = 0
        private set

    /** Hits landed according to local prediction. */
    var predictedHits: Int = 0
        private set

    /** Shots dispatched. */
    var shotsFired: Int = 0
        private set

    /** Authoritative score mirrored from the server. */
    var authoritativeScore: Int = 0
        private set

    /** Consecutive confirmed hits, used for the hit-streak readout. */
    var streak: Int = 0
        private set

    fun registerShot() {
        shotsFired++
    }

    /** Called when the client predicts a hit; the server may still reject it. */
    fun registerPredictedHit(points: Int) {
        predictedScore += points
        predictedHits++
    }

    /** Called when the server rejects a predicted hit. */
    fun rollBackPredictedHit(points: Int) {
        predictedScore = (predictedScore - points).coerceAtLeast(0)
        predictedHits = (predictedHits - 1).coerceAtLeast(0)
        streak = 0
    }

    /** Called on `hit_confirmed` from the server. */
    fun registerConfirmedHit(points: Int) {
        streak++
    }

    /** Mirrors the authoritative score from the server. */
    fun syncAuthoritative(score: Int) {
        authoritativeScore = score
        // Trust the server completely once it has spoken.
        predictedScore = score
    }

    /** Accuracy of locally predicted shots, 0..1. */
    fun accuracy(): Float = if (shotsFired == 0) 0f else predictedHits.toFloat() / shotsFired

    /** Score to display: prefer the server value when available. */
    fun displayScore(): Int = if (authoritativeScore > 0) authoritativeScore else predictedScore

    fun reset() {
        predictedScore = 0
        predictedHits = 0
        shotsFired = 0
        authoritativeScore = 0
        streak = 0
    }
}