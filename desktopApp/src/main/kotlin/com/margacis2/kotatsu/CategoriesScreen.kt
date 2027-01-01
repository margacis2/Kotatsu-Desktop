package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun CategoriesScreen(
    userStore: UserDataStore,
    favoritesList: List<SavedManga>,
    onDataChanged: () -> Unit,
    onOpenLibrary: () -> Unit
) {
    var categories by remember { mutableStateOf(userStore.getCategories()) }
    var newCategoryName by remember { mutableStateOf("") }
    var renamingCategory by remember { mutableStateOf<FavoriteCategory?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingCategory by remember { mutableStateOf<FavoriteCategory?>(null) }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Categories", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "Organize your manga library into custom collections",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(onClick = onOpenLibrary, shape = RoundedCornerShape(8.dp)) {
                Text("Open Library")
            }
        }

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = newCategoryName,
                onValueChange = { newCategoryName = it },
                placeholder = { Text("New category name (e.g. Reading, Plan to Read, Favorites)...") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                enabled = newCategoryName.isNotBlank(),
                onClick = {
                    userStore.createCategory(newCategoryName)
                    newCategoryName = ""
                    categories = userStore.getCategories()
                    onDataChanged()
                },
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Create")
            }
        }

        Spacer(Modifier.height(16.dp))

        if (categories.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No categories yet. Create your first category above to organize your library.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(categories, key = { _, c -> c.id }) { index, cat ->
                    val count = favoritesList.count { cat.id in it.categoryIds }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Rounded.Label, null, tint = MaterialTheme.colorScheme.primary)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(cat.name, fontWeight = FontWeight.SemiBold)
                                Text("$count manga", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(
                                enabled = index > 0,
                                onClick = {
                                    val ids = categories.map { it.id }.toMutableList()
                                    val tmp = ids[index - 1]
                                    ids[index - 1] = ids[index]
                                    ids[index] = tmp
                                    userStore.reorderCategories(ids)
                                    categories = userStore.getCategories()
                                }
                            ) { Icon(Icons.Rounded.ArrowUpward, "Move up") }
                            IconButton(
                                enabled = index < categories.lastIndex,
                                onClick = {
                                    val ids = categories.map { it.id }.toMutableList()
                                    val tmp = ids[index + 1]
                                    ids[index + 1] = ids[index]
                                    ids[index] = tmp
                                    userStore.reorderCategories(ids)
                                    categories = userStore.getCategories()
                                }
                            ) { Icon(Icons.Rounded.ArrowDownward, "Move down") }
                            IconButton(onClick = {
                                renamingCategory = cat
                                renameText = cat.name
                            }) { Icon(Icons.Rounded.Edit, "Rename") }
                            IconButton(onClick = { deletingCategory = cat }) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }

    renamingCategory?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingCategory = null },
            title = { Text("Rename Category") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Category Name") }
                )
            },
            confirmButton = {
                Button(
                    enabled = renameText.isNotBlank(),
                    onClick = {
                        userStore.renameCategory(target.id, renameText)
                        categories = userStore.getCategories()
                        onDataChanged()
                        renamingCategory = null
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamingCategory = null }) { Text("Cancel") }
            }
        )
    }

    deletingCategory?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingCategory = null },
            title = { Text("Delete Category") },
            text = { Text("Delete \"${target.name}\"? Manga in this category will remain in your library as uncategorized.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        userStore.deleteCategory(target.id)
                        categories = userStore.getCategories()
                        onDataChanged()
                        deletingCategory = null
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deletingCategory = null }) { Text("Cancel") }
            }
        )
    }
}
