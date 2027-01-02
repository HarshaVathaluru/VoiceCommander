package com.voicecommander.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.Locale

data class ContactMatch(
    val name: String,
    val number: String,
)

sealed class ContactLookupResult {
    data class Single(val match: ContactMatch) : ContactLookupResult()
    data class Multiple(val matches: List<ContactMatch>) : ContactLookupResult()
    data class Missing(val message: String) : ContactLookupResult()
    data class PermissionNeeded(val message: String) : ContactLookupResult()
}

/**
 * Dynamically searches Android Contacts and initiates phone calls via official Telecom/Intent APIs.
 * Zero hardcoded contacts or phone numbers.
 */
class ContactFinder(private val context: Context) {

    fun hasReadContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasCallPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

    fun findContact(query: String): ContactLookupResult {
        val rawQuery = query.trim()
        if (rawQuery.isEmpty()) {
            return ContactLookupResult.Missing("Whom would you like to call?")
        }

        // If the user provided a direct phone number, use it directly
        val digitsOnly = rawQuery.replace(Regex("[^0-9+]"), "")
        if (digitsOnly.count { it.isDigit() } >= 7) {
            return ContactLookupResult.Single(ContactMatch(name = rawQuery, number = digitsOnly))
        }

        if (!hasReadContactsPermission()) {
            return ContactLookupResult.PermissionNeeded(
                "Grant Contacts permission inside Voice Commander to find and call \"$rawQuery\".",
            )
        }

        val normQuery = normalize(rawQuery)
        val queryTokens = normQuery.split(" ").filter { it.isNotEmpty() }
        val matchesByKey = LinkedHashMap<String, Pair<ContactMatch, Double>>()

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null,
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.trim().orEmpty()
                    val number = cursor.getString(numIdx)?.trim().orEmpty()
                    if (name.isEmpty() || number.isEmpty()) continue

                    val normName = normalize(name)
                    val score = when {
                        normName == normQuery -> 1.0
                        normName.startsWith(normQuery) -> 0.88
                        normName.contains(normQuery) -> 0.78
                        queryTokens.isNotEmpty() -> {
                            val nameTokens = normName.split(" ").filter { it.isNotEmpty() }
                            val hits = queryTokens.count { qt ->
                                nameTokens.any { nt -> nt == qt || (qt.length >= 3 && nt.startsWith(qt)) }
                            }
                            if (hits > 0) (hits.toDouble() / queryTokens.size.toDouble()) * 0.75 else 0.0
                        }
                        else -> 0.0
                    }

                    if (score >= 0.68) {
                        val cleanNum = number.replace(Regex("[\\s\\-()]"), "")
                        val key = "$normName|$cleanNum"
                        val existing = matchesByKey[key]
                        if (existing == null || score > existing.second) {
                            matchesByKey[key] = ContactMatch(name, cleanNum) to score
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            return ContactLookupResult.PermissionNeeded("Contacts permission was denied by Android.")
        } catch (e: Exception) {
            return ContactLookupResult.Missing("Could not search contacts: ${e.localizedMessage ?: "unknown error"}")
        }

        if (matchesByKey.isEmpty()) {
            return ContactLookupResult.Missing("No contact matched \"$rawQuery\".")
        }

        val sorted = matchesByKey.values.sortedByDescending { it.second }
        val topScore = sorted.first().second
        val closeMatches = sorted
            .filter { it.second >= topScore - 0.12 }
            .map { it.first }
            .distinctBy { it.number }

        return if (closeMatches.size == 1) {
            ContactLookupResult.Single(closeMatches.first())
        } else {
            ContactLookupResult.Multiple(closeMatches.take(5))
        }
    }

    fun placeCall(match: ContactMatch): Pair<ExecutionStatus, String> {
        if (!hasCallPhonePermission()) {
            return ExecutionStatus.PERMISSION_REQUIRED to
                "Grant Phone Call permission inside Voice Commander to dial ${match.name}."
        }
        return try {
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(match.number)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ExecutionStatus.IN_PROGRESS to "Dialing ${match.name}."
        } catch (_: SecurityException) {
            ExecutionStatus.PERMISSION_REQUIRED to "Android denied placing the call. Grant Phone permission."
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not call ${match.name}: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    private fun normalize(input: String): String =
        input.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
