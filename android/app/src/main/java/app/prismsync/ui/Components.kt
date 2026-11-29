package app.prismsync.ui

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.prismsync.R
import app.prismsync.core.Platform

/** Standard screen: large title, then a lazy list that leaves room for the floating tab bar. */
@Composable
fun PrismScreen(title: String, action: (@Composable () -> Unit)? = null, content: LazyListScope.() -> Unit) {
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.statusBarsPadding(),
    ) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = ScreenTitle, modifier = Modifier.weight(1f))
                action?.invoke()
            }
        }
        content()
    }
}

/** Grouped surface for the content layer (no glass here, per the design rules). */
@Composable
fun Group(label: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (label != null) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
        }
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(content = content)
        }
    }
}

@Composable
fun GroupRow(
    title: String,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    divider: Boolean = true,
    onClick: (() -> Unit)? = null,
    below: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) { leading(); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                below?.invoke()
            }
            if (trailing != null) { Spacer(Modifier.width(8.dp)); trailing() }
        }
        if (divider) HorizontalDivider(Modifier.padding(start = if (leading != null) 62.dp else 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

@Composable
fun IconTile(icon: Int, color: Color, size: Int = 34) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.27f).dp)).background(color), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, tint = Color.White, modifier = Modifier.size((size * 0.56f).dp))
    }
}

@Composable
fun PlatformAvatar(platform: Platform, size: Int = 40, dim: Boolean = false) {
    val colors = when (platform) {
        Platform.ANDROID -> listOf(Color(0xFF3DDC84), Color(0xFF0F9D58))
        Platform.IOS -> listOf(Color(0xFF636366), Color(0xFF1C1C1E))
        Platform.MACOS -> listOf(Color(0xFF5AC8FA), Color(0xFF0A7CFF))
    }
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(Brush.linearGradient(colors.map { if (dim) it.copy(alpha = 0.45f) else it })),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(if (platform == Platform.MACOS) R.drawable.ic_laptop else R.drawable.ic_phone), null,
            tint = Color.White, modifier = Modifier.size((size * 0.5f).dp))
    }
}

@Composable
fun StatusDot(online: Boolean) {
    Box(Modifier.size(9.dp).clip(CircleShape).background(if (online) PrismColors.ok else PrismColors.offline))
}

@Composable
fun ProgressLine(fraction: Float?, modifier: Modifier = Modifier) {
    if (fraction == null) {
        androidx.compose.material3.LinearProgressIndicator(modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp))
    } else {
        androidx.compose.material3.LinearProgressIndicator(progress = { fraction }, modifier = modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp),
            drawStopIndicator = {})
    }
}

@Composable
fun bytes(n: Long): String = Formatter.formatShortFileSize(LocalContext.current, n)

/** "刚刚 / 5 分钟前 / 3 小时前 / 昨天 / 4 天前 / 11月2日": the UI is Chinese, so don't follow the system locale here. */
fun relative(time: Long, now: Long = System.currentTimeMillis()): String {
    val d = (now - time).coerceAtLeast(0)
    return when {
        d < DateUtils.MINUTE_IN_MILLIS -> "刚刚"
        d < DateUtils.HOUR_IN_MILLIS -> "${d / DateUtils.MINUTE_IN_MILLIS} 分钟前"
        d < DateUtils.DAY_IN_MILLIS -> "${d / DateUtils.HOUR_IN_MILLIS} 小时前"
        d < 2 * DateUtils.DAY_IN_MILLIS -> "昨天"
        d < 7 * DateUtils.DAY_IN_MILLIS -> "${d / DateUtils.DAY_IN_MILLIS} 天前"
        else -> java.text.SimpleDateFormat("M月d日", java.util.Locale.CHINA).format(java.util.Date(time))
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp))
}
