package com.myreader.core.privacy

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun PortableVaultDialog(manager: PrivacyVaultManager, uri: Uri, id: String?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exporting = id != null
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val ready = job == null && password.isNotBlank() && (!exporting || (password.length >= 10 && password == confirm))
    fun dismiss() {
        job?.cancel()
        password = ""
        confirm = ""
        close()
    }

    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false),
        onDismissRequest = ::dismiss,
        title = { Text(if (exporting) "创建加密备份" else "恢复加密备份") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (job != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在验证并逐块转存。请保持解锁，完成前不要关闭应用。")
                } else {
                    Text(if (exporting) "使用至少 10 个字符的独立口令。请妥善保存，遗忘后无法找回。"
                        else "请选择 MyReader 的 .mrb 备份并输入备份口令。恢复会新增一份文件，原件保留。")
                    OutlinedTextField(password, { password = it.take(256) }, label = { Text("备份口令") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(), singleLine = true)
                    if (exporting) OutlinedTextField(confirm, { confirm = it.take(256) }, label = { Text("再次输入") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(), singleLine = true,
                        isError = confirm.isNotEmpty() && password != confirm)
                    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ready, onClick = {
                val secret = password.toCharArray()
                password = ""
                confirm = ""
                failure = null
                job = scope.launch {
                    try {
                        if (id != null) manager.backupPrivate(id, uri, secret) else manager.restorePrivate(uri, secret)
                        Toast.makeText(context, if (exporting) "加密备份已写入" else "已恢复到隐私空间", Toast.LENGTH_SHORT).show()
                        close()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: VaultBusyException) {
                        failure = "正在处理其他文件，请稍后再试"
                    } catch (_: Exception) {
                        failure = if (exporting) "备份未完成，请检查原件、写入权限和可用空间。"
                            else "恢复失败，请检查备份口令、文件完整性和可用空间。"
                    } finally {
                        secret.fill('\u0000')
                        job = null
                    }
                }
            }) { Text(if (exporting) "创建备份" else "恢复副本") }
        },
        dismissButton = { TextButton(onClick = ::dismiss) { Text("取消") } }
    )
}
