package com.waenhancer.ui.screens.web

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.waenhancer.ui.components.WaexConfirmationBottomSheet
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.waenhancer.app.R
import com.waenhancer.ui.components.WaexCard
import com.waenhancer.ui.components.WaexSectionHeader
import com.waenhancer.ui.components.WaexTopBar
import com.waenhancer.ui.designsystem.WaexTheme
import com.waenhancer.ui.navigation.LocalWaexNavController
import com.waenhancer.ui.screens.automation.WebAccessSection
import com.waenhancer.utils.UiText

/** WAEX Web on its own page: the switch, addresses, signed-in browsers, home Wi-Fi and accounts. */
@Composable
fun WaexWebScreen() {
    val navController = LocalWaexNavController.current
    val colors = WaexTheme.colors
    val spacing = WaexTheme.spacing
    val context = LocalContext.current
    val notices = remember { context.getSharedPreferences(NOTICE_PREFS, Context.MODE_PRIVATE) }
    var showBetaNotice by remember { mutableStateOf(!notices.getBoolean(BETA_NOTICE_SEEN, false)) }
    if (showBetaNotice) {
        val dismiss = {
            notices.edit().putBoolean(BETA_NOTICE_SEEN, true).apply()
            showBetaNotice = false
        }
        WaexConfirmationBottomSheet(
            title = UiText.get(R.string.waex_ui_web_beta_title, "WAEX Web is in beta"),
            message = UiText.get(R.string.waex_ui_web_beta_message,
                "This feature is in beta, and may have bugs. Some parts may not work with every WhatsApp " +
                    "version, and things can change between updates. If something breaks, please report it."),
            confirmLabel = UiText.get(R.string.waex_ui_web_beta_ok, "Got it"),
            onConfirm = dismiss,
            onDismiss = dismiss
        )
    }
    Scaffold(
        topBar = {
            WaexTopBar(
                title = "WAEX Web",
                onBackClick = { navController.popBack() },
                actions = { BetaBadge(Modifier.padding(end = 12.dp)) }
            )
        },
        containerColor = colors.background
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(spacing.pageMargin),
            verticalArrangement = Arrangement.spacedBy(spacing.stackLg)
        ) {
            WaexSectionHeader(
                title = UiText.get(R.string.waex_ui_web_screen_title, "Your chats in a browser"),
                subtitle = UiText.get(R.string.waex_ui_web_screen_subtitle,
                    "A WhatsApp Web alternative served by this phone, only on your own Wi-Fi.")
            )
            WaexCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    WebAccessSection()
                }
            }
        }
    }
}

private const val NOTICE_PREFS = "waex_ui_notices"
private const val BETA_NOTICE_SEEN = "waex_web_beta_notice_seen"

/** Marks WAEX Web as a beta feature. */
@Composable
fun BetaBadge(modifier: Modifier = Modifier) {
    val colors = WaexTheme.colors
    Row(modifier) {
        Text(
            text = UiText.get(R.string.waex_ui_beta, "Beta").uppercase(),
            color = colors.primary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(colors.primary.copy(alpha = 0.14f))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}
