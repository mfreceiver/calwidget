package cn.vectory.calwidget.ui.contacts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.calwidget.ui.theme.CalSectionCard

/**
 * 联系人精简新建/编辑页（无损外科编辑 vCard 3.0；隔离联系人只读保护并拒绝保存）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactEditorScreen(
    contactId: String?,
    onSaved: () -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: ContactEditorViewModel = hiltViewModel()
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    val exit = cn.vectory.calwidget.ui.editor.editorExit(viewModel.isDirty(ui), ui.isSaving, onCancelled)
    LaunchedEffect(contactId) {
        viewModel.load(contactId)
    }

    LaunchedEffect(ui.saved) {
        if (ui.saved) onSaved()
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(if (ui.isNew) "新建联系人" else "编辑联系人") },
                navigationIcon = {
                    IconButton(onClick = exit) {
                        Icon(Icons.Outlined.Close, contentDescription = "取消")
                    }
                },
                actions = {
                    TextButton(
                        onClick = viewModel::save,
                        enabled = ui.canSave,
                    ) {
                        if (ui.isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("保存")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        if (!ui.loaded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        val draft = ui.draft
        val readOnly = draft.isQuarantined || draft.isAddressBookReadonly

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (draft.isQuarantined) {
                EditorNoticeBanner(
                    title = "只读隔离",
                    message = describeQuarantineReason(draft.quarantineReason),
                    isError = false,
                )
            } else if (draft.isAddressBookReadonly) {
                EditorNoticeBanner(
                    title = "通讯录只读",
                    message = "当前所属通讯录为只读状态，无法保存修改。",
                    isError = false,
                )
            }

            ui.errorMessage?.let { error ->
                EditorNoticeBanner(
                    title = "无法保存",
                    message = error,
                    isError = true,
                )
            }

            // 所属通讯录（新建时可选）
            if (draft.isNew && ui.writableAddressBooks.isNotEmpty()) {
                AddressBookDropdown(
                    selectedName = ui.selectedAddressBookName,
                    options = ui.writableAddressBooks.map { it.id to it.displayName },
                    onSelect = viewModel::selectAddressBook,
                )
            }

            // 姓名
            CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "姓名",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedTextField(
                        value = draft.displayName,
                        onValueChange = viewModel::updateDisplayName,
                        label = { Text("显示姓名 (FN)") },
                        singleLine = true,
                        enabled = !readOnly,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = draft.familyName,
                            onValueChange = viewModel::updateFamilyName,
                            label = { Text("姓") },
                            singleLine = true,
                            enabled = !readOnly,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = draft.givenName,
                            onValueChange = viewModel::updateGivenName,
                            label = { Text("名") },
                            singleLine = true,
                            enabled = !readOnly,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // 电话列表
            CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "电话",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        if (!readOnly) {
                            TextButton(onClick = viewModel::addPhone) {
                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("添加电话")
                            }
                        }
                    }
                    draft.phones.forEach { row ->
                        MultiValueEditorRow(
                            value = row.value,
                            valueLabel = "电话号码",
                            selectedType = row.type,
                            typeOptions = PhoneTypeOption.entries.map { it.code to it.label },
                            keyboardType = KeyboardType.Phone,
                            enabled = !readOnly,
                            onValueChange = { viewModel.updatePhone(row.id, value = it) },
                            onTypeChange = { viewModel.updatePhone(row.id, type = it) },
                            onRemove = { viewModel.removePhone(row.id) },
                        )
                    }
                }
            }

            // 邮箱列表
            CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "邮箱",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        if (!readOnly) {
                            TextButton(onClick = viewModel::addEmail) {
                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("添加邮箱")
                            }
                        }
                    }
                    draft.emails.forEach { row ->
                        MultiValueEditorRow(
                            value = row.value,
                            valueLabel = "电子邮箱",
                            selectedType = row.type,
                            typeOptions = EmailTypeOption.entries.map { it.code to it.label },
                            keyboardType = KeyboardType.Email,
                            enabled = !readOnly,
                            onValueChange = { viewModel.updateEmail(row.id, value = it) },
                            onTypeChange = { viewModel.updateEmail(row.id, type = it) },
                            onRemove = { viewModel.removeEmail(row.id) },
                        )
                    }
                }
            }

            // 公司、职位、生日、备注
            CalSectionCard(contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "更多信息",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedTextField(
                        value = draft.org,
                        onValueChange = viewModel::updateOrg,
                        label = { Text("公司") },
                        singleLine = true,
                        enabled = !readOnly,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.title,
                        onValueChange = viewModel::updateTitle,
                        label = { Text("职位") },
                        singleLine = true,
                        enabled = !readOnly,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.bday,
                        onValueChange = viewModel::updateBday,
                        label = { Text("生日") },
                        placeholder = { Text("YYYY-MM-DD") },
                        singleLine = true,
                        enabled = !readOnly,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.note,
                        onValueChange = viewModel::updateNote,
                        label = { Text("备注") },
                        minLines = 2,
                        maxLines = 5,
                        enabled = !readOnly,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddressBookDropdown(
    selectedName: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    CalSectionCard(contentPadding = PaddingValues(16.dp)) {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            OutlinedTextField(
                value = selectedName,
                onValueChange = {},
                readOnly = true,
                label = { Text("所属通讯录") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                options.forEach { (id, name) ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        onClick = {
                            onSelect(id)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MultiValueEditorRow(
    value: String,
    valueLabel: String,
    selectedType: String,
    typeOptions: List<Pair<String, String>>,
    keyboardType: KeyboardType,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onTypeChange: (String) -> Unit,
    onRemove: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = typeOptions.firstOrNull { it.first.equals(selectedType, ignoreCase = true) }?.second
        ?: selectedType

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { if (enabled) expanded = it },
            modifier = Modifier.width(104.dp),
        ) {
            OutlinedTextField(
                value = selectedLabel,
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                enabled = enabled,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                typeOptions.forEach { (code, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            onTypeChange(code)
                            expanded = false
                        },
                    )
                }
            }
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(valueLabel) },
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier.weight(1f),
        )
        if (enabled) {
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun EditorNoticeBanner(
    title: String,
    message: String,
    isError: Boolean,
) {
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                )
            }
        }
    }
}
