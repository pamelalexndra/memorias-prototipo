package com.memorias

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.absoluteValue

private val Siena        = Color(0xFFC2743A)
private val CreamWarm    = Color(0xFFFDF6ED)
private val SandSoft     = Color(0xFFF5E8D5)
private val CharcoalWarm = Color(0xFF1F1A14)
private val BrownMid     = Color(0xFF8C7A6B)
private val BrownLight   = Color(0xFFD4C4B0)
private val SwipeKeep    = Color(0xFF22C55E)
private val SwipeDelete  = Color(0xFFEF4444)
private val SwipeFav     = Color(0xFFE8527A)

// MODELO
data class Photo(
    val id: Long,
    val uri: Uri,
    val dateTaken: Long,
    val year: Int,
    val sizeBytes: Long,
    val displayName: String,
)

enum class Screen { SWIPE, DELETE_CONFIRM, DONE }

data class UiState(
    val loading: Boolean = true,
    val permissionDenied: Boolean = false,
    val photos: List<Photo> = emptyList(),     // todas las fotos del día
    val currentIndex: Int = 0,
    val pendingDelete: List<Photo> = emptyList(),
    val favorited: Int = 0,
    val screen: Screen = Screen.SWIPE,
    val deletedCount: Int = 0,
    val freedBytes: Long = 0L,
    val error: String? = null,
)

// VIEWMODEL
class MemoriasViewModel : ViewModel() {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun loadPhotos(contentResolver: ContentResolver) {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val photos = queryOnThisDayPhotos(contentResolver)
                _state.update { it.copy(loading = false, photos = photos, currentIndex = 0) }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    fun onKeep() = advancePhoto()

    fun onDelete() {
        val photo = currentPhoto() ?: return
        _state.update { it.copy(pendingDelete = it.pendingDelete + photo) }
        advancePhoto()
    }

    fun onFavorite() {
        _state.update { it.copy(favorited = it.favorited + 1) }
        advancePhoto()
    }

    fun showDeleteConfirm() {
        if (_state.value.pendingDelete.isEmpty()) return
        _state.update { it.copy(screen = Screen.DELETE_CONFIRM) }
    }

    fun backToSwipe() {
        _state.update { it.copy(screen = Screen.SWIPE) }
    }

    fun removeFromQueue(photo: Photo) {
        _state.update { it.copy(pendingDelete = it.pendingDelete - photo) }
    }

    fun onDeleteSuccess() {
        val deleted = _state.value.pendingDelete
        val freed = deleted.sumOf { it.sizeBytes }
        _state.update {
            it.copy(
                pendingDelete = emptyList(),
                screen = Screen.DONE,
                deletedCount = it.deletedCount + deleted.size,
                freedBytes = it.freedBytes + freed,
            )
        }
    }

    fun reset() {
        _state.update { UiState(loading = false, photos = it.photos) }
    }

    fun setPermissionDenied() {
        _state.update { it.copy(loading = false, permissionDenied = true) }
    }

    private fun advancePhoto() {
        _state.update { s ->
            val next = s.currentIndex + 1
            if (next >= s.photos.size) {
                // Terminó todas las fotos
                if (s.pendingDelete.isNotEmpty()) {
                    s.copy(screen = Screen.DELETE_CONFIRM)
                } else {
                    s.copy(screen = Screen.DONE)
                }
            } else {
                s.copy(currentIndex = next)
            }
        }
    }

    fun currentPhoto(): Photo? {
        val s = _state.value
        return s.photos.getOrNull(s.currentIndex)
    }

    // ── MediaStore query ──────────────────────────────────────────────────────
    private suspend fun queryOnThisDayPhotos(cr: ContentResolver): List<Photo> =
        withContext(Dispatchers.IO) {
            val today = LocalDate.now()
            val thisMonth = today.monthValue
            val thisDay   = today.dayOfMonth
            val thisYear  = today.year

            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.SIZE,
            )

