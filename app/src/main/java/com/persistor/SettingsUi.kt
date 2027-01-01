package com.persistor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Направление письма выбранного языка, когда окружающий экран принудительно слева направо. */
internal val LocalAppDirection = staticCompositionLocalOf<LayoutDirection?> { null }

/** Цвета круглых значков. */
internal enum class Tone(val back: Color, val ink: Color) {
    BLUE(Color(0xFFA8C7FA), Color(0xFF062E6F)),
    RED(Color(0xFFFFB3AE), Color(0xFF680012)),
    GREEN(Color(0xFFA6D4A0), Color(0xFF0A3910)),
    YELLOW(Color(0xFFF5D58A), Color(0xFF402D00)),
}

/** Цвета значка: фирменные или из палитры Monet. */
@Composable
private fun Tone.colors(): Pair<Color, Color> {
    if (!LocalMonet.current) return back to ink
    val c = MaterialTheme.colorScheme
    return when (this) {
        Tone.BLUE -> c.primaryContainer to c.onPrimaryContainer
        Tone.RED -> c.errorContainer to c.onErrorContainer
        Tone.GREEN -> c.secondaryContainer to c.onSecondaryContainer
        Tone.YELLOW -> c.tertiaryContainer to c.onTertiaryContainer
    }
}

/** Строка раздела: либо открывает страницу (content), либо выполняет действие (onClick). */
internal class SettingsItem(
    val icon: Int,
    val tone: Tone,
    val title: String,
    val onClick: (() -> Unit)? = null,
    val content: (@Composable ColumnScope.() -> Unit)? = null,
)

/** Экран настроек в стиле системных настроек Android: заголовок, поиск, группы карточек. */
@Composable
internal fun SettingsScreen(title: String, groups: List<List<SettingsItem>>, onClose: () -> Unit) {
    var openTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val rootScroll = rememberScrollState()
    val page = groups.flatten().firstOrNull { it.title == openTitle && it.content != null }
    BackHandler { if (page != null) openTitle = null else onClose() }

    val dark = MaterialTheme.colorScheme.background.red < 0.5f
    val monet = LocalMonet.current
    val scheme = MaterialTheme.colorScheme
    val card = when {
        monet && dark -> scheme.surfaceContainerHigh
        monet -> scheme.surfaceContainerLowest
        dark -> Color(0xFF1C2028)
        else -> Color.White
    }
    val page0 = when {
        dark -> scheme.background // в AMOLED остаётся чёрным
        monet -> scheme.surfaceContainer
        else -> Color(0xFFEFF1F7)
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = page0,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        // Оранжевые контуры здесь отключены: элементы разделены карточками.
        CompositionLocalProvider(
            LocalFramed provides false,
            LocalLayoutDirection provides (LocalAppDirection.current ?: LocalLayoutDirection.current),
        ) {
            key(page?.title) {
                Column(
                    Modifier.systemBarsPadding()
                        .verticalScroll(if (page == null) rootScroll else rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    TextButton(onClick = { if (page != null) openTitle = null else onClose() }) {
                        Text(tr(R.string.back))
                    }
                    Text(
                        page?.title ?: title,
                        fontSize = 34.sp,
                        lineHeight = 40.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 8.dp, top = 16.dp, bottom = 20.dp),
                    )
                    val content = page?.content
                    if (content != null) {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(card).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            content = content,
                        )
                    } else {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text(tr(R.string.search_settings)) },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_set_search), null) },
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp),
                        )
                        groups.map { group -> group.filter { it.title.contains(query.trim(), ignoreCase = true) } }
                            .filter { it.isNotEmpty() }
                            .forEach { group ->
                                Column(
                                    Modifier.clip(RoundedCornerShape(28.dp)),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    group.forEach { item ->
                                        SettingsRow(item, card) { item.onClick?.invoke() ?: run { openTitle = item.title } }
                                    }
                                }
                                Spacer(Modifier.height(16.dp))
                            }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsRow(item: SettingsItem, card: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).background(card)
            .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val (back, ink) = item.tone.colors()
        Box(Modifier.size(40.dp).clip(CircleShape).background(back), contentAlignment = Alignment.Center) {
            Icon(painterResource(item.icon), null, tint = ink, modifier = Modifier.size(22.dp))
        }
        Text(item.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).padding(horizontal = 14.dp))
        Text("›", fontSize = 24.sp, color = Color.Gray)
    }
}
