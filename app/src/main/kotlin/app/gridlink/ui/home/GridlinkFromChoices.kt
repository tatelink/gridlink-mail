package app.gridlink.ui.home

import app.gridlink.core.data.account.StoredAccount
import app.gridlink.core.data.account.StoredIdentity
import app.gridlink.ui.gridlink.GridlinkFromAccount
import app.gridlink.ui.gridlink.GridlinkFromIdentity

/**
 * The composer's From choices, built from the account store: every signed-in account with the
 * addresses it can send as, the active account FIRST because that order is the composer's default.
 *
 * [signedIn] is the drawer's own test (credentials present), for the drawer's reason: an imported
 * account with no credentials cannot send, and offering it would only produce a refusal at the tap.
 * The identities are [StoredAccount.resolvedIdentities], the same merged manual and server list the
 * Settings identity editor shows, so the picker offers exactly what the user set up there. A blank
 * identity signature falls back to the account-level one, matching what the composer always seeded.
 */
internal fun gridlinkFromChoices(
    accounts: List<StoredAccount>,
    activeId: String?,
    signedIn: (String) -> Boolean,
): List<GridlinkFromAccount> =
    accounts
        .filter { signedIn(it.id) }
        .sortedBy { if (it.id == activeId) 0 else 1 }
        .mapNotNull { account ->
            val fallback = StoredIdentity(
                id = "account",
                name = account.accountName,
                email = account.username,
                signature = account.signature,
            ).withSplitSignature()
            val identities = account.resolvedIdentities()
                .filter { it.email.isNotBlank() }
                .map { raw ->
                    val identity = raw.withSplitSignature()
                    val hasOwn = identity.signature.isNotBlank() || identity.signatureHtml.isNotBlank()
                    GridlinkFromIdentity(
                        name = identity.name,
                        email = identity.email,
                        signature = if (hasOwn) identity.signature else fallback.signature,
                        signatureHtml = if (hasOwn) identity.signatureHtml else fallback.signatureHtml,
                    )
                }
            if (identities.isEmpty()) return@mapNotNull null
            val defaultEmail = account.defaultIdentity()?.email ?: identities.first().email
            val defaultSigHtml = identities
                .firstOrNull { it.email.equals(defaultEmail, ignoreCase = true) }
                ?.signatureHtml
                ?: identities.first().signatureHtml
            GridlinkFromAccount(
                accountId = account.id,
                label = account.label(),
                identities = identities,
                defaultEmail = defaultEmail,
                signatureHtml = defaultSigHtml,
            )
        }
