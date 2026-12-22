package com.mountaincrab.crabdo.agent

import com.google.firebase.functions.FirebaseFunctionsException
import com.mountaincrab.crabdo.data.local.entity.VoiceMessage
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.SocketTimeoutException

// The first paragraph of a stored error is also its spoken and model-facing text.
internal val VoiceMessage.summaryText: String
    get() = if (role == "error") text.substringBefore("\n\n") else text

internal val VoiceMessage.errorDetails: String
    get() = if (role == "error") text.substringAfter("\n\n", "") else ""

internal fun Exception.agentFailure(saved: Boolean, undo: Boolean): String {
    if (this is CancellationException) return if (saved) "Stopped. A change was saved locally."
        else "Stopped without saving a change."
    val failure = this as? FirebaseFunctionsException
    val gemini = (failure?.details as? Map<*, *>)?.takeIf { it["source"] == "Gemini" }
    val summary = when {
        undo -> "Couldn’t undo. Check that the reminder is unchanged and still in the future."
        gemini != null -> message ?: "The Gemini request failed."
        this is SocketTimeoutException -> "The connection to Crabban timed out."
        this is IOException -> "Couldn’t connect to Crabban."
        else -> when (failure?.code) {
            FirebaseFunctionsException.Code.PERMISSION_DENIED -> "This account doesn’t have access to the agent."
            FirebaseFunctionsException.Code.UNAUTHENTICATED -> "Sign in to use the agent."
            FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED -> "Crabban’s request limit was reached."
            FirebaseFunctionsException.Code.DEADLINE_EXCEEDED -> "The agent timed out."
            FirebaseFunctionsException.Code.UNAVAILABLE -> "The agent service is unavailable."
            else -> "I couldn’t complete that request."
        }
    }
    val outcome = when {
        saved -> " A change was saved locally. Check it before retrying."
        undo -> ""
        else -> " No change was saved."
    }
    val details = buildList {
        if (gemini != null) {
            val status = listOfNotNull(gemini["httpStatus"]?.let { "HTTP $it" }, gemini["status"])
            if (status.isNotEmpty()) add("Gemini · " + status.joinToString(" · "))
            gemini["reason"]?.let { add("Reason: $it") }
            gemini["retryDelay"]?.let { add("Retry after: $it") }
            gemini["model"]?.let { add("Model: $it") }
        } else if (failure != null) {
            add("Firebase · agentStep · ${failure.code.name}")
        } else {
            // Exceptions may contain private input. Keep only the types of the errors.
            add("Android · ${this@agentFailure.javaClass.simpleName}")
            cause?.let { add("Cause: ${it.javaClass.simpleName}") }
        }
    }
    return summary + outcome + "\n\n" + details.joinToString("\n")
}
