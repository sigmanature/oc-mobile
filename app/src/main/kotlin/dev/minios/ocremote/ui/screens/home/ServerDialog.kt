package dev.minios.ocremote.ui.screens.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.CredentialMode
import dev.minios.ocremote.domain.model.RemotePlatform
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions

/**
 * Parse and validate a server URL string.
 * Accepts formats like:
 *   http://192.168.0.10:4096
 *   https://192.168.0.10
 *   https://my-server.example.com:4848
 *   192.168.0.10:4096           -> defaults to http://
 *   192.168.0.10                -> defaults to http://
 *
 * Returns the normalized URL (with scheme) or null if invalid.
 */
private fun validateAndNormalizeUrl(input: String): String? {
    val trimmed = input.trim()
    if (trimmed.isBlank()) return null

    // Add scheme if missing
    val withScheme = if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
        "http://$trimmed"
    } else {
        trimmed
    }

    return try {
        val url = java.net.URL(withScheme)
        // Must have a host
        if (url.host.isNullOrBlank()) return null
        // Port must be valid if specified
        if (url.port != -1 && url.port !in 1..65535) return null
        // Rebuild a clean URL (scheme + host + optional port)
        val port = url.port
        if (port != -1) {
            "${url.protocol}://${url.host}:$port"
        } else {
            "${url.protocol}://${url.host}"
        }
    } catch (e: Exception) {
        null
    }
}

