package com.example.calltracker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    // عدد الأيام التي يُعد بعدها الشخص "منقطع التواصل" (يمكنك تعديل الرقم مثلاً إلى 14 أو 30)
    private val inactiveDaysThreshold = 7L

    private val requiredPermissions = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            Toast.makeText(this, "تم تفعيل المتابعة بنجاح", Toast.LENGTH_SHORT).show()
            syncAndLoadInactiveContacts()
        } else {
            Toast.makeText(this, "التطبيق يحتاج الصلاحيات لقراءة سجل المكالمات وجهات الاتصال", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (hasAllPermissions()) {
            syncAndLoadInactiveContacts()
        } else {
            checkAndRequestPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasAllPermissions()) {
            syncAndLoadInactiveContacts()
        }
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun checkAndRequestPermissions() {
        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }

    private data class ContactSummary(
        val phoneNumber: String,
        val name: String?,
        val lastContactTimestamp: Long,
        val daysAgo: Long
    )

    private fun syncAndLoadInactiveContacts() {
        val lvCalls = findViewById<ListView>(R.id.lvCalls)
        val dao = AppDatabase.getInstance(this).followUpDao()

        lifecycleScope.launch {
            val inactiveList = withContext(Dispatchers.IO) {
                val latestInteractionMap = scanSystemCallLog()
                val now = System.currentTimeMillis()
                val result = mutableListOf<ContactSummary>()

                for ((number, info) in latestInteractionMap) {
                    val (name, lastDate) = info
                    val days = TimeUnit.MILLISECONDS.toDays(now - lastDate)
                    val status = if (days >= inactiveDaysThreshold) "UNREACHED" else "CONTACTED"

                    dao.upsertContact(
                        FollowUpContact(
                            phoneNumber = number,
                            name = name,
                            status = status,
                            lastCallTimestamp = lastDate
                        )
                    )

                    if (days >= inactiveDaysThreshold) {
                        result.add(
                            ContactSummary(
                                phoneNumber = number,
                                name = name,
                                lastContactTimestamp = lastDate,
                                daysAgo = days
                            )
                        )
                    }
                }

                // ترتيب القائمة من الأطول انقطاعًا إلى الأقصر
                result.sortedByDescending { it.daysAgo }
            }

            val rows = if (inactiveList.isEmpty()) {
                listOf("لا يوجد أشخاص انقطع التواصل معهم منذ $inactiveDaysThreshold أيام أو أكثر.")
            } else {
                inactiveList.map { item ->
                    val displayName = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
                    "$displayName\n${item.phoneNumber} • آخر تواصل منذ ${item.daysAgo} يوم"
                }
            }

            lvCalls.adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_1,
                rows
            )

            if (inactiveList.isNotEmpty()) {
                lvCalls.setOnItemClickListener { _, _, position, _ ->
                    val selected = inactiveList[position]
                    showActionDialog(selected)
                }
            } else {
                lvCalls.setOnItemClickListener(null)
            }
        }
    }

    /**
     * يقرأ سجل المكالمات ويحدد تاريخ آخر تواصل فعلي (أو آخر مكالمة) لكل رقم
     */
    private fun scanSystemCallLog(): Map<String, Pair<String?, Long>> {
        val latestContactMap = mutableMapOf<String, Pair<String?, Long>>()
        val fallbackCallMap = mutableMapOf<String, Pair<String?, Long>>()

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DURATION,
            CallLog.Calls.DATE
        )

        contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            val numIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
            val nameIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
            val typeIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
            val durIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)
            val dateIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)

            while (cursor.moveToNext()) {
                val rawNum = cursor.getString(numIdx) ?: continue
                val date = cursor.getLong(dateIdx)
                if (rawNum.isBlank() || date <= 0L) continue

                val cleanNum = rawNum.trim().replace(Regex("\\s+"), "")
                val type = cursor.getInt(typeIdx)
                val duration = cursor.getLong(durIdx)

                val isRealConversation = (type == CallLog.Calls.OUTGOING_TYPE || type == CallLog.Calls.INCOMING_TYPE) && duration > 15

                if (isRealConversation && !latestContactMap.containsKey(cleanNum)) {
                    val cachedName = cursor.getString(nameIdx)
                    val resolvedName = cachedName?.takeIf { it.isNotBlank() } ?: lookupContactName(cleanNum)
                    latestContactMap[cleanNum] = Pair(resolvedName, date)
                }

                if (!fallbackCallMap.containsKey(cleanNum)) {
                    val cachedName = cursor.getString(nameIdx)
                    val resolvedName = cachedName?.takeIf { it.isNotBlank() } ?: lookupContactName(cleanNum)
                    fallbackCallMap[cleanNum] = Pair(resolvedName, date)
                }
            }
        }

        // دمج النتائج: نعتمد تاريخ آخر محادثة فعلية، وإن لم توجد نعتمد آخر محاولة اتصال
        val combined = mutableMapOf<String, Pair<String?, Long>>()
        for ((num, fallback) in fallbackCallMap) {
            combined[num] = latestContactMap[num] ?: fallback
        }
        return combined
    }

    private fun lookupContactName(phoneNumber: String): String? {
        return try {
            val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon()
                .appendPath(phoneNumber)
                .build()
            contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showActionDialog(contact: ContactSummary) {
        val displayName = contact.name?.takeIf { it.isNotBlank() } ?: contact.phoneNumber
        val model = FollowUpContact(
            phoneNumber = contact.phoneNumber,
            name = contact.name,
            status = "UNREACHED",
            lastCallTimestamp = contact.lastContactTimestamp
        )

        AlertDialog.Builder(this)
            .setTitle(displayName)
            .setMessage("آخر تواصل منذ ${contact.daysAgo} يوم (${contact.phoneNumber})")
            .setPositiveButton("اتصال") { _, _ ->
                onCallClick(model)
            }
            .setNegativeButton("واتساب") { _, _ ->
                onWhatsAppClick(model)
            }
            .setNeutralButton("إغلاق", null)
            .show()
    }

    fun onCallClick(contact: FollowUpContact) {
        ActionHelper.dialNumber(this, contact.phoneNumber)
    }

    fun onWhatsAppClick(contact: FollowUpContact) {
        val namePart = contact.name?.takeIf { it.isNotBlank() } ?: ""
        val message = "مرحباً $namePart، حاولت الاتصال بك بخصوص المتابعة."
        ActionHelper.openWhatsApp(this, contact.phoneNumber, message)
    }
}
