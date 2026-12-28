package dev.dualwield.emu

/**
 * One card or tile of the Settings screen. To add one, for example for a new system, add a single entry to
 * MainActivity.categories(). [icon] is a name known to [IconDrawable], [color] tints the glass, [note] is one short line.
 */
class SettingsCategory(val id: String, val title: String, val icon: String, val color: Int, val note: String, val items: List<SettingsItem>)

/**
 * One row of a category. [value] is read again each time the screen comes back, so an action only has to do its work;
 * the panel stays open behind menus and dialogs. [on] makes it a switch. Without [action] the row only informs.
 */
class SettingsItem(
    val id: String, val label: String, val icon: String, val note: String? = null, val value: () -> String? = { null },
    val on: (() -> Boolean)? = null, val action: (() -> Unit)? = null,
) {
    companion object {
        /** Flips in place. [state] may say why the switch has no effect. */
        fun toggle(id: String, label: String, icon: String, note: String?, get: () -> Boolean, set: (Boolean) -> Unit, state: () -> String? = { null }) =
            SettingsItem(id, label, icon, note, state, get) { set(!get()) }
    }
}
