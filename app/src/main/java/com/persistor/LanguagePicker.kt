package com.persistor

import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat

private val supportedLanguages = listOf(
    "ru" to R.string.language_name_ru,
    "uk" to R.string.language_name_uk,
    "en" to R.string.language_name_en,
    "de" to R.string.language_name_de,
    "fr" to R.string.language_name_fr,
    "es" to R.string.language_name_es,
    "it" to R.string.language_name_it,
    "pt" to R.string.language_name_pt,
    "zh" to R.string.language_name_zh,
    "he" to R.string.language_name_he,
    "ar" to R.string.language_name_ar,
    "ko" to R.string.language_name_ko,
    "tr" to R.string.language_name_tr,
    "hi" to R.string.language_name_hi,
    "id" to R.string.language_name_id,
    "sq" to R.string.language_name_sq,
    "hu" to R.string.language_name_hu,
    "ro" to R.string.language_name_ro,
    "ja" to R.string.language_name_ja,
    "da" to R.string.language_name_da,
    "sv" to R.string.language_name_sv,
    "nb" to R.string.language_name_nb,
    "is" to R.string.language_name_is,
    "fo" to R.string.language_name_fo,
    "fi" to R.string.language_name_fi,
    "et" to R.string.language_name_et,
    "lv" to R.string.language_name_lv,
    "lt" to R.string.language_name_lt,
    "nl" to R.string.language_name_nl,
    "pl" to R.string.language_name_pl,
    "bg" to R.string.language_name_bg,
    "ga" to R.string.language_name_ga,
    "gd" to R.string.language_name_gd,
    "be" to R.string.language_name_be,
    "az" to R.string.language_name_az,
    "uz" to R.string.language_name_uz,
    "kk" to R.string.language_name_kk,
    "ky" to R.string.language_name_ky,
    "ka" to R.string.language_name_ka,
    "hy" to R.string.language_name_hy,
    "tg" to R.string.language_name_tg,
    "tk" to R.string.language_name_tk,
)

internal fun languageChosen(): Boolean = !AppCompatDelegate.getApplicationLocales().isEmpty

@Composable
internal fun LanguagePicker(required: Boolean, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!required) onClose() },
        title = { Text(tr(R.string.choose_language)) },
        text = {
            val scroll = rememberScrollState()
            val scope = rememberCoroutineScope()
            val accent = MaterialTheme.colorScheme.primary
            Column(Modifier.heightIn(max = 480.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                ScrollArrow("▲", scroll.canScrollBackward) { scope.launch { scroll.animateScrollBy(-400f) } }
                Box(
                    Modifier.weight(1f, fill = false).drawWithContent {
                        drawContent()
                        val max = scroll.maxValue
                        if (max > 0 && max != Int.MAX_VALUE) {
                            // Всегда видимый бегунок: показывает, что список длиннее окна.
                            val width = 4.dp.toPx()
                            val thumb = size.height * size.height / (size.height + max)
                            val x = if (layoutDirection == LayoutDirection.Rtl) 0f else size.width - width
                            drawRoundRect(accent.copy(alpha = 0.18f), Offset(x, 0f), Size(width, size.height), CornerRadius(width / 2))
                            drawRoundRect(accent, Offset(x, (size.height - thumb) * scroll.value / max), Size(width, thumb), CornerRadius(width / 2))
                        }
                    },
                ) {
                    Column(Modifier.verticalScroll(scroll).padding(horizontal = 8.dp)) {
                        supportedLanguages.forEach { (tag, name) ->
                            TextButton(
                                onClick = {
                                    onClose()
                                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(tr(name), modifier = Modifier.fillMaxWidth()) }
                        }
                    }
                }
                ScrollArrow("▼", scroll.canScrollForward) { scope.launch { scroll.animateScrollBy(400f) } }
            }
        },
        confirmButton = {},
    )
}

/** Стрелка над или под списком; место под неё сохраняется, чтобы список не прыгал. */
@Composable
private fun ScrollArrow(symbol: String, visible: Boolean, onClick: () -> Unit) {
    Text(
        symbol,
        color = if (visible) MaterialTheme.colorScheme.primary else Color.Transparent,
        modifier = Modifier.clickable(enabled = visible, onClick = onClick).padding(horizontal = 32.dp, vertical = 4.dp),
    )
}
