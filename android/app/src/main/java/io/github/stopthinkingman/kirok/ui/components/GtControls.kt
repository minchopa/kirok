package io.github.stopthinkingman.kirok.ui.components

import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtMotion
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace

enum class ButtonVariant { Primary, Secondary, Ghost, Destructive }
enum class ButtonSize(val height: Dp) { Sm(36.dp), Md(44.dp), Lg(52.dp) }

/** The button grows with a long label, a narrow pane or a large font instead of cutting the text. */
@Composable
fun GtButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: ButtonVariant = ButtonVariant.Primary,
    size: ButtonSize = ButtonSize.Md,
    @DrawableRes leadingIcon: Int? = null,
    loading: Boolean = false,
    enabled: Boolean = true,
) {
    val c = Gt.colors
    val (bg, fg) = when (variant) {
        ButtonVariant.Primary -> c.accent to c.onAccent
        ButtonVariant.Secondary -> c.bgMuted to c.textPrimary
        ButtonVariant.Ghost -> Color.Transparent to c.textAccent
        ButtonVariant.Destructive -> c.error to c.onError
    }
    val active = enabled && !loading
    Row(
        modifier
            .heightIn(min = size.height)
            .clip(GtShapes.element)
            .background(if (enabled) bg else if (variant == ButtonVariant.Ghost) Color.Transparent else c.bgMuted)
            .clickable(enabled = active, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (variant == ButtonVariant.Ghost) GtSpace.sm else GtSpace.lg, vertical = GtSpace.s6),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GtSpace.sm, Alignment.CenterHorizontally),
    ) {
        val tint = if (enabled) fg else c.textDisabled
        if (loading) CircularProgressIndicator(Modifier.size(18.dp), color = tint, strokeWidth = 2.dp)
        else leadingIcon?.let { GtIcon(it, null, tint = tint, size = 20.dp) }
        Text(text, style = Gt.type.label, color = tint, textAlign = TextAlign.Center)
    }
}

/** 40dp visual, 48dp touch target. [contentDescription] is mandatory for accessibility. */
@Composable
fun GtIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Gt.colors.textPrimary,
    enabled: Boolean = true,
    filled: Boolean = false,
    iconSize: Dp = 24.dp,
) {
    val c = Gt.colors
    Box(
        modifier.size(GtSpace.touch).clip(GtShapes.full)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(40.dp).clip(GtShapes.full).background(if (filled) c.bgMuted else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            GtIcon(icon, null, tint = if (enabled) tint else c.textDisabled, size = iconSize)
        }
    }
}

/** Pill segmented control: muted track, selected piece = surface + low shadow sliding in 300 ms. */
@Composable
fun GtSegmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val c = Gt.colors
    // One size for all pieces: smaller only when a label would be cut off at this width and font scale.
    val style = Gt.type.label.copy(fontSize = Gt.type.supporting.fontSize)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val sizes = remember(options, style, density) { options.map { measurer.measure(it, style, maxLines = 1, softWrap = false).size } }
    val height = maxOf(40.dp, with(density) { (sizes.maxOfOrNull { it.height } ?: 0).toDp() } + 10.dp)
    BoxWithConstraints(modifier.fillMaxWidth().height(height).clip(GtShapes.full).background(c.bgMuted).padding(3.dp)) {
        val segW = maxWidth / options.size.coerceAtLeast(1)
        val x by animateDpAsState(segW * selected, GtMotion.medium(), label = "segment")
        val widest = sizes.maxOfOrNull { it.width } ?: 0
        val room = with(density) { (segW - 6.dp).toPx() }
        val fitted = if (widest <= room || room <= 0) style else style.copy(fontSize = style.fontSize * (room / widest))
        Box(
            Modifier.offset(x = x).width(segW).fillMaxHeight()
                .shadow(2.dp, GtShapes.full).clip(GtShapes.full).background(c.bgSurface),
        )
        Row(Modifier.fillMaxWidth().fillMaxHeight()) {
            options.forEachIndexed { i, label ->
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(GtShapes.full)
                        .clickable(role = Role.Tab) { onSelect(i) }
                        .semantics { this.selected = i == selected },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label, style = fitted,
                        color = if (i == selected) c.textPrimary else c.textSecondary, maxLines = 1, textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** 32dp pill chip: muted / selected accentMuted. */
@Composable
fun GtChip(
    text: String,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    @DrawableRes leadingIcon: Int? = null,
    @DrawableRes trailingIcon: Int? = null,
    onTrailingClick: (() -> Unit)? = null,
) {
    val c = Gt.colors
    val fg = if (selected) c.textAccent else c.textSecondary
    Row(
        modifier.heightIn(min = 32.dp).clip(GtShapes.full)
            .background(if (selected) c.accentMuted else c.bgMuted)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics { this.selected = selected }
            .padding(start = if (leadingIcon != null) 10.dp else 14.dp, end = if (trailingIcon != null) 6.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        leadingIcon?.let { GtIcon(it, null, tint = fg, size = 18.dp) }
        Text(text, style = Gt.type.supporting.copy(fontWeight = io.github.stopthinkingman.kirok.ui.theme.GtType.W500), color = fg, maxLines = 1)
        trailingIcon?.let {
            Box(Modifier.size(22.dp).clip(GtShapes.full).then(if (onTrailingClick != null) Modifier.clickable(onClick = onTrailingClick) else Modifier), contentAlignment = Alignment.Center) {
                GtIcon(it, null, tint = fg, size = 16.dp)
            }
        }
    }
}

/** 48dp fully-rounded muted search field without border, with a clear button. */
@Composable
fun GtSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
) {
    val c = Gt.colors
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clip(GtShapes.full).background(c.bgMuted).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GtIcon(GtIcons.search, null, tint = c.textSecondary, size = 22.dp)
        Spacer(Modifier.width(GtSpace.sm))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(placeholder, style = Gt.type.body, color = c.textDisabled, maxLines = 1)
            BasicTextField(
                value, onValueChange, singleLine = true,
                textStyle = Gt.type.body.copy(color = c.textPrimary),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder }.then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier),
            )
        }
        if (value.isNotEmpty()) GtIconButton(GtIcons.close, "검색어 지우기", { onValueChange("") }, tint = c.textSecondary, iconSize = 20.dp)
    }
}

