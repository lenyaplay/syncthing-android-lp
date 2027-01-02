package com.nutomic.syncthingandroid.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RunConditionController
import javax.inject.Inject

/**
 * BroadcastReceiver to control and configure Syncthing remotely (e.g. Tasker, Automate, SleepSync).
 */
class AppConfigReceiver : BroadcastReceiver() {

    @Inject
    lateinit var preferences: SharedPreferences

    @Inject
    lateinit var runConditionController: RunConditionController

    @VisibleForTesting
    internal var serviceStarter: (Context) -> Boolean = BootReceiver::startServiceCompat

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) {
            return
        }
        val rawAction = intent.action ?: return

        val prefix = context.packageName
        if (!rawAction.startsWith(prefix)) {
            Log.w(TAG, "invalid intent action: $rawAction")
            return
        }
        val intentAction = rawAction.substring(prefix.length)

        if (!::preferences.isInitialized || !::runConditionController.isInitialized) {
            (context.applicationContext as? SyncthingApp)?.component()?.inject(this)
        }
        if (!::preferences.isInitialized || !::runConditionController.isInitialized) {
            Log.e(TAG, "Dependencies not injected; ignoring broadcast")
            return
        }

        if (!preferences.getBoolean(Constants.PREF_BROADCAST_SERVICE_CONTROL, false)) {
            when (intentAction) {
                ACTION_FOLLOW,
                ACTION_START,
                ACTION_STOP,
                -> Log.w(
                    TAG,
                    "Ignored intent action \"$intentAction\". Enable Settings > Experimental > " +
                        "Service Control by Broadcast if you like to control syncthing remotely.",
                )
            }
            return
        }

        when (intentAction) {
            ACTION_FOLLOW -> {
                Log.d(TAG, "followRunConditions by intent")
                updateForceStateAndEvaluate(Constants.BTNSTATE_NO_FORCE_START_STOP)
                serviceStarter(context)
            }

            ACTION_START -> {
                Log.d(TAG, "forceStart by intent")
                updateForceStateAndEvaluate(Constants.BTNSTATE_FORCE_START)
                serviceStarter(context)
            }

            ACTION_STOP -> {
                Log.d(TAG, "forceStop by intent")
                updateForceStateAndEvaluate(Constants.BTNSTATE_FORCE_STOP)
            }

            else -> Log.w(TAG, "invalid intent action: $intentAction")
        }
    }

    private fun updateForceStateAndEvaluate(newState: Int) {
        preferences.edit {
            putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, newState)
        }
        runConditionController.evaluate()
    }

    companion object {
        private const val TAG = "AppConfigReceiver"

        /**
         * Let SyncthingService follow run conditions.
         */
        private const val ACTION_FOLLOW = ".action.FOLLOW"

        /**
         * Start SyncthingService.
         */
        private const val ACTION_START = ".action.START"

        /**
         * Stop SyncthingService.
         */
        private const val ACTION_STOP = ".action.STOP"
    }
}