private fun deriveServerNameFromUrl(normalizedUrl: String): String {
    return try {
        val url = java.net.URL(normalizedUrl)
        val host = url.host
        val port = url.port
        if (port != -1) "$host:$port" else host
    } catch (_: Exception) {
        normalizedUrl
            .removePrefix("http://")
            .removePrefix("https://")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerDialog(
    server: ServerConfig?,
    recentSshHosts: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onSave: (ServerConfig) -> Unit,
) {
    var name by remember { mutableStateOf(server?.name ?: "") }
    var url by remember { mutableStateOf(server?.url ?: "http://") }
    var username by remember { mutableStateOf(server?.username ?: "opencode") }
    var password by remember { mutableStateOf(server?.password ?: "") }
    var credentialMode by remember {
        mutableStateOf(
            server?.credentialMode
                ?: if (server?.sshEnabled == true) CredentialMode.AUTO else CredentialMode.MANUAL
        )
    }
    var passwordVisible by remember { mutableStateOf(false) }
    var autoConnect by remember { mutableStateOf(server?.autoConnect ?: false) }

    var sshEnabled by remember { mutableStateOf(server?.sshEnabled ?: false) }
    var remotePlatform by remember { mutableStateOf(server?.remotePlatform ?: RemotePlatform.AUTO) }
    var platformMenuExpanded by remember { mutableStateOf(false) }
    var sshHost by remember { mutableStateOf(server?.sshHost ?: "") }
    var sshPort by remember { mutableStateOf((server?.sshPort ?: 22).toString()) }
    var sshUsername by remember { mutableStateOf(server?.sshUsername ?: "") }
    var sshPassword by remember { mutableStateOf(server?.sshPassword ?: "") }
    var sshPasswordVisible by remember { mutableStateOf(false) }
    var sshRemoteHost by remember { mutableStateOf(server?.sshRemoteHost ?: "127.0.0.1") }
    var sshRemotePort by remember { mutableStateOf((server?.sshRemotePort ?: 49374).toString()) }
    var sshLocalPort by remember { mutableStateOf((server?.sshLocalPort ?: 49374).toString()) }

    var defaultDirectory by remember { mutableStateOf(server?.defaultDirectory ?: "") }

    var urlError by remember { mutableStateOf<String?>(null) }
    var sshError by remember { mutableStateOf<String?>(null) }

    val urlRequiredText = stringResource(R.string.server_url)
    val urlInvalidText = stringResource(R.string.server_invalid_url)
    val dialogMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.9f
    val scrollState = rememberScrollState()

    val isAmoled = isAmoledTheme()
    val switchColors = if (isAmoled) {
        SwitchDefaults.colors(
            checkedThumbColor = MaterialTheme.colorScheme.primary,
            checkedTrackColor = Color.Black,
            checkedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            uncheckedTrackColor = Color.Black,
            uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)
        )
    } else {
        SwitchDefaults.colors()
    }

    fun syncLocalUrl() {
        if (!sshEnabled) return
        val port = sshLocalPort.toIntOrNull() ?: 49374
        url = "http://127.0.0.1:$port"
    }

    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().heightIn(max = dialogMaxHeight),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (server != null) stringResource(R.string.home_edit) else stringResource(R.string.server_add),
                    style = MaterialTheme.typography.titleMedium
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.server_name)) },
                    placeholder = { Text(stringResource(R.string.server_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = "OpenCode 服务",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )

                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        urlError = null
                    },
                    enabled = !sshEnabled,
                    label = { Text(stringResource(R.string.server_url)) },
                    placeholder = { Text(stringResource(R.string.server_url_hint)) },
                    isError = urlError != null,
                    supportingText = if (urlError != null) {
                        { Text(urlError!!) }
                    } else {
                        {
                            Text(
                                if (sshEnabled) {
                                    "SSH 隧道启用时，这里自动使用本地隧道地址"
                                } else {
                                    stringResource(R.string.server_url_example)
                                }
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.server_username)) },
                    placeholder = { Text(stringResource(R.string.server_username_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        credentialMode = if (it.isBlank()) {
                            CredentialMode.AUTO
                        } else {
                            CredentialMode.MANUAL
                        }
                    },
                    label = {
                        Text(
                            if (sshEnabled) "opencode 密码（可选）"
                            else stringResource(R.string.server_password)
                        )
                    },
                    visualTransformation = if (passwordVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                imageVector = if (passwordVisible) Lucide.EyeOff else Lucide.Eye,
                                contentDescription = null,
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    supportingText = {
                        Text(
                            if (sshEnabled) {
                                if (credentialMode == CredentialMode.AUTO) {
                                    "自动获取；401 时自动刷新；也可手动填写（清空可恢复自动）"
                                } else {
                                    "手动密码；401 时不会自动刷新；清空可恢复自动获取"
                                }
                            } else {
                                "opencode 的 server password 或 pair token"
                            }
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (sshEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "自动获取 opencode 密码",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = "密码失效（401）时自动重新获取",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = credentialMode == CredentialMode.AUTO,
                            onCheckedChange = { auto ->
                                credentialMode = if (auto) {
                                    CredentialMode.AUTO
                                } else {
                                    CredentialMode.MANUAL
                                }
                            },
                            colors = switchColors,
                        )
                    }
                }

                OutlinedTextField(
                    value = defaultDirectory,
                    onValueChange = { defaultDirectory = it },
                    label = { Text("默认工作区") },
                    placeholder = { Text("/home/user/project") },
                    singleLine = true,
                    supportingText = { Text("连接后优先显示这个目录下的会话") },
                    modifier = Modifier.fillMaxWidth()
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.24f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "通过 SSH 隧道",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "适用于只能 SSH 访问的服务器",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Switch(
                                checked = sshEnabled,
                                onCheckedChange = {
                                    sshEnabled = it
                                    sshError = null
                                    if (it) {
                                        if (sshHost.isBlank()) sshHost = ""
                                        syncLocalUrl()
                                    }
                                },
                                colors = switchColors
                            )
                        }

                        if (sshEnabled) {
                            fun platformLabel(platform: RemotePlatform): String = when (platform) {
                                RemotePlatform.AUTO -> "自动（推荐）"
                                RemotePlatform.LINUX -> "Linux（含 SSH 直接进 WSL）"
                                RemotePlatform.WSL -> "WSL（SSH 进 Windows）"
                                RemotePlatform.WINDOWS -> "Windows 原生"
                            }

                            ExposedDropdownMenuBox(
                                expanded = platformMenuExpanded,
                                onExpandedChange = { platformMenuExpanded = it },
                            ) {
                                OutlinedTextField(
                                    value = platformLabel(remotePlatform),
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text("远端系统") },
                                    trailingIcon = {
                                        ExposedDropdownMenuDefaults.TrailingIcon(platformMenuExpanded)
                                    },
                                    supportingText = {
                                        Text("自动会先探测 Linux，再尝试 WSL / Windows")
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .menuAnchor(),
                                )
                                ExposedDropdownMenu(
                                    expanded = platformMenuExpanded,
                                    onDismissRequest = { platformMenuExpanded = false },
                                ) {
                                    RemotePlatform.entries.forEach { platform ->
                                        DropdownMenuItem(
                                            text = { Text(platformLabel(platform)) },
                                            onClick = {
                                                remotePlatform = platform
                                                platformMenuExpanded = false
                                            },
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = sshHost,
                                onValueChange = { sshHost = it; sshError = null },
                                label = { Text("SSH 主机") },
                                placeholder = { Text("主机名或 IP") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            val recentHosts = recentSshHosts
                                .filter { it.isNotBlank() && it != sshHost }
                                .distinct()
                            if (recentHosts.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    recentHosts.forEach { host ->
                                        AssistChip(
                                            onClick = {
                                                sshHost = host
                                                sshError = null
                                            },
                                            label = { Text(host) },
                                        )
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = sshPort,
                                    onValueChange = { sshPort = it.filter(Char::isDigit) },
                                    label = { Text("SSH 端口") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(0.4f)
                                )
                                OutlinedTextField(
                                    value = sshUsername,
                                    onValueChange = { sshUsername = it },
                                    label = { Text("SSH 用户名") },
                                    placeholder = { Text("用户名") },
                                    singleLine = true,
                                    modifier = Modifier.weight(0.6f)
                                )
                            }

                            OutlinedTextField(
                                value = sshPassword,
                                onValueChange = { sshPassword = it },
                                label = { Text("SSH 密码") },
                                visualTransformation = if (sshPasswordVisible) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                trailingIcon = {
                                    IconButton(onClick = { sshPasswordVisible = !sshPasswordVisible }) {
                                        Icon(
                                            imageVector = if (sshPasswordVisible) Lucide.EyeOff else Lucide.Eye,
                                            contentDescription = null,
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = sshRemoteHost,
                                    onValueChange = { sshRemoteHost = it },
                                    label = { Text("远端地址") },
                                    placeholder = { Text("127.0.0.1") },
                                    singleLine = true,
                                    modifier = Modifier.weight(0.6f)
                                )
                                OutlinedTextField(
                                    value = sshRemotePort,
                                    onValueChange = { sshRemotePort = it.filter(Char::isDigit) },
                                    label = { Text("远端端口") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(0.4f)
                                )
                            }

                            OutlinedTextField(
                                value = sshLocalPort,
                                onValueChange = {
                                    sshLocalPort = it.filter(Char::isDigit)
                                    syncLocalUrl()
                                },
                                label = { Text("本地端口") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                supportingText = { Text("应用将连接 http://127.0.0.1:$sshLocalPort") },
                                modifier = Modifier.fillMaxWidth()
                            )

                            if (sshError != null) {
                                Text(
                                    text = sshError!!,
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.24f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.server_auto_connect),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = stringResource(R.string.server_auto_connect_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(
                            checked = autoConnect,
                            onCheckedChange = { autoConnect = it },
                            colors = switchColors
                        )
                    }
                }
            }

            AppDialogActions(
                dismissText = stringResource(R.string.server_cancel),
                confirmText = stringResource(R.string.server_save),
                onDismiss = onDismiss,
                onConfirm = {
                    urlError = if (sshEnabled) null else {
                        val normalized = validateAndNormalizeUrl(url)
                        when {
                            url.isBlank() -> urlRequiredText
                            normalized == null -> urlInvalidText
                            else -> null
                        }
                    }

                    val sshPortValue = sshPort.toIntOrNull()
                    val sshRemotePortValue = sshRemotePort.toIntOrNull()
                    val sshLocalPortValue = sshLocalPort.toIntOrNull()
                    sshError = if (!sshEnabled) null else {
                        when {
                            sshHost.isBlank() -> "请填写 SSH 主机"
                            sshUsername.isBlank() -> "请填写 SSH 用户名"
                            sshPortValue == null || sshPortValue !in 1..65535 -> "SSH 端口无效"
                            sshRemotePortValue == null || sshRemotePortValue !in 1..65535 -> "远端端口无效"
                            sshLocalPortValue == null || sshLocalPortValue !in 1..65535 -> "本地端口无效"
                            else -> null
                        }
                    }

                    if (urlError == null && sshError == null) {
                        val localPort = sshLocalPort.toIntOrNull() ?: 49374
                        val finalUrl = if (sshEnabled) {
                            "http://127.0.0.1:$localPort"
                        } else {
                            validateAndNormalizeUrl(url) ?: url
                        }
                        val finalName = name.trim().ifBlank {
                            if (sshEnabled) sshHost.trim() else deriveServerNameFromUrl(finalUrl)
                        }
                        val base = server ?: ServerConfig(id = "", url = finalUrl)
                        onSave(
                            base.copy(
                                name = finalName,
                                url = finalUrl,
                                username = username.ifBlank { "opencode" },
                                password = password,
                                credentialMode = when {
                                    !sshEnabled -> CredentialMode.MANUAL
                                    password.isBlank() -> CredentialMode.AUTO
                                    else -> credentialMode
                                },
                                autoConnect = autoConnect,
                                sshEnabled = sshEnabled,
                                remotePlatform = remotePlatform,
                                sshHost = sshHost.trim().ifBlank { null },
                                sshPort = sshPort.toIntOrNull() ?: 22,
                                sshUsername = sshUsername.trim().ifBlank { null },
                                sshPassword = sshPassword.ifBlank { null },
                                sshRemoteHost = sshRemoteHost.trim().ifBlank { "127.0.0.1" },
                                sshRemotePort = sshRemotePort.toIntOrNull() ?: 49374,
                                sshLocalPort = localPort,
                                defaultDirectory = defaultDirectory.trim().ifBlank { null },
                            ),
                        )
                    }
                },
            )
        }
    }
}
