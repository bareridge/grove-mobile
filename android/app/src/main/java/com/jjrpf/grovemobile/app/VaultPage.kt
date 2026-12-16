package com.jjrpf.grovemobile.app

// What the Vault page (Settings → Vault) shows and offers for one bridge. Plain Kotlin so the JVM tests can
// check each state; VaultScreens.kt only draws it. The bridge decides what is valid: this only chooses which
// of its answers to draw, and never keeps a value.

/** Which of the page's states a bridge is in. */
enum class VaultPageState {
    /** The bridge answered nothing for `vault.status`: it has no vault turned on, so there is nothing to draw but that. */
    NoVault,
    /** This phone can't hold the vault key (no strong biometrics, or an older Android). */
    Unsupported,
    NotInstalled,
    NotSetUp,
    /** Set up, but this phone doesn't hold the key: restore it from the backup. */
    NoKey,
    Ready,
}

fun vaultPageState(ui: VaultUi): VaultPageState = when {
    !ui.available -> VaultPageState.NoVault
    !ui.supported -> VaultPageState.Unsupported
    !ui.installed -> VaultPageState.NotInstalled
    !ui.setup -> VaultPageState.NotSetUp
    !ui.hasKey -> VaultPageState.NoKey
    else -> VaultPageState.Ready
}

/** What a ready page offers. Add and delete work with any bridge that has the vault; only viewing needs `reveal`. */
data class VaultOffers(val list: Boolean, val add: Boolean, val edit: Boolean, val delete: Boolean, val view: Boolean, val note: String?)

const val VAULT_VIEW_NEEDS_NEWER = "Viewing a value needs a newer bridge. You can still add, replace and delete."

fun vaultOffers(ui: VaultUi): VaultOffers {
    if (vaultPageState(ui) != VaultPageState.Ready) return VaultOffers(false, false, false, false, false, null)
    return VaultOffers(list = true, add = true, edit = true, delete = true, view = ui.reveal, note = if (ui.reveal) null else VAULT_VIEW_NEEDS_NEWER)
}

/** Why [name] can't be added, in words for a person, or null when it can. A name that is already there is fine: adding it replaces its value. */
fun vaultNameProblem(name: String): String? = when {
    name.isEmpty() -> "Type a name."
    !validVaultName(name) -> "A name is an environment variable's: letters, digits and _, not starting with a digit, at most 64."
    else -> null
}

/** Whether adding [name] would replace a value already there. */
fun vaultReplaces(name: String, names: List<String>?): Boolean = names?.contains(name) == true

/** How long a copied value stays on the clipboard. */
const val VAULT_CLIP_SECONDS = 60

/** A value shown masked, as dots (never its length). */
const val VAULT_MASK = "••••••••••••"

/**
 * What the detail page holds for one name: the [value] last read or saved (null until read, and always null on a bridge that can't
 * reveal) and the [draft] in the field. Kept apart so a reply that arrives while the person types never overwrites what they typed,
 * and what was saved is what was sent, not whatever the field holds when the answer comes back.
 */
data class VaultEdit(val value: String? = null, val draft: String = "") {
    /** A value was read. It fills an empty or untouched field; a draft changed meanwhile is kept. */
    fun revealed(v: String) = if (draft.isEmpty() || draft == value) VaultEdit(v, v) else copy(value = v)

    fun typed(d: String) = copy(draft = d)

    /** [sent] was saved. With [view] it is now the known value; either way a field still holding it is done with, one changed since is kept. */
    fun saved(sent: String, view: Boolean) = VaultEdit(if (view) sent else null, if (draft == sent && !view) "" else draft)

    val canSave get() = draft.isNotEmpty() && draft != value
}

/** What to do about a copied value when its time is up, given the clipboard's label ([label], null when this app can't read it now). */
enum class ClipWipe { Clear, Retry, Drop }

fun clipWipe(label: String?, ours: String): ClipWipe = when (label) {
    ours -> ClipWipe.Clear
    // Android hides the clipboard from an app that isn't in front: try again later rather than leave the value there.
    null -> ClipWipe.Retry
    // Something else was copied since: not ours to touch.
    else -> ClipWipe.Drop
}

/** How often an unreadable clipboard is looked at again, and for how long in all. */
const val VAULT_CLIP_RETRY_SECONDS = 5
const val VAULT_CLIP_GIVE_UP_SECONDS = 600
