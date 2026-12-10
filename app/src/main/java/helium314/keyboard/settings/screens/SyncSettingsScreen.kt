// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import helium314.keyboard.latin.R
import helium314.keyboard.latin.sync.CloudBackupInfo
import helium314.keyboard.latin.sync.SyncRepository
import helium314.keyboard.latin.sync.SyncState
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.dialogs.ConfirmationDialog
import helium314.keyboard.settings.preferences.Preference
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun SyncSettingsScreen(
    onClickBack: () -> Unit,
) {
    val context = LocalContext.current
    val repository = remember { SyncRepository(context) }
    val scope = rememberCoroutineScope()

    var state by remember { mutableStateOf(repository.getCurrentState()) }
    var isLoading by remember { mutableStateOf(false) }
    var loadingMessage by remember { mutableStateOf("") }

    var isRegisterMode by rememberSaveable { mutableStateOf(false) }
    var emailInput by rememberSaveable { mutableStateOf("") }
    var passwordInput by rememberSaveable { mutableStateOf("") }

    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    var availableBackups by remember { mutableStateOf<List<CloudBackupInfo>?>(null) }

    fun refreshState() {
        state = repository.getCurrentState()
    }

    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.sync_settings_title),
        settings = emptyList(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            when (val s = state) {
                is SyncState.SignedOut -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                text = if (isRegisterMode) "Create SleekType Account" else "Log In to SleekType Sync",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "End-to-end encrypted backup of your clipboard history and settings.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(18.dp))

                            OutlinedTextField(
                                value = emailInput,
                                onValueChange = { emailInput = it },
                                label = { Text("Email address") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(12.dp))

                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = { Text("Password") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(20.dp))

                            Button(
                                onClick = {
                                    val email = emailInput.trim()
                                    val password = passwordInput
                                    if (email.isBlank() || !email.contains("@")) {
                                        Toast.makeText(context, "Please enter a valid email address", Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    if (password.length < 6) {
                                        Toast.makeText(context, "Password must be at least 6 characters", Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }

                                    isLoading = true
                                    loadingMessage = if (isRegisterMode) "Creating account..." else "Logging in..."
                                    scope.launch {
                                        val res = if (isRegisterMode) {
                                            repository.register(email, password)
                                        } else {
                                            repository.login(email, password)
                                        }
                                        isLoading = false
                                        res.onSuccess {
                                            refreshState()
                                            Toast.makeText(context, if (isRegisterMode) "Account created!" else "Logged in!", Toast.LENGTH_SHORT).show()
                                        }.onFailure {
                                            Toast.makeText(context, it.message ?: "Authentication failed", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (isRegisterMode) "Create Account" else "Log In")
                            }

                            Spacer(modifier = Modifier.height(10.dp))

                            TextButton(
                                onClick = { isRegisterMode = !isRegisterMode },
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                            ) {
                                Text(if (isRegisterMode) "Already have an account? Log In" else "Don't have an account? Create one")
                            }
                        }
                    }
                }

                is SyncState.Ready -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f))
                    ) {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                text = "Account",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = s.email,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            if (s.lastSyncedAt > 0) {
                                val dateStr = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()).format(Date(s.lastSyncedAt))
                                Text(
                                    text = "Last synced: $dateStr",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text(
                                    text = "Never backed up yet",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    var clipboardSync by remember { mutableStateOf(repository.isClipboardSyncEnabled()) }
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.sync_clipboard_title)) },
                        supportingContent = { Text(stringResource(R.string.sync_clipboard_desc)) },
                        trailingContent = {
                            Switch(
                                checked = clipboardSync,
                                onCheckedChange = {
                                    clipboardSync = it
                                    repository.setClipboardSyncEnabled(it)
                                }
                            )
                        }
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                isLoading = true
                                loadingMessage = "Backing up to cloud..."
                                scope.launch {
                                    val res = repository.syncTo()
                                    isLoading = false
                                    res.onSuccess {
                                        refreshState()
                                        Toast.makeText(context, "Cloud backup completed!", Toast.LENGTH_SHORT).show()
                                    }.onFailure {
                                        Toast.makeText(context, "Backup failed: ${it.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.sync_to_cloud))
                        }

                        Button(
                            onClick = {
                                isLoading = true
                                loadingMessage = "Checking cloud backups..."
                                scope.launch {
                                    val listRes = repository.listCloudBackups()
                                    isLoading = false
                                    listRes.onSuccess { list ->
                                        if (list.isEmpty()) {
                                            Toast.makeText(context, "No cloud backup found for this account.", Toast.LENGTH_SHORT).show()
                                        } else {
                                            availableBackups = list
                                        }
                                    }.onFailure {
                                        Toast.makeText(context, "Failed to load backups: ${it.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.sync_from_cloud))
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Up to 5 timestamped backups are kept in the cloud. Creating a 6th overwrites the oldest.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(24.dp))

                    Preference(
                        name = stringResource(R.string.sync_delete_cloud_data),
                        onClick = { showDeleteConfirm = true }
                    )

                    Preference(
                        name = stringResource(R.string.sync_sign_out),
                        onClick = {
                            repository.signOut()
                            refreshState()
                        }
                    )
                }
            }

            if (isLoading) {
                Spacer(modifier = Modifier.height(24.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(loadingMessage, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    if (availableBackups != null) {
        val backups = availableBackups!!
        val dateFormat = remember { SimpleDateFormat("MMM dd, yyyy HH:mm:ss", Locale.getDefault()) }
        AlertDialog(
            onDismissRequest = { availableBackups = null },
            title = { Text("Choose backup to restore") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    backups.forEachIndexed { index, backup ->
                        val dateText = if (backup.createdAt > 0) dateFormat.format(Date(backup.createdAt)) else "Unknown time"
                        val sizeKb = (backup.size / 1024.0).coerceAtLeast(1.0).toInt()
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    availableBackups = null
                                    isLoading = true
                                    loadingMessage = "Restoring from cloud..."
                                    scope.launch {
                                        val res = repository.syncFrom(backup.id)
                                        isLoading = false
                                        res.onSuccess {
                                            refreshState()
                                            Toast.makeText(context, context.getString(R.string.backup_restored), Toast.LENGTH_LONG).show()
                                        }.onFailure {
                                            Toast.makeText(context, "Restore failed: ${it.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            )
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = if (index == 0) "$dateText (Latest)" else dateText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (index == 0) FontWeight.Bold else FontWeight.Medium
                                )
                                Text(
                                    text = "Size: ~$sizeKb KB",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { availableBackups = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    if (showDeleteConfirm) {
        ConfirmationDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.sync_delete_cloud_data)) },
            content = { Text(stringResource(R.string.sync_delete_cloud_warning)) },
            confirmButtonText = stringResource(R.string.delete),
            onConfirmed = {
                showDeleteConfirm = false
                isLoading = true
                loadingMessage = "Deleting cloud data..."
                scope.launch {
                    val res = repository.deleteCloudBackup()
                    isLoading = false
                    res.onSuccess {
                        Toast.makeText(context, "Cloud backup deleted", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(context, "Failed: ${it.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }
}
