package com.margacis2.kotatsu.android.feature.categories

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.FavoriteCategoryEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoriesScreen(
    db: KotatsuAndroidDatabase,
    onBack: () -> Unit
) {
    val categories by db.categories.collectAsState()
    val mangaList by db.mangaList.collectAsState()

    var showCreateDialog by remember { mutableStateOf(false) }
    var editingCategory by remember { mutableStateOf<FavoriteCategoryEntity?>(null) }
    var textFieldValue by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Categories (${categories.size})") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                },
                actions = {
                    IconButton(onClick = {
                        textFieldValue = ""
                        showCreateDialog = true
                    }) {
                        Icon(AppIcons.Add, "New Category")
                    }
                }
            )
        }
    ) { padding ->
        if (categories.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding).padding(16.dp), contentAlignment = Alignment.Center) {
                StatePlaceholderCard(
                    title = "No Categories",
                    subtitle = "Organize library manga into custom shelves like Action, Ongoing, or To Read.",
                    actionLabel = "Create Category",
                    onAction = {
                        textFieldValue = ""
                        showCreateDialog = true
                    }
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(categories, key = { _, c -> c.id }) { index, cat ->
                    val count = mangaList.count { cat.id in it.categories }
                    EditorialCard {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(cat.name, style = MaterialTheme.typography.titleMedium)
                                Text("$count titles", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    enabled = index > 0,
                                    onClick = {
                                        val mutable = categories.map { it.id }.toMutableList()
                                        val tmp = mutable[index - 1]
                                        mutable[index - 1] = mutable[index]
                                        mutable[index] = tmp
                                        db.reorderCategories(mutable)
                                    }
                                ) { Text("Up") }
                                TextButton(onClick = {
                                    textFieldValue = cat.name
                                    editingCategory = cat
                                }) { Text("Rename") }
                                IconButton(onClick = { db.deleteCategory(cat.id) }) {
                                    Icon(AppIcons.Delete, "Delete Category")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog || editingCategory != null) {
        val isEdit = editingCategory != null
        AlertDialog(
            onDismissRequest = {
                showCreateDialog = false
                editingCategory = null
            },
            title = { Text(if (isEdit) "Rename Category" else "Create Category") },
            text = {
                OutlinedTextField(
                    value = textFieldValue,
                    onValueChange = { textFieldValue = it },
                    placeholder = { Text("Category name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = textFieldValue.isNotBlank(),
                    onClick = {
                        val editing = editingCategory
                        if (editing != null) {
                            db.renameCategory(editing.id, textFieldValue)
                        } else {
                            db.createCategory(textFieldValue)
                        }
                        showCreateDialog = false
                        editingCategory = null
                    }
                ) { Text(if (isEdit) "Save" else "Create") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showCreateDialog = false
                    editingCategory = null
                }) { Text("Cancel") }
            }
        )
    }
}
