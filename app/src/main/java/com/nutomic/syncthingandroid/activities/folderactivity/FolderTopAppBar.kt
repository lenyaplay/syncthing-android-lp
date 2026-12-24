package com.nutomic.syncthingandroid.activities.folderactivity

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.nutomic.syncthingandroid.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderTopAppBar(
    isCreateMode: Boolean,
    isSaving: Boolean,
    onBackClick: () -> Unit,
    onSaveClick: () -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TopAppBar(
        modifier = modifier,
        title = {
            Text(
                text = stringResource(
                    if (isCreateMode) R.string.create_folder else R.string.edit_folder,
                ),
            )
        },
        navigationIcon = {
            IconButton(
                onClick = onBackClick,
                enabled = !isSaving,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back),
                )
            }
        },
        actions = {
            IconButton(
                onClick = onSaveClick,
                enabled = !isSaving,
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = stringResource(
                        if (isCreateMode) R.string.create else R.string.save_title,
                    ),
                )
            }
            if (!isCreateMode) {
                IconButton(
                    onClick = onDeleteClick,
                    enabled = !isSaving,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.delete_folder),
                    )
                }
            }
        },
    )
}
