package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun RowScope.AgentBrowserAddressField(editingAddress: Boolean, addressDraft: String, onDraft: (String) -> Unit,
    url: String, hostLabel: String, focusRequester: FocusRequester, startEdit: () -> Unit, submit: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    if (editingAddress) {
        Box(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(scheme.surfaceContainerHigh)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (addressDraft.isEmpty()) {
                Text(
                    text = stringResource(R.string.agent_browser_address_placeholder),
                    fontSize = 13.5.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = addressDraft,
                onValueChange = onDraft,
                singleLine = true,
                textStyle = TextStyle(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                ),
                cursorBrush = SolidColor(scheme.primary),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { submit() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        }
    } else {
        Text(
            text = if (url.isBlank()) stringResource(R.string.agent_browser_address_placeholder) else hostLabel,
            fontSize = 14.sp,
            fontWeight = if (url.isBlank()) FontWeight.Normal else FontWeight.SemiBold,
            color = if (url.isBlank()) scheme.onSurfaceVariant else scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.agent_browser_address_placeholder),
                ) { startEdit() }
                .padding(horizontal = 4.dp, vertical = 6.dp),
        )
    }
}

@Composable
internal fun AgentBrowserEmptyAddress(url: String, loading: Boolean, isolated: Boolean, startEdit: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    if ((url.isBlank() || url == "about:blank") && !loading) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .padding(start = 28.dp, end = 28.dp, bottom = 68.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = DsRoundedIcons.Globe,
                contentDescription = null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.size(34.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(if (isolated) R.string.agent_browser_empty_hint
                    else R.string.agent_browser_empty_shared_hint),
                fontSize = 13.5.sp,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 16.dp),
            )
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(scheme.surfaceContainerHigh)
                    .clickable(role = Role.Button, onClick = startEdit)
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) {
                Text(
                    text = stringResource(R.string.agent_browser_address_placeholder),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                )
            }
        }
    }
}
