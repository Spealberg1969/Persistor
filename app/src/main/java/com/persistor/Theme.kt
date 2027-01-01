package com.persistor

import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

enum class ThemeMode(val key: String, val titleRes: Int) {
    LIGHT("light", R.string.theme_light),
    DARK("dark", R.string.theme_dark),
    AMOLED("amoled", R.string.theme_amoled);

    val title: String get() = tr(titleRes)


    companion object {
        fun fromKey(k: String?): ThemeMode = entries.firstOrNull { it.key == k } ?: LIGHT
    }
}

/** В тёмной и AMOLED-темах у кнопок и надписей тонкий оранжевый контур. */
val LocalFramed = compositionLocalOf { false }
val FrameOrange = Color(0xFFFF9800)

/** Monet (динамические цвета из обоев) есть начиная с Android 12. */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
fun monetSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

/** Включены ли сейчас цвета Monet. */
val LocalMonet = compositionLocalOf { false }

/** Цвет контура: оранжевый, а при Monet берётся из палитры обоев. */
val LocalFrameColor = compositionLocalOf { FrameOrange }

@Composable
fun PersistorTheme(mode: ThemeMode, monet: Boolean = false, content: @Composable () -> Unit) {
    val dynamic = monet && monetSupported()
    val scheme = themeColorScheme(mode, if (dynamic) LocalContext.current else null)
    CompositionLocalProvider(
        LocalFramed provides (mode != ThemeMode.LIGHT),
        LocalMonet provides dynamic,
        LocalFrameColor provides if (dynamic) scheme.primary else FrameOrange,
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

/** [monetContext] != null — взять палитру Monet (на Android 11 и ниже игнорируется). */
internal fun themeColorScheme(mode: ThemeMode, monetContext: Context? = null): ColorScheme {
    val dynamic = monetContext?.takeIf { monetSupported() }
    return when (mode) {
        ThemeMode.LIGHT -> if (dynamic != null) dynamicLightColorScheme(dynamic) else lightColorScheme()
        ThemeMode.DARK -> if (dynamic != null) dynamicDarkColorScheme(dynamic) else darkColorScheme()
        ThemeMode.AMOLED -> {
            val base = if (dynamic != null) dynamicDarkColorScheme(dynamic) else darkColorScheme()
            base.copy(
                background = Color.Black,
                surface = Color.Black,
                surfaceVariant = Color(0xFF121212),
            )
        }
    }
}

/** Тонкая оранжевая рамка (только в тёмных темах). */
@Composable
fun Modifier.framed(shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(6.dp)): Modifier =
    if (LocalFramed.current) this.border(0.8.dp, LocalFrameColor.current, shape) else this

/** Надпись: в тёмных темах обводится тонкой оранжевой рамкой. */
@Composable
fun PText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign? = null,
) {
    val m = if (LocalFramed.current) {
        modifier.border(0.8.dp, LocalFrameColor.current, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
    } else modifier
    Text(text = text, modifier = m, color = color, maxLines = maxLines, overflow = overflow, style = style, textAlign = textAlign)
}

@Composable
fun PButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val m = if (LocalFramed.current) {
        modifier.border(0.8.dp, if (enabled) LocalFrameColor.current else LocalFrameColor.current.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
    } else modifier
    TextButton(onClick = onClick, modifier = m, enabled = enabled, contentPadding = contentPadding, content = content)
}

@Composable
fun POutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    if (LocalFramed.current) {
        OutlinedButton(
            onClick = onClick, modifier = modifier, enabled = enabled, contentPadding = contentPadding,
            border = BorderStroke(0.8.dp, if (enabled) LocalFrameColor.current else LocalFrameColor.current.copy(alpha = 0.35f)),
            content = content,
        )
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled, contentPadding = contentPadding, content = content)
    }
}

@Composable
fun PFilledButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val m = if (LocalFramed.current) {
        modifier.border(0.8.dp, if (enabled) LocalFrameColor.current else LocalFrameColor.current.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
    } else modifier
    Button(onClick = onClick, modifier = m, enabled = enabled, content = content)
}

@Composable
fun themedFieldColors(): TextFieldColors =
    if (LocalFramed.current) {
        OutlinedTextFieldDefaults.colors(
            focusedBorderColor = LocalFrameColor.current,
            unfocusedBorderColor = LocalFrameColor.current.copy(alpha = 0.6f),
        )
    } else OutlinedTextFieldDefaults.colors()

/** Круглая рамка для кнопок-иконок. */
@Composable
fun Modifier.framedCircle(): Modifier =
    if (LocalFramed.current) this.border(0.8.dp, LocalFrameColor.current, CircleShape) else this
