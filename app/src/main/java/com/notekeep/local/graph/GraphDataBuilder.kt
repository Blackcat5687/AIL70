package com.notekeep.local.graph

import com.notekeep.local.data.Label
import com.notekeep.local.data.Note
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the JSON payload sent to the HTML/JS graph (window.NotesLinkGraph.loadData) from real
 * app data. This is the single source of truth for turning notes into graph nodes/edges — the
 * HTML/JS side only renders and simulates what it's given here, per the "Kotlin owns data,
 * JavaScript owns rendering" split.
 *
 * Node id = the note's real database id (as a string), never its title — titles can change or
 * collide, but the id is stable, matching the requirement that node identity must not depend on
 * a mutable display name.
 *
 * A note's #tags and its assigned Labels (categories/groups) each also get their own synthetic
 * hub node (id `tag_<name>` / `label_<id>`), with an edge from every note that carries that tag
 * or label to that hub node — this is what makes notes sharing a tag or category visually
 * cluster together in the graph, matching the old native graph's TAG/LABEL node types. Tags are
 * still also listed in each note's own `tags[]` field so the HTML's `tag:`/`path:` filter and
 * group-color query language keeps working exactly as designed.
 */
object GraphDataBuilder {

    /**
     * @param positions previously-saved node positions (note id -> x/y), forwarded as-is so the
     * JS side can restore them for notes it already knows and only randomize brand-new ones.
     */
    fun buildPayload(
        notes: List<Note>,
        labels: List<Label>,
        noteLabelPairs: List<Pair<Long, Long>>,
        positions: Map<String, Pair<Float, Float>> = emptyMap()
    ): String {
        val labelById = labels.associateBy { it.id }
        val labelIdsByNote = noteLabelPairs.groupBy({ it.first }, { it.second })

        // index real notes by resolvable title so [[wiki-links]] can find their target, exactly
        // like the previous native GraphModel resolved links (case-insensitive, trimmed).
        val noteIdByTitle = HashMap<String, Long>()
        for (note in notes) {
            val key = note.title.trim().lowercase()
            if (key.isNotEmpty()) noteIdByTitle[key] = note.id
        }

        val nodesJson = JSONArray()
        val edgesJson = JSONArray()
        val seenEdgeKeys = HashSet<String>()
        val ghostIds = HashMap<String, String>() // lowercase title -> synthetic ghost id
        // tag hub id -> display name, only for tags actually used by at least one note
        val tagHubNames = LinkedHashMap<String, String>()

        fun addEdgeOnce(sourceId: String, targetId: String) {
            val key = if (sourceId < targetId) "$sourceId|$targetId" else "$targetId|$sourceId"
            if (!seenEdgeKeys.add(key)) return
            edgesJson.put(
                JSONObject().apply {
                    put("source", sourceId)
                    put("target", targetId)
                    // Undirected in this app's data model today (wiki-links, tags, and labels
                    // are all symmetric relations) - "none" tells the HTML not to draw an arrow,
                    // matching spec section 5's rule to only show direction when the underlying
                    // relationship actually has one.
                    put("direction", "none")
                }
            )
        }

        for (note in notes) {
            val tags = note.extractTags().map { it.removePrefix("#") }.filter { it.isNotBlank() }
            val noteLabelIds = labelIdsByNote[note.id].orEmpty()
            val noteLabelNames = noteLabelIds.mapNotNull { labelById[it]?.name }
            val allTags = JSONArray().apply {
                tags.forEach { put(it) }
                noteLabelNames.forEach { put(it) }
            }

            nodesJson.put(
                JSONObject().apply {
                    put("id", note.id.toString())
                    put("title", note.title.ifBlank { note.content.take(18).ifBlank { "بدون عنوان" } })
                    put("tags", allTags)
                    // All of a note's label names joined (not just the first) so a path: rule's
                    // substring match still finds any one of several categories a note belongs
                    // to - a note in both "فلسفة" and "كتب" needs path:كتب to actually match.
                    put("path", noteLabelNames.joinToString("، "))
                    put("file", "")
                    put("properties", JSONObject())
                    put("noteId", note.id)
                    put("isGhost", false)
                    put("nodeKind", "note")
                }
            )

            // Connect this note to a hub node per tag, creating the tag id lazily the first time
            // it's seen so hub nodes only exist for tags actually in use.
            for (tagName in tags) {
                val hubId = "tag_" + tagName.trim().lowercase()
                tagHubNames.putIfAbsent(hubId, tagName)
                addEdgeOnce(note.id.toString(), hubId)
            }
            // Connect this note to a hub node per assigned label/category.
            for (labelId in noteLabelIds) {
                val label = labelById[labelId] ?: continue
                addEdgeOnce(note.id.toString(), "label_$labelId")
            }
        }

        // Emit one hub node per tag actually used by at least one note.
        for ((hubId, tagName) in tagHubNames) {
            nodesJson.put(
                JSONObject().apply {
                    put("id", hubId)
                    put("title", "#$tagName")
                    put("tags", JSONArray())
                    put("path", "")
                    put("file", "")
                    put("properties", JSONObject())
                    put("noteId", JSONObject.NULL)
                    put("isGhost", true) // not a real note - tapping it must not try to open one
                    put("nodeKind", "tag")
                }
            )
        }

        // Emit one hub node per label that has at least one note assigned to it.
        val usedLabelIds = noteLabelPairs.map { it.second }.toHashSet()
        for (label in labels) {
            if (label.id !in usedLabelIds) continue
            nodesJson.put(
                JSONObject().apply {
                    put("id", "label_${label.id}")
                    put("title", label.name)
                    put("tags", JSONArray())
                    put("path", "")
                    put("file", "")
                    put("properties", JSONObject())
                    put("noteId", JSONObject.NULL)
                    put("isGhost", true) // not a real note - tapping it must not try to open one
                    put("nodeKind", "label")
                }
            )
        }

        for (note in notes) {
            val thisId = note.id.toString()
            for (linkTitle in note.extractWikiLinks()) {
                val key = linkTitle.trim().lowercase()
                val targetId = noteIdByTitle[key]
                if (targetId != null) {
                    if (targetId == note.id) continue // ignore self-links
                    addEdgeOnce(thisId, targetId.toString())
                } else {
                    // Unresolved [[wiki-link]] becomes a ghost node, same as the previous native
                    // renderer did, so links pointing at not-yet-created notes stay visible.
                    val ghostId = ghostIds.getOrPut(key) { "ghost_$key" }
                    addEdgeOnce(thisId, ghostId)
                }
            }
        }

        for ((key, ghostId) in ghostIds) {
            nodesJson.put(
                JSONObject().apply {
                    put("id", ghostId)
                    put("title", key)
                    put("tags", JSONArray())
                    put("path", "")
                    put("file", "")
                    put("properties", JSONObject())
                    put("noteId", JSONObject.NULL)
                    put("isGhost", true)
                    put("nodeKind", "ghost")
                }
            )
        }

        val positionsJson = JSONObject()
        for ((id, xy) in positions) {
            positionsJson.put(id, JSONObject().apply { put("x", xy.first); put("y", xy.second) })
        }

        val root = JSONObject()
        root.put("nodes", nodesJson)
        root.put("edges", edgesJson)
        root.put("positions", positionsJson)
        return root.toString()
    }
}
