package com.example.calltracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

data class CallRecord(
    val number: String,
    val name: String?,
    val type: Int,
    val duration: Long,
    val date: Long
)

class CallLogHelper(private val context: Context) {

    private val dao by lazy {
        AppDatabase.getInstance(context).followUpDao()
    }

    fun processLastCall() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED) {
            Log.e("CallTracker", "صلاحية READ_CALL_LOG غير ممنوحة")
            return
        }

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DURATION,
            CallLog.Calls.DATE
        )

        val cursor = context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null,
            null,
            "${CallLog.Calls.DATE} DESC LIMIT 1"
        )

        cursor?.use {
            if (it.moveToFirst()) {
                val number = it.getString(it.getColumnIndexOrThrow(CallLog.Calls.NUMBER))
                val name = it.getString(it.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME))
                val type = it.getInt(it.getColumnIndexOrThrow(CallLog.Calls.TYPE))
                val duration = it.getLong(it.getColumnIndexOrThrow(CallLog.Calls.DURATION))
                val date = it.getLong(it.getColumnIndexOrThrow(CallLog.Calls.DATE))

                val record = CallRecord(number, name, type, duration, date)
                classifyAndSaveCall(record)
            }
        }
    }

    private fun classifyAndSaveCall(record: CallRecord) {
        val status: String? = when (record.type) {
            CallLog.Calls.OUTGOING_TYPE -> {
                if (record.duration > 15) "CONTACTED" else "UNREACHED"
            }
            CallLog.Calls.MISSED_TYPE -> "MISSED"
            CallLog.Calls.INCOMING_TYPE -> {
                if (record.duration > 15) "CONTACTED" else null
            }
            else -> null
        }

        if (status != null) {
            val contact = FollowUpContact(
                phoneNumber = record.number.trim(),
                name = record.name,
                status = status,
                lastCallTimestamp = record.date
            )

            CoroutineScope(Dispatchers.IO).launch {
                dao.upsertContact(contact)
                Log.d("CallTracker", "تم حفظ ${contact.phoneNumber} بحالة: $status")
            }
        }
    }
}
