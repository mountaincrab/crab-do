package com.mountaincrab.crabdo.agent

import com.google.firebase.functions.FirebaseFunctions
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime

class CallableModel(private val functions: FirebaseFunctions) : AgentModel {
    override suspend fun ask(context: Conversation, input: String, steps: List<Step>, compact: Boolean): Reply {
        val data = JSONObject().put("now", ZonedDateTime.now().withNano(0).toString())
            .put("summary", context.summary).put("taskTools", true)
            .put("history", JSONArray(context.orderedHistory().map { row ->
                val message = JSONObject().put("role", row.role).put("text", row.text)
                row.tool?.let { tool ->
                    message.put("call", JSONObject().put("name", tool.request.name)
                        .put("id", tool.request.callId).put("args", JSONObject(tool.request.arguments)))
                    message.put("result", JSONObject(tool.result))
                }
                message
            }))
            .put("request", input).put("compact", compact).put("voiceSession", context.voiceSession)
            .put("steps", JSONArray(steps.map { step ->
                JSONObject().put("content", JSONObject(step.content))
                    .put("results", JSONArray(step.results.map { JSONObject(it) }))
            }))
        val raw = functions.getHttpsCallable("agentStep").call(data.toString()).await().getData() as String
        val response = JSONObject(raw)
        val calls = response.optJSONArray("calls") ?: return Reply(text = response.getString("text").take(4000))
        return Reply(content = response.getJSONObject("content").toString(), calls = List(calls.length()) { i ->
            val call = calls.getJSONObject(i)
            Request(call.getString("name"), call.optJSONObject("args")?.toString() ?: "{}",
                call.optString("id", "${steps.size}-$i"))
        })
    }
}
