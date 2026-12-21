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
        for (event in result.transitionEvents) {
            val isVehicle = event.activityType == DetectedActivity.IN_VEHICLE ||
                event.activityType == DetectedActivity.ON_BICYCLE

            if (isVehicle) {
                val entering = event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
                StepCounterService.notifyVehicleState(
                    context = context,
                    inVehicle = entering,
                    confirmedVehicleTrip = entering
                )
                continue
            }

            val isWalkActivity = event.activityType == DetectedActivity.WALKING ||
                event.activityType == DetectedActivity.ON_FOOT ||
                event.activityType == DetectedActivity.RUNNING

            if (isWalkActivity && event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) {
                StepCounterService.notifyVehicleState(context, inVehicle = false)
                StepCounterService.notifyWalkTransition(context, started = true)
            } else if (
                (isWalkActivity && event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_EXIT) ||
                (event.activityType == DetectedActivity.STILL &&
                    event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER)
            ) {
                if (event.activityType == DetectedActivity.STILL) {
                    StepCounterService.notifyVehicleState(context, inVehicle = false)
                }
                StepCounterService.notifyWalkTransition(context, started = false)
            }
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
                StepCounterService.notifyVehicleState(context, inVehicle = false)
                StepCounterService.notifyWalkTransition(context, started = false)
            }
        }
    }
}