/** 52dp field, 10dp radius, 1dp control border, 2dp accent on focus, label fixed on top. */
@Composable
fun GtTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    supporting: String? = null,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
    focusRequester: FocusRequester? = null,
) {
    val c = Gt.colors
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.foundation.layout.Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        label?.let { Text(it, style = Gt.type.supporting.copy(fontWeight = io.github.stopthinkingman.kirok.ui.theme.GtType.W500), color = c.textSecondary) }
        val borderColor = when { isError -> c.error; focused -> c.accent; else -> c.borderControl }
        Box(
            Modifier.fillMaxWidth().then(if (singleLine) Modifier.heightIn(min = GtSpace.controlLg) else Modifier)
                .clip(GtShapes.element).background(c.bgCard)
                .border(if (focused || isError) 2.dp else 1.dp, borderColor, GtShapes.element)
                .padding(horizontal = 14.dp, vertical = if (singleLine) 0.dp else 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty() && placeholder != null) Text(placeholder, style = Gt.type.body, color = c.textDisabled)
            BasicTextField(
                value, onValueChange, singleLine = singleLine, minLines = if (singleLine) 1 else minLines,
                textStyle = Gt.type.body.copy(color = c.textPrimary),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
                visualTransformation = visualTransformation,
                modifier = Modifier.fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
                    .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier),
            )
        }
        supporting?.let { Text(it, style = Gt.type.caption, color = if (isError) c.error else c.textSecondary) }
    }
}

/** The title of the row around a switch: a screen reader stops at the switch by itself and must say what it is for. */
val LocalRowTitle = compositionLocalOf<String?> { null }

/** Names a check box after the row it stands in. */
@Composable
fun Modifier.namedByRow(): Modifier = LocalRowTitle.current?.let { name -> semantics { contentDescription = name } } ?: this

@Composable
fun GtSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, enabled: Boolean = true) {
    val c = Gt.colors
    val on = io.github.stopthinkingman.kirok.ui.theme.LocalSwitchOnColor.current ?: c.accent
    Switch(
        checked, onCheckedChange, if (onCheckedChange != null) Modifier.namedByRow() else Modifier, enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = c.onAccent, checkedTrackColor = on, checkedBorderColor = on,
            uncheckedThumbColor = c.bgSurface, uncheckedTrackColor = c.borderEmphasized, uncheckedBorderColor = c.borderEmphasized,
        ),
    )
}

@Composable
fun GtRadioCard(title: String, badge: String, cost: String, speakers: String, features: String, description: String, selected: Boolean, choose: () -> Unit) {
    val border = if (selected) Modifier.border(2.dp, Gt.colors.accent, GtShapes.container) else Modifier
    GtCard(Modifier.fillMaxWidth().then(border).selectable(selected, role = Role.RadioButton, onClick = choose), selected) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            RadioButton(selected, onClick = null)
            Text(title, Modifier.weight(1f), style = Gt.type.label)
        }
        GtBadge(badge, if (selected) Tone.INFO else Tone.NEUTRAL)
        val parts = listOf(cost, speakers, features)
        Row(Modifier.fillMaxWidth().padding(vertical = GtSpace.sm), horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            listOf(GtIcons.speed, GtIcons.groups, GtIcons.notes).forEachIndexed { i, icon ->
                androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                    GtIcon(icon, null, tint = Gt.colors.accent, size = 16.dp)
                    Text(parts[i], style = Gt.type.supporting)
                }
            }
        }
        Text(description, style = Gt.type.supporting, color = Gt.colors.textSecondary)
    }
}
