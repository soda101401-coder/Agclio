package ai.antigem.ui.chat

import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppIconImage
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

internal enum class WelcomeMoment(val copyRes: Int, val easterEgg: Boolean = false) {
    MORNING(R.array.chat_welcome_morning),
    NOON(R.array.chat_welcome_noon),
    AFTERNOON(R.array.chat_welcome_afternoon),
    EVENING(R.array.chat_welcome_evening),
    NIGHT(R.array.chat_welcome_night),
    MIDNIGHT(R.array.chat_welcome_midnight, true),
    NOT_FOUND(R.array.chat_welcome_not_found, true),
    WISH(R.array.chat_welcome_wish, true),
    HACKER(R.array.chat_welcome_hacker, true),
    FRIDAY(R.array.chat_welcome_friday, true),
    LEAP_DAY(R.array.chat_welcome_leap_day, true),
    YEAR_END(R.array.chat_welcome_year_end, true),
    HELLO_WORLD(R.array.chat_welcome_hello_world, true)
}

/** Exact-minute surprises take priority over calendar and ordinary time-of-day greetings. */
internal fun welcomeMoment(now: LocalDateTime): WelcomeMoment {
    val minute = now.hour * 60 + now.minute
    return when {
        minute == 0 -> WelcomeMoment.MIDNIGHT
        minute == 4 * 60 + 4 -> WelcomeMoment.NOT_FOUND
        minute == 11 * 60 + 11 -> WelcomeMoment.WISH
        minute == 13 * 60 + 37 -> WelcomeMoment.HACKER
        now.monthValue == 2 && now.dayOfMonth == 29 -> WelcomeMoment.LEAP_DAY
        now.monthValue == 12 && now.dayOfMonth == 31 -> WelcomeMoment.YEAR_END
        now.dayOfWeek == DayOfWeek.FRIDAY && now.hour in 17..22 -> WelcomeMoment.FRIDAY
        now.hour in 5..10 -> WelcomeMoment.MORNING
        now.hour in 11..12 -> WelcomeMoment.NOON
        now.hour in 13..17 -> WelcomeMoment.AFTERNOON
        now.hour in 18..22 -> WelcomeMoment.EVENING
        else -> WelcomeMoment.NIGHT
    }
}

/** Stable for the local calendar day; resource entries are title/subtitle pairs. */
internal fun welcomeCopyIndex(date: LocalDate, pairCount: Int): Int =
    Math.floorMod(date.toEpochDay(), pairCount.toLong()).toInt() * 2

@Composable
private fun rememberWelcomeTime(): LocalDateTime {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    DisposableEffect(context, owner) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                now = LocalDateTime.now()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) now = LocalDateTime.now()
        }
        owner.lifecycle.addObserver(observer)
        now = LocalDateTime.now()
        onDispose {
            owner.lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }
    return now
}

@Composable
internal fun ChatWelcome() {
    val now = rememberWelcomeTime()
    var taps by rememberSaveable { mutableIntStateOf(0) }
    var revealed by rememberSaveable { mutableStateOf(false) }
    val moment = if (revealed) WelcomeMoment.HELLO_WORLD else welcomeMoment(now)
    val copy = stringArrayResource(moment.copyRes)
    val index = welcomeCopyIndex(now.toLocalDate(), copy.size / 2)
    val rotation by animateFloatAsState(
        targetValue = if (moment.easterEgg) 15f else 0f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.EMPHASIZED, AgclioDesign.reducedMotion),
        label = "welcome_mark"
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        AppIconImage(
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(AgclioDesign.radii.lg))
                .clickable {
                    if (revealed) {
                        revealed = false
                    } else {
                        taps += 1
                        if (taps == 7) {
                            revealed = true
                            taps = 0
                        }
                    }
                }
                .graphicsLayer { rotationZ = rotation },
            showBackground = false
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Text(
                text = copy[index],
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Medium),
                textAlign = TextAlign.Center
            )
            Text(
                text = copy[index + 1],
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
internal fun PaseoChatWelcome(seed: String) {
    val copy = stringArrayResource(R.array.chat_welcome_paseo)
    val pairCount = (copy.size / 2).coerceAtLeast(1)
    val index = remember(seed, pairCount) {
        kotlin.random.Random.nextInt(pairCount) * 2
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        AppIconImage(
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier.size(64.dp),
            showBackground = false
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Text(
                text = copy[index],
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Medium),
                textAlign = TextAlign.Center
            )
            Text(
                text = copy[index + 1],
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}
