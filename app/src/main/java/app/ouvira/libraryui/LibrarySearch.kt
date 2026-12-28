package app.ouvira.libraryui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ouvira.Action
import app.ouvira.I
import app.ouvira.Label
import app.ouvira.ink
import app.ouvira.lilac
import app.ouvira.manrope
import app.ouvira.muted
import kotlinx.coroutines.delay

internal suspend fun awaitLibrarySearch(query: String, librarySize: Int): String {
    // Let rapid typing settle before scanning a large catalog. Clearing stays immediate.
    if (librarySize >= 1_000 && query.isNotBlank()) delay(150)
    return query
}

@Composable
internal fun LibrarySearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onBack: () -> Unit
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Action(I.ArrowBack, "Voltar", click = onBack)
        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f).focusRequester(focus)
                        .semantics { contentDescription = "Buscar na biblioteca" }
                        .padding(start = 14.dp, end = if (query.isEmpty()) 14.dp else 0.dp, top = 10.dp, bottom = 10.dp),
                    textStyle = LocalTextStyle.current.copy(fontFamily = manrope, fontSize = 16.sp, color = ink),
                    singleLine = true,
                    cursorBrush = SolidColor(lilac),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        onSubmit()
                        keyboard?.hide()
                    }),
                    decorationBox = { field ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Label("Buscar na biblioteca", 16, muted)
                            field()
                        }
                    }
                )
                if (query.isNotEmpty()) Action(I.Close, "Limpar busca", muted, 21) { onQueryChange("") }
            }
        }
    }
    LaunchedEffect(focus) { focus.requestFocus() }
}
