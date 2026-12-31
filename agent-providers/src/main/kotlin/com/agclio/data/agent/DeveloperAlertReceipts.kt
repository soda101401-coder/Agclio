package com.agclio.data.agent

import android.content.Context
import com.agclio.domain.util.AlertReceiptLedger
import com.agclio.domain.util.sha256Hex

/** Only notice delivery is deduplicated; native approval/history state is not changed. */
internal object DeveloperAlertReceipts {
    private var ledger: AlertReceiptLedger? = null

    @Synchronized
    fun claim(context: Context, identity: String): Boolean {
        val receipts = ledger ?: context.applicationContext.getSharedPreferences("chat_alerts", Context.MODE_PRIVATE).let { prefs ->
            AlertReceiptLedger(
                load = { prefs.getString("developer_alert_receipts", "").orEmpty().lineSequence().filter(String::isNotBlank).toList() },
                persist = { hashes -> prefs.edit().putString("developer_alert_receipts", hashes.joinToString("\n")).commit() },
            ).also { ledger = it }
        }
        return receipts.claim(sha256Hex(identity))
    }
}
