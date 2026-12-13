package com.interstellar.proxy.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.interstellar.proxy.R
import com.interstellar.proxy.data.subscription.SubscriptionQr
import com.interstellar.proxy.ui.theme.LocalInterstellarColors

@Composable
fun AddSubscriptionDialog(
    onDismiss: () -> Unit,
    onAddUrl: (name: String, url: String) -> Unit,
    onAddText: (name: String, text: String) -> Unit,
    loading: Boolean = false,
    onCancel: () -> Unit = {},
    error: String? = null,
    /** Opens the QR scanner; covers both tabs — the payload is routed by its type. */
    onScan: () -> Unit = {},
    /** The last scanned payload, filled into its tab; the import itself is the caller's. */
    prefill: SubscriptionQr.Draft? = null,
) {
    val colors = LocalInterstellarColors.current
    var name by remember(prefill) { mutableStateOf((prefill as? SubscriptionQr.Draft.Url)?.name.orEmpty()) }
    var url by remember(prefill) { mutableStateOf((prefill as? SubscriptionQr.Draft.Url)?.url.orEmpty()) }
    var text by remember(prefill) { mutableStateOf((prefill as? SubscriptionQr.Draft.Text)?.text.orEmpty()) }
    var mode by remember(prefill) {
        mutableStateOf(if (prefill is SubscriptionQr.Draft.Text) "text" else "url") // url | text
    }

    Dialog(onDismissRequest = { if (!loading) onDismiss() }) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(colors.panelSolid)
                .padding(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.adddlg_title),
                    color = colors.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                ScanChip(enabled = !loading, onClick = onScan)
            }

            Spacer(Modifier.height(14.dp))

            Row {
                TabChip(stringResource(R.string.adddlg_tab_url), mode == "url") { mode = "url" }
                Spacer(Modifier.width(8.dp))
                TabChip(stringResource(R.string.adddlg_tab_text), mode == "text") { mode = "text" }
            }
            Spacer(Modifier.height(12.dp))

            Field(name, { name = it }, stringResource(R.string.adddlg_field_name_optional))
            Spacer(Modifier.height(8.dp))
            if (mode == "url") {
                val context = androidx.compose.ui.platform.LocalContext.current
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.adddlg_url_placeholder), color = colors.textTertiary, fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    trailingIcon = {
                        Text(
                            stringResource(R.string.adddlg_paste),
                            color = colors.accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    runCatching {
                                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                                        val text = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                                        if (!text.isNullOrBlank()) url = text
                                    }
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = colors.text,
                        unfocusedTextColor = colors.text,
                        focusedBorderColor = colors.primaryBorder,
                        unfocusedBorderColor = colors.border,
                        cursorColor = colors.primary,
                    ),
                )
            } else {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    placeholder = {
                        Text(
                            stringResource(R.string.adddlg_text_placeholder),
                            color = colors.textTertiary,
                            fontSize = 12.sp,
                        )
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = colors.text,
                        unfocusedTextColor = colors.text,
                        focusedBorderColor = colors.primaryBorder,
                        unfocusedBorderColor = colors.border,
                        cursorColor = colors.primary,
                    ),
                )
            }

            Spacer(Modifier.height(16.dp))

            // modal dialogs cover page-level toasts — import failures must
            // be readable in-place
            if (!loading && error != null) {
                Text(
                    error,
                    color = colors.danger,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }

            val enabled = if (mode == "url") url.isNotBlank() else text.isNotBlank()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (loading) {
                    Text(
                        stringResource(R.string.adddlg_importing),
                        color = colors.textTertiary,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.width(12.dp))
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = colors.primary,
                    )
                    Spacer(Modifier.width(10.dp))
                    ActionChip(text = stringResource(R.string.adddlg_cancel), danger = true) { onCancel() }
                } else {
                    ActionChip(text = stringResource(R.string.adddlg_cancel)) { onDismiss() }
                    Spacer(Modifier.width(10.dp))
                    ActionChip(text = stringResource(R.string.adddlg_import), primary = true) {
                        if (enabled) {
                            if (mode == "url") onAddUrl(name, url) else onAddText(name, text)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanChip(enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalInterstellarColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.bgDeep)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.QrCodeScanner,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            stringResource(R.string.adddlg_scan),
            color = colors.accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalInterstellarColors.current
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) colors.primaryMuted else colors.bgDeep)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (selected) colors.primary else colors.textTertiary,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, placeholder: String) {
    val colors = LocalInterstellarColors.current
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(placeholder, color = colors.textTertiary, fontSize = 12.sp) },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = colors.text,
            unfocusedTextColor = colors.text,
            focusedBorderColor = colors.primaryBorder,
            unfocusedBorderColor = colors.border,
            cursorColor = colors.primary,
        ),
    )
}
