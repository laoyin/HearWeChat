package com.hearwechat.safety

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 发送确认对话框
 * 在自动发送微信消息前，要求用户确认，避免误操作
 */
class SendConfirmation(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(
        "hear_wechat_prefs", Context.MODE_PRIVATE
    )

    /**
     * 获取上次确认状态
     */
    fun getLastConfirmation(): String? {
        return prefs.getString("last_suggestion", null)
    }

    /**
     * 保存确认状态
     */
    fun saveConfirmation(suggestion: String) {
        prefs.edit()
            .putString("last_suggestion", suggestion)
            .apply()
    }

    /**
     * 清除确认状态
     */
    fun clear() {
        prefs.edit().remove("last_suggestion").apply()
    }
}

@Composable
fun SendConfirmationDialog(
    suggestion: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    var text by remember { mutableStateOf(suggestion) }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("回复确认") },
        text = {
            Column(modifier = Modifier.padding(8.dp)) {
                Text("即将发送以下回复：")
                Text("\"$text\"", modifier = Modifier.padding(vertical = 8.dp))
                Text("可以编辑后再发送", modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("确认发送")
            }
        },
        dismissButton = {
            Button(onClick = onCancel) {
                Text("取消")
            }
        }
    )
}
