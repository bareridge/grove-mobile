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
