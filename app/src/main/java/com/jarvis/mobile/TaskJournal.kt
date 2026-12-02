package com.jarvis.mobile

import android.app.Application
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Bounded local audit trail. Interrupted effects are recorded, never automatically replayed. */
object TaskJournal {
    private fun preferences(context: Context) = context.getSharedPreferences("jarvis_task_history", Context.MODE_PRIVATE)
    private fun read(context: Context): List<JSONObject> = runCatching {
        val array = JSONArray(preferences(context).getString("tasks", "[]"))
        (0 until array.length()).map { array.getJSONObject(it) }
    }.getOrDefault(emptyList())
    private fun write(context: Context, records: List<JSONObject>) {
        // Commit before execution/after each action so process death does not
        // silently erase the last known state. Only the latest 20 tasks are kept.
        preferences(context).edit().putString("tasks", JSONArray(records.takeLast(20)).toString()).commit()
    }

    @Synchronized fun recoverInterrupted(context: Context): Boolean {
        val records = read(context)
        var interrupted = false
        records.filter { it.optString("state") == "running" }.forEach {
            it.put("state", "interrupted")
            interrupted = true
        }
        if (interrupted) write(context, records)
        return interrupted
    }

    @Synchronized fun start(context: Context, id: String, command: String) {
        write(context, read(context) + JSONObject().put("id", id).put("command", command.take(1000))
            .put("state", "running").put("startedAt", System.currentTimeMillis()).put("completedSteps", 0))
    }

    @Synchronized fun step(context: Context, id: String, step: String, result: ActionResult) {
        val records = read(context)
        records.firstOrNull { it.optString("id") == id }?.let {
            it.put("lastStep", step.take(300)).put("lastResult", result.message.take(300))
            if (result.ok) it.put("completedSteps", it.optInt("completedSteps") + 1)
        }
        write(context, records)
    }

    @Synchronized fun finish(context: Context, usage: TaskUsage, state: String) {
        val records = read(context)
        records.firstOrNull { it.optString("id") == usage.id }?.let {
            it.put("state", state).put("finishedAt", System.currentTimeMillis())
                .put("modelCalls", usage.modelCalls).put("tokens", usage.totalTokens).put("visionCalls", usage.visionCalls)
        }
        write(context, records)
    }
}

class JarvisApplication : Application() {
    companion object {
        var instance: JarvisApplication? = null
            private set
    }
    override fun onCreate() {
        super.onCreate()
        instance = this
        if (TaskJournal.recoverInterrupted(this)) {
            ExecutionStatus.planFinished("A previous task was interrupted. Check completed actions before retrying.")
        }
    }
}
