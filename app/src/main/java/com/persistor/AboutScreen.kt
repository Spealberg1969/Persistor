package com.persistor

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

private const val ABOUT_SITE = "https://spealberg1969.github.io/Persistor/"
private const val ABOUT_EMAIL = "persistor.zip.scan.camera@gmail.com"

@Composable
internal fun ColumnScope.AboutContent() {
    val context = LocalContext.current

    // Если подходящего приложения нет, показываем адрес, чтобы его можно было переписать.
    fun startExternal(intent: Intent, address: String) {
        runCatching { context.startActivity(intent) }
            .onFailure { Toast.makeText(context, address, Toast.LENGTH_LONG).show() }
    }

    Image(
        painterResource(R.drawable.about_logo),
        contentDescription = "Persistor",
        modifier = Modifier.size(128.dp).align(Alignment.CenterHorizontally),
    )
    Spacer(Modifier.height(12.dp))
    Text(tr(R.string.about_text))
    Spacer(Modifier.height(8.dp))
    Text(tr(R.string.about_developer))
    Spacer(Modifier.height(8.dp))
    Text(tr(R.string.about_site))
    AboutLink(ABOUT_SITE) { startExternal(Intent(Intent.ACTION_VIEW, Uri.parse(ABOUT_SITE)), ABOUT_SITE) }
    Text(tr(R.string.about_email))
    AboutLink(ABOUT_EMAIL) { startExternal(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$ABOUT_EMAIL")), ABOUT_EMAIL) }
}

@Composable
private fun AboutLink(text: String, onClick: () -> Unit) {
    Text(
        text,
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
    )
}