            val results = mutableListOf<Photo>()

            cr.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.DATE_TAKEN} IS NOT NULL",
                null,
                "${MediaStore.Images.Media.DATE_TAKEN} DESC",
            )?.use { cursor ->
                val idCol   = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)

                while (cursor.moveToNext()) {
                    val dateTaken = cursor.getLong(dateCol)
                    val local = Instant.ofEpochMilli(dateTaken)
                        .atZone(ZoneId.systemDefault())
                        .toLocalDate()

                    // Solo fotos del mismo día y mes, en años anteriores
                    if (local.monthValue != thisMonth) continue
                    if (local.dayOfMonth != thisDay) continue
                    if (local.year >= thisYear) continue

                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                    )
                    results.add(
                        Photo(
                            id = id,
                            uri = uri,
                            dateTaken = dateTaken,
                            year = local.year,
                            sizeBytes = cursor.getLong(sizeCol),
                            displayName = cursor.getString(nameCol) ?: "foto",
                        )
                    )
                }
            }

            results
        }
}

// ACTIVITY
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Siena,
                    background = CreamWarm,
                    surface = CreamWarm,
                    onBackground = CharcoalWarm,
                    onSurface = CharcoalWarm,
                )
            ) {
                MemoriasApp()
            }
        }
    }
}

// ROOT COMPOSABLE — maneja permisos y navegación entre pantallas
@Composable
fun MemoriasApp(vm: MemoriasViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val cr = context.contentResolver

    // ── Permission launcher ───────────────────────────────────────────────────
    val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        Manifest.permission.READ_MEDIA_IMAGES
    else
        Manifest.permission.READ_EXTERNAL_STORAGE

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) vm.loadPhotos(cr) else vm.setPermissionDenied()
    }

    // ── Delete launcher — recibe el resultado del diálogo del sistema ─────────
    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            vm.onDeleteSuccess()
        }
        // Si cancela, las fotos siguen en la cola — puede intentarlo de nuevo
    }

    // ── Verificar permiso al arrancar ─────────────────────────────────────────
    LaunchedEffect(Unit) {
        val alreadyGranted = ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) vm.loadPhotos(cr) else permLauncher.launch(permission)
    }

    // ── Routing entre pantallas ───────────────────────────────────────────────
    when {
        state.permissionDenied -> PermissionDeniedScreen()

        state.loading -> LoadingScreen()

        state.screen == Screen.SWIPE -> SwipeScreen(
            state = state,
            onKeep    = vm::onKeep,
            onDelete  = vm::onDelete,
            onFavorite = vm::onFavorite,
            onReviewDelete = vm::showDeleteConfirm,
        )

        state.screen == Screen.DELETE_CONFIRM -> DeleteConfirmScreen(
            photos = state.pendingDelete,
            onRemove = vm::removeFromQueue,
            onCancel = vm::backToSwipe,
            onConfirm = {
                // Llamada real a createDeleteRequest — UN SOLO diálogo del sistema
                val uris = state.pendingDelete.map { it.uri }
                val pendingIntent = MediaStore.createDeleteRequest(cr, uris)
                deleteLauncher.launch(
                    IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                )
            },
        )

        state.screen == Screen.DONE -> DoneScreen(
            deleted = state.deletedCount,
            favorited = state.favorited,
            reviewed = state.photos.size,
            freedBytes = state.freedBytes,
            onRepeat = vm::reset,
        )
    }
}

