package app.androidagent.routes

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import app.androidagent.a11y.AgentAccessibilityService
import app.androidagent.store.ActionStatus
import app.androidagent.store.Store
import app.androidagent.tools.PhoneTools
import app.androidagent.tools.Tool
import app.androidagent.tools.ToolResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * Deep links straight to a screen inside popular apps, so the agent skips tapping through menus.
 * Each one falls back to the web version when the app isn't installed.
 */
object AppLinks {
    private class Link(val about: String, val pkg: String?, val url: (String) -> String, val web: ((String) -> String)? = null)

    private fun enc(q: String) = Uri.encode(q.trim())

    private val LINKS = linkedMapOf(
        "spotify_search" to Link("Search Spotify for a song, artist, album or playlist", "com.spotify.music",
            { "spotify:search:${enc(it)}" }, { "https://open.spotify.com/search/${enc(it)}" }),
        "youtube_search" to Link("Search YouTube videos", "com.google.android.youtube",
            { "https://www.youtube.com/results?search_query=${enc(it)}" }),
        "youtube_music_search" to Link("Search YouTube Music", "com.google.android.apps.youtube.music",
            { "https://music.youtube.com/search?q=${enc(it)}" }),
        "instagram_profile" to Link("Open an Instagram profile by username", "com.instagram.android",
            { "https://www.instagram.com/${enc(it.removePrefix("@"))}/" }),
        "telegram_chat" to Link("Open a Telegram chat by username", "org.telegram.messenger",
            { "tg://resolve?domain=${enc(it.removePrefix("@"))}" }, { "https://t.me/${enc(it.removePrefix("@"))}" }),
        "x_search" to Link("Search X (Twitter)", "com.twitter.android", { "https://x.com/search?q=${enc(it)}" }),
        "play_store_search" to Link("Search the Play Store for apps", "com.android.vending",
            { "market://search?q=${enc(it)}" }, { "https://play.google.com/store/search?q=${enc(it)}&c=apps" }),
        "amazon_search" to Link("Search Amazon India", "in.amazon.mShop.android.shopping", { "https://www.amazon.in/s?k=${enc(it)}" }),
        "flipkart_search" to Link("Search Flipkart", "com.flipkart.android", { "https://www.flipkart.com/search?q=${enc(it)}" }),
        "maps_search" to Link("Search Google Maps for places, e.g. 'coffee near me'", "com.google.android.apps.maps",
            { "geo:0,0?q=${enc(it)}" }, { "https://www.google.com/maps/search/${enc(it)}" }),
        "camera_photo" to Link("Open the camera to take a photo (no query)", null, { "" }),
        "camera_video" to Link("Open the camera to record a video (no query)", null, { "" }),
    )

    fun tool(context: Context): Tool = Tool(
        "app_action",
        "Jump straight to a screen in a popular app. Faster and more reliable than opening the app and tapping. Targets: " +
            LINKS.entries.joinToString("; ") { "${it.key} (${it.value.about})" } + ".",
        JSONObject().put("type", "object")
            .put("properties", JSONObject()
                .put("target", JSONObject().put("type", "string").put("enum", JSONArray(LINKS.keys.toList())))
                .put("query", JSONObject().put("type", "string").put("description", "Search text or username. Empty for camera.")))
            .put("required", JSONArray(listOf("target", "query")))
            .put("additionalProperties", false),
    ) { a -> open(context, a.getString("target"), a.optString("query")) }

    fun open(context: Context, target: String, query: String): ToolResult {
        val intent = when (target) {
            "camera_photo" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            "camera_video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
            else -> {
                val link = LINKS[target] ?: return ToolResult(ActionStatus.FAILED, "Unknown target $target.")
                if (query.isBlank()) return ToolResult(ActionStatus.FAILED, "$target needs a query.")
                val installed = link.pkg != null && context.packageManager.getLaunchIntentForPackage(link.pkg) != null
                when {
                    installed -> Intent(Intent.ACTION_VIEW, Uri.parse(link.url(query))).setPackage(link.pkg)
                    link.web != null -> Intent(Intent.ACTION_VIEW, Uri.parse(link.web.invoke(query)))
                    else -> Intent(Intent.ACTION_VIEW, Uri.parse(link.url(query)))
                }
            }
        }
        if (!app.androidagent.tools.BackgroundTools.awaitScreen(context)) {
            return ToolResult(ActionStatus.FAILED, app.androidagent.tools.BackgroundTools.LOCKED)
        }
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val s = AgentAccessibilityService.instance
                ?: return ToolResult(ActionStatus.DISPATCHED, "Opened $target.")
            s.awaitSettle()
            val pkg = LINKS[target]?.pkg
            val status = if (pkg != null && s.foregroundPackage == pkg) ActionStatus.VERIFIED else ActionStatus.DISPATCHED
            ToolResult(status, "Opened $target.\n\n${s.readScreen()}")
        } catch (_: ActivityNotFoundException) {
            ToolResult(ActionStatus.FAILED, "No app on this phone can open $target.")
        }
    }
}

/** The run_route tool. Saved routes are listed in the agent's instructions. */
object RouteTools {
    fun tool(context: Context, store: Store): Tool = Tool(
        "run_route",
        "Replay a saved route (listed under 'Saved routes') with new values. Much faster than screen control. " +
            "If it stops partway, continue from the returned screen with screen control.",
        JSONObject().put("type", "object")
            .put("properties", JSONObject()
                .put("route_id", JSONObject().put("type", "integer"))
                .put("values", JSONObject().put("type", "object").put("description", "Value for each of the route's values, by name")
                    .put("additionalProperties", JSONObject().put("type", "string"))))
            .put("required", JSONArray(listOf("route_id", "values")))
            .put("additionalProperties", false),
    ) { a ->
        if (AgentAccessibilityService.instance == null) ToolResult(ActionStatus.FAILED, PhoneTools.NO_A11Y)
        else RouteRunner(context, store).run(a.getLong("route_id"), a.optJSONObject("values") ?: JSONObject())
    }
}
