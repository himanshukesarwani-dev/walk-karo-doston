package com.traillog.steps.sensor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.traillog.steps.data.StepRepository

class ActivityTransitionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val repository = StepRepository.getInstance(context)
        if (!repository.trackingEnabled.value) return

        if (ActivityTransitionResult.hasResult(intent)) {
            val result = ActivityTransitionResult.extractResult(intent)
            if (result != null) {
                handleTransitionResult(context, result)
            }
        }

        if (ActivityRecognitionResult.hasResult(intent)) {
            val recognition = ActivityRecognitionResult.extractResult(intent)
            if (recognition != null) {
                handleRecognitionResult(context, recognition)
            }
        }
    }

    private fun handleTransitionResult(context: Context, result: ActivityTransitionResult) {
        var vehicleEnter = false
        var vehicleExit = false
        var walkEnter = false
        var walkExit = false
        var stillEnter = false

        for (event in result.transitionEvents) {
            val isVehicle = event.activityType == DetectedActivity.IN_VEHICLE ||
                event.activityType == DetectedActivity.ON_BICYCLE

            if (isVehicle) {
                if (event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) {
                    vehicleEnter = true
                } else if (event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_EXIT) {
                    vehicleExit = true
                }
                continue
            }

            val isWalkActivity = event.activityType == DetectedActivity.WALKING ||
                event.activityType == DetectedActivity.ON_FOOT ||
                event.activityType == DetectedActivity.RUNNING

            if (isWalkActivity && event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) {
                walkEnter = true
            } else if (isWalkActivity && event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_EXIT) {
                walkExit = true
            } else if (
                event.activityType == DetectedActivity.STILL &&
                event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
            ) {
                stillEnter = true
            }
        }

        // Prioritize confirmed vehicle transitions above concurrent STILL events in the same batch.
        when {
            vehicleEnter -> {
                StepCounterService.notifyVehicleState(
                    context = context,
                    inVehicle = true,
                    confirmedVehicleTrip = true
                )
            }
            walkEnter -> {
                StepCounterService.notifyVehicleState(context, inVehicle = false)
                StepCounterService.notifyWalkTransition(context, started = true)
            }
            vehicleExit -> {
                StepCounterService.notifyVehicleState(context, inVehicle = false)
            }
        }

        if (!walkEnter && (walkExit || stillEnter)) {
            StepCounterService.notifyWalkTransition(context, started = false)
        }
    }

    private fun handleRecognitionResult(context: Context, result: ActivityRecognitionResult) {
        val vehicleConf = maxOf(
            result.getActivityConfidence(DetectedActivity.IN_VEHICLE),
            result.getActivityConfidence(DetectedActivity.ON_BICYCLE)
        )
        val footConf = maxOf(
            result.getActivityConfidence(DetectedActivity.WALKING),
            result.getActivityConfidence(DetectedActivity.ON_FOOT),
            result.getActivityConfidence(DetectedActivity.RUNNING)
        )
        val stillConf = result.getActivityConfidence(DetectedActivity.STILL)

        when {
            vehicleConf >= 75 && footConf < 20 -> {
                StepCounterService.notifyVehicleState(
                    context = context,
                    inVehicle = true,
                    confirmedVehicleTrip = (vehicleConf >= 85 && footConf < 10)
                )
            }
            footConf >= 65 && vehicleConf < 25 -> {
                StepCounterService.notifyVehicleState(context, inVehicle = false)
            }
            stillConf >= 80 && vehicleConf < 25 -> {
                // Red light / traffic stop reports high STILL confidence; end walk without prematurely clearing vehicle suppression.
                StepCounterService.notifyWalkTransition(context, started = false)
            }
        }
    }
}
