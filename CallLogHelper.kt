package com.example.calltracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.util.Log
import androidx.core.content.ContextCompat

data class CallRecord(
    val number: String,
    val name: String?,
    val type: Int,
    val duration: Long,
    val date: Long
)

class CallLogHelper(private val context: Context) {

    fun processLastCall() {
        // التأكد من وجود صلاحية قراءة السجل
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

        // جلب آخر مكالمة فقط مرتبة تنازلياً حسب التاريخ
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
                classifyAndHandleCall(record)
            }
        }
    }

    private fun classifyAndHandleCall(record: CallRecord) {
        when (record.type) {
            CallLog.Calls.OUTGOING_TYPE -> {
                if (record.duration > 15) {
                    // مكالمة صادرة ناجحة (أكثر من 15 ثانية)
                    Log.d("CallTracker", "تم التواصل بنجاح مع: ${record.name ?: record.number}")
                    // TODO: تحديث تاريخ آخر تواصل في قاعدة بيانات Room وتصفير العداد
                } else {
                    // مكالمة صادرة لم يتم الرد عليها أو أُغلقت فوراً
                    Log.d("CallTracker", "لم يتم الرد من قبل: ${record.name ?: record.number}")
                    // TODO: إضافة الرقم إلى قائمة (الأرقام التي لم ترد) وجدولة تذكير
                }
            }
            CallLog.Calls.MISSED_TYPE -> {
                // مكالمة واردة فائتة
                Log.d("CallTracker", "مكالمة فائتة من: ${record.name ?: record.number}")
                // TODO: إرسال إشعار للمستخدم لمعاودة الاتصال
            }
            CallLog.Calls.INCOMING_TYPE -> {
                if (record.duration > 15) {
                    Log.d("CallTracker", "تم الرد على مكالمة واردة من: ${record.name ?: record.number}")
                    // TODO: تحديث تاريخ آخر تواصل في قاعدة بيانات Room
                }
            }
        }
    }
}
