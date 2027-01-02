package com.persistor

import android.util.Patterns
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.mail.AuthenticationFailedException

/** Настройки Gmail-аккаунта для автоматической отправки. */
@Composable
fun AutoSendAccount() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf(SmtpAccount.email(context)) }
    var password by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(SmtpAccount.password(context) != null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val status by Outbox.status.collectAsState()
    LaunchedEffect(Unit) { Outbox.loadStatus(context) }

    PText(tr(R.string.auto_send_help), style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(
        value = email,
        onValueChange = { email = it },
        label = { Text(tr(R.string.auto_send_email)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        colors = themedFieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text(tr(if (saved) R.string.auto_send_password_saved else R.string.auto_send_password)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        colors = themedFieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
    PFilledButton(
        enabled = !busy && Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches() && (password.isNotBlank() || saved),
        onClick = {
            busy = true
            message = "…"
            scope.launch {
                message = withContext(Dispatchers.IO) {
                    try {
                        val pass = password.replace(" ", "").ifEmpty { SmtpAccount.password(context).orEmpty() }
                        SmtpSender.checkLogin(email.trim(), pass)
                        SmtpAccount.save(context, email.trim(), pass)
                        tr(R.string.auto_send_login_ok)
                    } catch (e: AuthenticationFailedException) {
                        tr(R.string.auto_send_auth)
                    } catch (e: Exception) {
                        e.message ?: e.javaClass.simpleName
                    }
                }
                saved = SmtpAccount.password(context) != null
                password = ""
                busy = false
                ProcessingService.ensureStarted(context)
            }
        },
    ) { Text(tr(R.string.auto_send_check)) }
    if (message.isNotEmpty()) PText(message, style = MaterialTheme.typography.bodySmall)
    if (status.isNotEmpty()) PText(status, style = MaterialTheme.typography.bodySmall)
}
