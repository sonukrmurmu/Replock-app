package com.replock.app.domain

import com.replock.app.ui.workout.ExerciseType

/**
 * Goal-based unlocks with an escalating daily cost.
 *
 * Each exercise has its own goal. Completing the goal of ANY one exercise is one
 * unlock worth [UNLOCK_REWARD_SECONDS]. Every unlock already earned today makes the
 * next goal harder: +5 reps, or +10 s for plank. Reps before the goal earn nothing.
 */
object UnlockCost {

    const val UNLOCK_REWARD_SECONDS = 600L
    private const val REPS_PER_UNLOCK = 5
    private const val PLANK_SECONDS_PER_UNLOCK = 10

    /** Goal for the first unlock of the day: reps, or seconds for plank. */
    fun baseTarget(type: ExerciseType): Int = when (type) {
        ExerciseType.PUSHUP -> 10
        ExerciseType.SQUAT -> 15
        ExerciseType.PULLUP -> 5
        ExerciseType.PLANK -> 60
    }

    /** effectiveTarget = baseTarget + unlocksToday × step. */
    fun effectiveTarget(type: ExerciseType, unlocksToday: Int): Int {
        val step = if (type == ExerciseType.PLANK) PLANK_SECONDS_PER_UNLOCK else REPS_PER_UNLOCK
        return baseTarget(type) + unlocksToday.coerceAtLeast(0) * step
    }

    fun formatTarget(type: ExerciseType, target: Int): String =
        if (type == ExerciseType.PLANK) "${target}s hold" else "$target reps"
}