// PANTALLA PRINCIPAL — SWIPE
@Composable
fun SwipeScreen(
    state: UiState,
    onKeep: () -> Unit,
    onDelete: () -> Unit,
    onFavorite: () -> Unit,
    onReviewDelete: () -> Unit,
) {
    val total   = state.photos.size
    val current = state.currentIndex + 1
    val photo   = state.photos.getOrNull(state.currentIndex)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CreamWarm)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // ── Header ────────────────────────────────────────────────────────
            SwipeHeader(
                current = current,
                total = total,
                pendingDeleteCount = state.pendingDelete.size,
                favoritedCount = state.favorited,
                onReviewDelete = onReviewDelete,
            )

            // ── Año de la foto ────────────────────────────────────────────────
            photo?.let {
                Text(
                    text = "Hace ${LocalDate.now().year - it.year} año${if (LocalDate.now().year - it.year != 1) "s" else ""} · ${it.year}",
                    color = BrownMid,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                )
            }

            // ── Tarjeta con swipe ─────────────────────────────────────────────
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (photo != null) {
                    // key() asegura que el estado de animación se resetea con cada foto nueva
                    key(state.currentIndex) {
                        SwipeablePhotoCard(
                            photo = photo,
                            onKeep = onKeep,
                            onDelete = onDelete,
                            onFavorite = onFavorite,
                        )
                    }
                } else {
                    EmptyDayCard()
                }
            }

            // ── Botones de acción alternativos (para quienes prefieren tocar) ──
            if (photo != null) {
                ActionButtons(
                    onKeep = onKeep,
                    onFavorite = onFavorite,
                    onDelete = onDelete,
                )
            }

            // ── Hint ──────────────────────────────────────────────────────────
            Text(
                text = "← conservar   ↑ favorita   borrar →",
                color = BrownLight,
                fontSize = 11.sp,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SwipeHeader(
    current: Int,
    total: Int,
    pendingDeleteCount: Int,
    favoritedCount: Int,
    onReviewDelete: () -> Unit,
) {
    Surface(
        tonalElevation = 2.dp,
        color = Color.White,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Logo / título
            Text(
                text = "Memorias",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                color = Siena,
            )

            Spacer(Modifier.weight(1f))

            // Counter de favoritas
            if (favoritedCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(end = 12.dp),
                ) {
                    Icon(Icons.Default.Favorite, contentDescription = null,
                        tint = SwipeFav, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("$favoritedCount", color = SwipeFav, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            // Botón de revisar borrado
            if (pendingDeleteCount > 0) {
                Badge(
                    containerColor = SwipeDelete,
                ) {
                    TextButton(
                        onClick = onReviewDelete,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null,
                            tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("$pendingDeleteCount", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(Modifier.width(10.dp))

            // Progreso
            Text(
                "$current / $total",
                color = BrownMid,
                fontSize = 12.sp,
            )
        }
    }
}

// TARJETA DESLIZABLE
@Composable
fun SwipeablePhotoCard(
    photo: Photo,
    onKeep: () -> Unit,
    onDelete: () -> Unit,
    onFavorite: () -> Unit,
) {
    // Offset en X e Y de la tarjeta mientras se arrastra
    val offsetX = remember { Animatable(0f) }
    val offsetY = remember { Animatable(0f) }

    // Umbral de píxeles para disparar la acción
    val threshold = 160f

    val scope = rememberCoroutineScope()

    // Color del overlay según dirección del arrastre
    val overlayColor = when {
        offsetX.value > 80f  -> SwipeDelete.copy(alpha = (offsetX.value / threshold).coerceIn(0f, 0.5f))
        offsetX.value < -80f -> SwipeKeep.copy(alpha = ((-offsetX.value) / threshold).coerceIn(0f, 0.5f))
        offsetY.value < -80f -> SwipeFav.copy(alpha = ((-offsetY.value) / threshold).coerceIn(0f, 0.5f))
        else                 -> Color.Transparent
    }

    val overlayIcon = when {
        offsetX.value > 80f  -> Icons.Default.Delete
        offsetX.value < -80f -> Icons.Default.Check
        offsetY.value < -80f -> Icons.Default.Favorite
        else                 -> null
    }

    fun triggerAction(action: () -> Unit) {
        scope.launch {
            action()
            // El key() del padre reseteará offsetX y offsetY automáticamente
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = offsetX.value
                translationY = offsetY.value
                rotationZ = (offsetX.value / 20f).coerceIn(-15f, 15f)
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = {
                        scope.launch {
                            when {
                                offsetX.value > threshold -> {
                                    // Animar la salida a la derecha antes de borrar
                                    offsetX.animateTo(1200f, spring(stiffness = 800f))
                                    triggerAction(onDelete)
                                }
                                offsetX.value < -threshold -> {
                                    offsetX.animateTo(-1200f, spring(stiffness = 800f))
                                    triggerAction(onKeep)
                                }
                                offsetY.value < -threshold -> {
                                    offsetY.animateTo(-1200f, spring(stiffness = 800f))
                                    triggerAction(onFavorite)
                                }
                                else -> {
                                    // No llegó al umbral — vuelve al centro
                                    launch { offsetX.animateTo(0f, spring(stiffness = 400f)) }
                                    launch { offsetY.animateTo(0f, spring(stiffness = 400f)) }
                                }
                            }
                        }
                    },
                    onDrag = { change, drag ->
                        change.consume()
                        scope.launch {
                            offsetX.snapTo(offsetX.value + drag.x)
                            offsetY.snapTo(offsetY.value + drag.y)
                        }
                    },
                )
            }
            .clip(RoundedCornerShape(20.dp)),
    ) {
        // Foto
        AsyncImage(
            model = photo.uri,
            contentDescription = photo.displayName,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        // Overlay de color al deslizar
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(overlayColor),
        )

        // Ícono central del overlay
        overlayIcon?.let { icon ->
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(72.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = when {
                            offsetX.value > 80f  -> SwipeDelete
                            offsetX.value < -80f -> SwipeKeep
                            else                 -> SwipeFav
                        },
                        modifier = Modifier
                            .padding(16.dp)
                            .fillMaxSize(),
                    )
                }
            }
        }

        // Badge del año en la esquina inferior izquierda
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp)
                .background(
                    Color.Black.copy(alpha = 0.6f),
                    RoundedCornerShape(8.dp),
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(
                text = "${photo.year}",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
        }
    }
}

// BOTONES DE ACCIÓN (alternativa a swipe)
@Composable
fun ActionButtons(
    onKeep: () -> Unit,
    onFavorite: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Conservar
        ActionButton(
            onClick = onKeep,
            icon = Icons.Default.Check,
            color = SwipeKeep,
            size = 56,
        )
        // Favorita
        ActionButton(
            onClick = onFavorite,
            icon = Icons.Default.Favorite,
            color = SwipeFav,
            size = 48,
        )
        // Eliminar
        ActionButton(
            onClick = onDelete,
            icon = Icons.Default.Delete,
            color = SwipeDelete,
            size = 56,
        )
    }
}

@Composable
fun ActionButton(
    onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    color: Color,
    size: Int,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = color.copy(alpha = 0.12f),
        modifier = Modifier.size(size.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size((size * 0.45).dp),
            )
        }
    }
}

// PANTALLA DE CONFIRMACIÓN DE BORRADO
@Composable
fun DeleteConfirmScreen(
    photos: List<Photo>,
    onRemove: (Photo) -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val totalMb = photos.sumOf { it.sizeBytes } / 1_048_576f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CreamWarm),
    ) {
        // Header
        Surface(color = Color.White, tonalElevation = 2.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onCancel) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Volver", tint = Siena)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "Confirmar eliminación",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                        color = CharcoalWarm,
                    )
                    Text(
                        "${photos.size} fotos · ${"%.1f".format(totalMb)} MB",
                        color = BrownMid,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        // Instrucción
        Text(
            text = "Toca una foto para quitarla de la selección",
            color = BrownMid,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
        )

        // Grid de fotos a borrar
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(photos, key = { it.id }) { photo ->
                Box(
                    modifier = Modifier
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(8.dp)),
                ) {
                    AsyncImage(
                        model = photo.uri,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    // Overlay rojo
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(SwipeDelete.copy(alpha = 0.25f)),
                    )
                    // Badge X (toca para quitar de la selección)
                    Surface(
                        onClick = { onRemove(photo) },
                        shape = CircleShape,
                        color = SwipeDelete,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(22.dp),
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Quitar",
                            tint = Color.White,
                            modifier = Modifier.padding(4.dp),
                        )
                    }
                    // Año
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(4.dp)
                            .background(
                                Color.Black.copy(alpha = 0.55f),
                                RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text("${photo.year}", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Botón de confirmar — llama a createDeleteRequest
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onConfirm,
            colors = ButtonDefaults.buttonColors(containerColor = SwipeDelete),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .height(52.dp),
            shape = RoundedCornerShape(14.dp),
            enabled = photos.isNotEmpty(),
        ) {
            Icon(Icons.Default.DeleteForever, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                "Eliminar ${photos.size} foto${if (photos.size != 1) "s" else ""}",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
        }
        Spacer(Modifier.height(20.dp))
    }
}

// PANTALLA DE SESIÓN COMPLETADA
@Composable
fun DoneScreen(
    deleted: Int,
    favorited: Int,
    reviewed: Int,
    freedBytes: Long,
    onRepeat: () -> Unit,
) {
    val freedMb = freedBytes / 1_048_576f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CreamWarm)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("🎉", fontSize = 56.sp)
        Spacer(Modifier.height(16.dp))
        Text(
            "¡Sesión completa!",
            fontWeight = FontWeight.Bold,
            fontSize = 24.sp,
            color = CharcoalWarm,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Revisaste $reviewed foto${if (reviewed != 1) "s" else ""} de hoy en años pasados.",
            color = BrownMid,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(28.dp))

        // Stats cards
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StatCard("Eliminadas", "$deleted", SwipeDelete, Modifier.weight(1f))
            StatCard("Favoritas", "$favorited", SwipeFav, Modifier.weight(1f))
        }

        if (freedBytes > 0) {
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = SwipeKeep.copy(alpha = 0.12f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Storage, contentDescription = null, tint = SwipeKeep)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("Espacio liberado", color = BrownMid, fontSize = 12.sp)
                        Text(
                            "${"%.1f".format(freedMb)} MB",
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            color = SwipeKeep,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(32.dp))
        Button(
            onClick = onRepeat,
            colors = ButtonDefaults.buttonColors(containerColor = Siena),
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            Icon(Icons.Default.Refresh, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Empezar de nuevo", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
    }
}

@Composable
fun StatCard(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = color.copy(alpha = 0.12f),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(value, fontWeight = FontWeight.Bold, fontSize = 28.sp, color = color)
            Text(label, color = BrownMid, fontSize = 12.sp)
        }
    }
}

// PANTALLAS DE ESTADO
@Composable
fun LoadingScreen() {
    Box(
        modifier = Modifier.fillMaxSize().background(CreamWarm),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Siena)
            Spacer(Modifier.height(16.dp))
            Text("Buscando tus recuerdos...", color = BrownMid)
        }
    }
}

@Composable
fun EmptyDayCard() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("📷", fontSize = 48.sp)
        Spacer(Modifier.height(16.dp))
        Text(
            "No hay fotos de\neste día en años anteriores",
            color = BrownMid,
            textAlign = TextAlign.Center,
            fontSize = 16.sp,
        )
    }
}

@Composable
fun PermissionDeniedScreen() {
    Box(
        modifier = Modifier.fillMaxSize().background(CreamWarm),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Default.PhotoLibrary,
                contentDescription = null,
                tint = BrownLight,
                modifier = Modifier.size(64.dp),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                "Necesitamos acceso a tu galería",
                fontWeight = FontWeight.Bold,
                color = CharcoalWarm,
                textAlign = TextAlign.Center,
                fontSize = 18.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Ve a Ajustes → Aplicaciones → Memorias → Permisos → Imágenes y actívalo.",
                color = BrownMid,
                textAlign = TextAlign.Center,
            )
        }
    }
}
