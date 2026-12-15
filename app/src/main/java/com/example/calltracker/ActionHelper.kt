package com.example.calltracker

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

object ActionHelper {

    fun dialNumber(context: Context, phoneNumber: String) {
        val cleanNumber = phoneNumber.trim()
        if (cleanNumber.isEmpty()) return
        val intent = Intent(Intent.ACTION_DIAL).apply {
            data = Uri.parse("tel:$cleanNumber")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openWhatsApp(context: Context, phoneNumber: String, message: String = "") {
        // إزالة أي رموز غير رقمية مثل + أو مسافات أو شرطات
        val digitsOnly = phoneNumber.replace(Regex("[^0-9]"), "")
        if (digitsOnly.isEmpty()) return

        val encodedMessage = Uri.encode(message)
        val url = if (encodedMessage.isNotEmpty()) {
            "https://wa.me/$digitsOnly?text=$encodedMessage"
        } else {
            "https://wa.me/$digitsOnly"
        }

        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse(url)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(context, "تعذر فتح واتساب على هذا الجهاز", Toast.LENGTH_SHORT).show()
        }
    }
}
