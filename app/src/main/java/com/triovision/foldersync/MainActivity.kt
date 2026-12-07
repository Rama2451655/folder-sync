package com.triovision.foldersync

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Logout
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.triovision.foldersync.auth.OneDriveOAuthManager
import com.triovision.foldersync.data.QueuedFolder
import com.triovision.foldersync.data.SyncStore
import com.triovision.foldersync.media.AlbumScanner
import com.triovision.foldersync.worker.DirectSyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var pendingCallbackUri by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF0F5FA8),
                    onPrimary = Color.White,
                    primaryContainer = Color(0xFFDCEBFF),
                    onPrimaryContainer = Color(0xFF062C4E),
                    secondary = Color(0xFF00897B),
                    background = Color(0xFFEEF3FA),
                    surface = Color.White,
                    onSurface = Color(0xFF101828),
                    onSurfaceVariant = Color(0xFF475467)
                )
            ) {
                TriovisionFolderSyncScreen(
                    oauthCallbackUri = pendingCallbackUri,
                    onCallbackHandled = { pendingCallbackUri = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "folderbridge" && data.host == "auth") {
            pendingCallbackUri = data
        }
    }
}

@Composable
fun TriovisionFolderSyncScreen(
    oauthCallbackUri: Uri?,
    onCallbackHandled: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SyncStore(context) }
    val oauth = remember { OneDriveOAuthManager(context) }
    val scanner = remember { AlbumScanner(context) }

    var isConnected by remember { mutableStateOf(store.isSignedIn()) }
    var accountLabel by remember { mutableStateOf(store.connectedAccountLabel) }

    var targetFolderInput by remember { mutableStateOf(store.rawDestinationInput) }
    val normalizedCloudPath = remember(targetFolderInput) {
        store.rawDestinationInput = targetFolderInput
        store.getNormalizedOneDrivePath()
    }

    var includeVideos by remember { mutableStateOf(store.includeVideos) }
    var autoSyncEnabled by remember { mutableStateOf(store.autoSyncEnabled) }
    var selectedFolders by remember { mutableStateOf<List<QueuedFolder>>(store.getSelectedFolders()) }
    var newAlbumCount by remember { mutableStateOf(0) }
    var detectedAlbumNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var statusText by remember { mutableStateOf(store.lastStatusSummary) }
    var isUploading by remember { mutableStateOf(false) }

    val pageBackground = Brush.verticalGradient(
        colors = listOf(
            Color(0xFFE3ECF7),
            Color(0xFFF3F6FB),
            Color(0xFFEAF0F8)
        )
    )

    val heroGradient = Brush.linearGradient(
        colors = listOf(
            Color(0xFF0A2540),
            Color(0xFF0F4C81),
            Color(0xFF1565C0)
        )
    )

    fun refreshAlbumScan() {
        scope.launch {
            val pending = withContext(Dispatchers.IO) {
                scanner.scanAlbumFolders(includeVideos).filterNot { store.isSynced(it.uniqueKey) }
            }
            newAlbumCount = pending.size
            detectedAlbumNames = pending.map { it.albumFolderName }.distinct()
        }
    }

    LaunchedEffect(oauthCallbackUri) {
        val uri = oauthCallbackUri ?: return@LaunchedEffect
        onCallbackHandled()
        statusText = "Signing in to Microsoft OneDrive..."
        oauth.handleAuthCallback(uri)
            .onSuccess { label ->
                isConnected = true
                accountLabel = label
                statusText = "Connected to OneDrive ($label)"
                if (autoSyncEnabled) DirectSyncWorker.schedulePeriodic(context)
            }
            .onFailure { err ->
                statusText = "Sign-in failed: ${err.message}"
            }
    }

    LaunchedEffect(Unit) {
        WorkManager.getInstance(context)
            .getWorkInfosByTagLiveData("com.triovision.foldersync.worker.DirectSyncWorker")
            .observeForever { infos ->
                val running = infos.any { it.state == WorkInfo.State.RUNNING }
                isUploading = running
                if (!running) {
                    statusText = store.lastStatusSummary
                    refreshAlbumScan()
                }
            }
    }

    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.toTypedArray()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it }) {
            if (autoSyncEnabled && isConnected) {
                DirectSyncWorker.schedulePeriodic(context)
            } else if (!autoSyncEnabled) {
                DirectSyncWorker.cancelPeriodic(context)
            }
            refreshAlbumScan()
        }
    }

    val addSingleFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val (name, count) = withContext(Dispatchers.IO) {
                val doc = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
                val folderName = doc?.name ?: treeUri.lastPathSegment ?: "SelectedFolder"
                val filesCount = scanner.scanPickedFolderTree(treeUri).size
                Pair(folderName, filesCount)
            }
            store.addSelectedFolder(treeUri.toString(), name, count)
            selectedFolders = store.getSelectedFolders()
            statusText = "Added '$name' ($count files) • ${selectedFolders.size} folder(s) queued"
        }
    }

    val addParentSubfoldersLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { parentUri ->
        if (parentUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    parentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val subfolders = withContext(Dispatchers.IO) {
                scanner.listImmediateSubfolders(parentUri)
            }
            if (subfolders.isEmpty()) {
                val count = withContext(Dispatchers.IO) { scanner.scanPickedFolderTree(parentUri).size }
                val name = DocumentFile.fromTreeUri(context, parentUri)?.name ?: "SelectedFolder"
                store.addSelectedFolder(parentUri.toString(), name, count)
            } else {
                for ((subUri, subName, count) in subfolders) {
                    store.addSelectedFolder(subUri.toString(), subName, count)
                }
            }
            selectedFolders = store.getSelectedFolders()
            statusText = "Queued ${selectedFolders.size} folder(s) for direct OneDrive upload"
        }
    }

    LaunchedEffect(Unit) {
        permissionLauncher.launch(requiredPermissions)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBackground)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(heroGradient)
                    .padding(horizontal = 20.dp, vertical = 20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = buildAnnotatedString {
                                withStyle(SpanStyle(color = Color(0xFF38BDF8), fontWeight = FontWeight.ExtraBold)) {
                                    append("Trio")
                                }
                                withStyle(SpanStyle(color = Color(0xFF2DD4BF), fontWeight = FontWeight.ExtraBold)) {
                                    append("vi")
                                }
                                withStyle(SpanStyle(color = Color(0xFFFB923C), fontWeight = FontWeight.ExtraBold)) {
                                    append("sion")
                                }
                            },
                            fontSize = 32.sp,
                            letterSpacing = (-0.5).sp
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color.White.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = "folder sync",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFE2E8F0),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                            )
                        }
                    }

                    if (isConnected) {
                        OutlinedButton(
                            onClick = {
                                store.signOut()
                                isConnected = false
                                DirectSyncWorker.cancelPeriodic(context)
                                statusText = "Signed out of Microsoft OneDrive"
                            },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.45f)),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Logout, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Sign Out", fontSize = 12.sp)
                        }
                    }
                }
            }

            if (!isConnected) {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFE0F2FE)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudUpload,
                                contentDescription = null,
                                tint = Color(0xFF0F5FA8),
                                modifier = Modifier.size(34.dp)
                            )
                        }

                        Text(
                            text = "Sign In to Microsoft OneDrive",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF101828),
                            textAlign = TextAlign.Center
                        )

                        Text(
                            text = "Sign in with your Microsoft OneDrive account first to upload folders directly and enable auto-sync.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF475467),
                            textAlign = TextAlign.Center
                        )

                        Button(
                            onClick = {
                                oauth.startSignIn()
                                    .onFailure { statusText = it.message ?: "Unable to launch Microsoft sign-in" }
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F5FA8)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                        ) {
                            Icon(Icons.Rounded.CloudDone, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("Sign In with Microsoft", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.72f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(0.65f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color(0xFF667085))
                        Text(
                            text = "Folder selection, destination path, and auto-sync unlock immediately after signing in.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475467)
                        )
                    }
                }
            } else {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = Color(0xFF16A34A),
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "Connected: ${accountLabel.ifBlank { "Microsoft OneDrive" }}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF101828)
                            )
                        }

                        Text(
                            text = if (detectedAlbumNames.isEmpty())
                                "Album Scanner: All album folders synced"
                            else
                                "New Album Folders (${detectedAlbumNames.size} folders, $newAlbumCount files): ${detectedAlbumNames.take(4).joinToString(", ")}${if (detectedAlbumNames.size > 4) "..." else ""}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475467)
                        )
                    }
                }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = targetFolderInput,
                            onValueChange = {
                                targetFolderInput = it
                                store.rawDestinationInput = it
                            },
                            label = { Text("OneDrive Destination Folder Path") },
                            placeholder = { Text("e.g. images or Work/SitePhotos") },
                            leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "Direct Upload Path: /${normalizedCloudPath.ifBlank { "(Root)" }}/<ExactFolderName>/",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF0F5FA8),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Include Videos", fontWeight = FontWeight.Medium, color = Color(0xFF101828))
                            Switch(
                                checked = includeVideos,
                                onCheckedChange = {
                                    includeVideos = it
                                    store.includeVideos = it
                                    refreshAlbumScan()
                                }
                            )
                        }

                        HorizontalDivider(color = Color(0xFFEAECF0))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Auto-Sync", fontWeight = FontWeight.Medium, color = Color(0xFF101828))
                                Text(
                                    text = if (autoSyncEnabled)
                                        "ON — syncs new album folders every 15 min"
                                    else
                                        "OFF — will not auto-sync in background",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF475467)
                                )
                            }
                            Switch(
                                checked = autoSyncEnabled,
                                onCheckedChange = { enabled ->
                                    autoSyncEnabled = enabled
                                    store.autoSyncEnabled = enabled
                                    if (enabled) {
                                        DirectSyncWorker.schedulePeriodic(context)
                                        statusText = "Auto-Sync turned ON → /$normalizedCloudPath"
                                    } else {
                                        DirectSyncWorker.cancelPeriodic(context)
                                        statusText = "Auto-Sync turned OFF — will not auto-sync"
                                    }
                                }
                            )
                        }
                    }
                }

                Button(
                    onClick = {
                        store.rawDestinationInput = targetFolderInput
                        if (!autoSyncEnabled) {
                            DirectSyncWorker.cancelPeriodic(context)
                            statusText = "Settings saved. Auto-Sync is OFF so no auto-sync ran."
                        } else {
                            DirectSyncWorker.schedulePeriodic(context)
                            DirectSyncWorker.syncAlbumsNow(context, force = false)
                            isUploading = true
                            statusText = "Auto-Sync running directly → /$normalizedCloudPath..."
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Save & Auto-Sync Now", fontWeight = FontWeight.SemiBold)
                }

                FilledTonalButton(
                    onClick = {
                        store.rawDestinationInput = targetFolderInput
                        DirectSyncWorker.syncAlbumsNow(context, force = true)
                        isUploading = true
                        statusText = "Uploading $newAlbumCount album file(s) directly to /$normalizedCloudPath..."
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Upload New Album Folders ($newAlbumCount)", fontWeight = FontWeight.SemiBold)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            runCatching { addSingleFolderLauncher.launch(null) }
                                .onFailure { statusText = "Picker error: ${it.message}" }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("+ Add Folder")
                    }

                    OutlinedButton(
                        onClick = {
                            runCatching { addParentSubfoldersLauncher.launch(null) }
                                .onFailure { statusText = "Picker error: ${it.message}" }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Icon(Icons.Rounded.FolderCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("+ All Subfolders")
                    }
                }

                Button(
                    onClick = {
                        store.rawDestinationInput = targetFolderInput
                        val uris = selectedFolders.mapNotNull { runCatching { Uri.parse(it.uriString) }.getOrNull() }
                        if (uris.isEmpty()) {
                            statusText = "Select one or more folders first."
                        } else {
                            DirectSyncWorker.uploadSelectedFoldersNow(context, uris)
                            isUploading = true
                            statusText = "Uploading ${uris.size} folder(s) directly to /$normalizedCloudPath..."
                        }
                    },
                    enabled = selectedFolders.isNotEmpty() && !isUploading,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0078D4)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (isUploading) "Uploading Directly to OneDrive..." else "Upload Selected Folders (${selectedFolders.size})",
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (selectedFolders.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Selected Folders (${selectedFolders.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF101828)
                        )
                        TextButton(onClick = {
                            store.clearSelectedFolders()
                            selectedFolders = emptyList()
                        }) {
                            Text("Clear All")
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        selectedFolders.forEach { folder ->
                            Card(
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(containerColor = Color.White),
                                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.dp, Color(0xFFE4E7EC), RoundedCornerShape(14.dp))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Folder,
                                            contentDescription = null,
                                            tint = Color(0xFF0F5FA8),
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Column {
                                            Text(
                                                text = "${folder.displayName} (${folder.fileCount} files)",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = Color(0xFF101828)
                                            )
                                            Text(
                                                text = "→ /${normalizedCloudPath}/${folder.displayName}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = Color(0xFF0F5FA8)
                                            )
                                        }
                                    }
                                    IconButton(onClick = {
                                        store.removeSelectedFolder(folder.uriString)
                                        selectedFolders = store.getSelectedFolders()
                                    }) {
                                        Icon(
                                            Icons.Rounded.DeleteOutline,
                                            contentDescription = "Remove",
                                            tint = Color(0xFFD92D20)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (isUploading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                )
            }

            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFDCEBFF)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFF062C4E),
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
    }
}
