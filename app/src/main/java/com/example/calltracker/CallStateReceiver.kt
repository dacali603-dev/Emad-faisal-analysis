package com.example.calltracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.util.Log

class CallStateReceiver : BroadcastReceiver() {

    companion object {
        private var lastState = TelephonyManager.CALL_STATE_IDLE
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (intent.action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                val state = when (stateStr) {
                    TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                    TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                    else -> TelephonyManager.CALL_STATE_IDLE
                }

                // التحقق من أن المكالمة قد انتهت للتو (كانت نشطة أو ترن وأصبحت IDLE)
                if (lastState != TelephonyManager.CALL_STATE_IDLE && state == TelephonyManager.CALL_STATE_IDLE) {
                    val appContext = context.applicationContext
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            val callHelper = CallLogHelper(appContext)
                            callHelper.processLastCall()
                        } catch (e: Exception) {
                            Log.e("CallTracker", "خطأ أثناء معالجة المكالمة الأخيرة", e)
                        }
                    }, 2000)
                }
                lastState = state
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في CallStateReceiver", e)
        }
    }
}
