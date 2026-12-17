package eu.kanade.presentation.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.ank.AMR
import tachiyomi.presentation.core.i18n.stringResource

data class AnimeSeasonAssignment(
    val anime: Manga,
    val order: Int,
)

@Composable
fun GroupAnimeAsSeasonsDialog(
    animes: List<Manga>,
    onDismissRequest: () -> Unit,
    onConfirm: (String, List<AnimeSeasonAssignment>) -> Unit,
) {
    var seriesTitle by remember(animes) { mutableStateOf("") }
    val orders = remember(animes) {
        mutableStateListOf(*animes.indices.map { (it + 1).toString() }.toTypedArray())
    }
    val parsedOrders = orders.map(String::toIntOrNull)
    val hasValidOrder = parsedOrders.all { it != null && it > 0 } &&
        parsedOrders.filterNotNull().distinct().size == parsedOrders.size

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(AMR.strings.group_anime_as_seasons)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(AMR.strings.group_anime_as_seasons_description))
                OutlinedTextField(
                    value = seriesTitle,
                    onValueChange = { seriesTitle = it },
                    label = { Text(stringResource(AMR.strings.series_title)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                animes.forEachIndexed { index, anime ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = anime.title,
                            modifier = Modifier.weight(1f).padding(top = 16.dp),
                        )
                        OutlinedTextField(
                            value = orders[index],
                            onValueChange = { orders[index] = it.filter(Char::isDigit).take(3) },
                            label = { Text(stringResource(AMR.strings.season_order)) },
                            modifier = Modifier.weight(0.45f),
                            singleLine = true,
                        )
                    }
                }
                if (parsedOrders.filterNotNull().distinct().size != parsedOrders.size) {
                    Text(stringResource(AMR.strings.season_order_must_be_unique))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val assignments = animes.mapIndexed { index, anime ->
                        AnimeSeasonAssignment(anime, orders[index].toInt())
                    }.sortedBy(AnimeSeasonAssignment::order)
                    onConfirm(seriesTitle.trim(), assignments)
                },
                enabled = seriesTitle.isNotBlank() && hasValidOrder,
            ) {
                Text(stringResource(AMR.strings.group_seasons_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(tachiyomi.i18n.MR.strings.action_cancel))
            }
        },
    )
}
