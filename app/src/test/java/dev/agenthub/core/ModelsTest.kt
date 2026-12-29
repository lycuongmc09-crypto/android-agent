package dev.agenthub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {

    // Hand-built tree (bounds are irrelevant except the root):
    //   root (com.example:id/root, FrameLayout, not clickable)
    //   |- signIn  clickable Button "Sign in" / desc "Sign in button"
    //   |  `- label "Sign in" TextView (not clickable, clickable ancestor)
    //   |- subtitle "Sign in now" (not clickable, no clickable ancestor)
    //   |- settings clickable ImageButton "" / desc "Open settings"
    //   `- title "Welcome back" (not clickable)
    private val label = UiNode(
        bounds = RectI(10, 10, 200, 60), text = "Sign in",
        className = "android.widget.TextView"
    )
    private val signIn = UiNode(
        bounds = RectI(10, 10, 400, 60), text = "Sign in", contentDesc = "Sign in button",
        resourceId = "com.example:id/sign_in", className = "android.widget.Button",
        clickable = true, children = listOf(label)
    )
    private val subtitle = UiNode(
        bounds = RectI(10, 70, 400, 120), text = "Sign in now",
        resourceId = "com.example:id/subtitle", className = "android.widget.TextView"
    )
    private val settings = UiNode(
        bounds = RectI(900, 10, 1000, 110), contentDesc = "Open settings",
        resourceId = "com.example:id/settings", className = "android.widget.ImageButton",
        clickable = true
    )
    private val title = UiNode(
        bounds = RectI(10, 130, 400, 190), text = "Welcome back",
        resourceId = "com.example:id/title", className = "android.widget.TextView"
    )
    private val root = UiNode(
        bounds = RectI(0, 0, 1000, 2000), resourceId = "com.example:id/root",
        className = "android.widget.FrameLayout",
        children = listOf(signIn, subtitle, settings, title)
    )

    // -- RectI -----------------------------------------------------------------

    @Test
    fun rectCenterWidthHeight() {
        val r = RectI(0, 0, 101, 51) // odd span: center truncates toward zero
        assertEquals(101, r.width())
        assertEquals(51, r.height())
        assertEquals(50, r.centerX())
        assertEquals(25, r.centerY())
        assertEquals(RectI(10, 20, 30, 60).let { it.centerX() to it.centerY() }, 20 to 40)
        assertFalse(r.isEmpty())
        assertTrue(RectI(5, 5, 5, 9).isEmpty())
        assertTrue(RectI(0, 0, 0, 0).isEmpty())
    }

    @Test
    fun rectToJsonHasCxCy() {
        assertEquals(
            """{"left":0,"top":0,"right":101,"bottom":51,"width":101,"height":51,"cx":50,"cy":25}""",
            RectI(0, 0, 101, 51).toJson()
        )
    }

    // -- matchesQuery: text ------------------------------------------------------

    @Test
    fun textDefaultIsCaseInsensitiveEqualityNotSubstring() {
        val found = findInTree(root, FindQuery(text = "sign in"))
        assertEquals(listOf(signIn, label), found)
    }

    @Test
    fun textExactIsCaseSensitive() {
        assertEquals(listOf(signIn, label), findInTree(root, FindQuery(text = "Sign in", exact = true)))
        assertTrue(findInTree(root, FindQuery(text = "sign in", exact = true)).isEmpty())
        // Exact match never matches the longer "Sign in now".
        assertTrue(findInTree(root, FindQuery(text = "Sign", exact = true)).isEmpty())
    }

    @Test
    fun textContainsIsCaseInsensitiveSubstring() {
        val found = findInTree(root, FindQuery(textContains = "sign in"))
        assertEquals(listOf(signIn, label, subtitle), found)
    }

    @Test
    fun contentDescExactAndContains() {
        assertEquals(listOf(signIn), findInTree(root, FindQuery(contentDesc = "sign in button")))
        assertEquals(listOf(settings), findInTree(root, FindQuery(contentDescContains = "SETTINGS")))
        assertTrue(findInTree(root, FindQuery(contentDesc = "Settings", exact = true)).isEmpty())
    }

    // -- matchesQuery: id / class -------------------------------------------------

    @Test
    fun resourceIdExactVsContains() {
        assertEquals(listOf(settings), findInTree(root, FindQuery(resourceId = "com.example:id/settings")))
        // Exact id does not substring-match.
        assertTrue(findInTree(root, FindQuery(resourceId = "settings")).isEmpty())
        assertEquals(listOf(settings), findInTree(root, FindQuery(resourceIdContains = "settings")))
        // resourceIdContains is case-sensitive (ids are case-stable strings).
        assertEquals(
            listOf(root, signIn, subtitle, settings, title).map { it.resourceId },
            findInTree(root, FindQuery(resourceIdContains = "com.example:id/")).map { it.resourceId }
        )
        assertTrue(findInTree(root, FindQuery(resourceIdContains = "COM.EXAMPLE:ID/")).isEmpty())
    }

    @Test
    fun classNameContains() {
        assertEquals(listOf(signIn, settings), findInTree(root, FindQuery(classNameContains = "Button")))
        assertEquals(listOf(label, subtitle, title), findInTree(root, FindQuery(classNameContains = "TextView")))
    }

    @Test
    fun criteriaAreConjunctive() {
        assertEquals(
            listOf(signIn),
            findInTree(root, FindQuery(textContains = "sign", classNameContains = "Button"))
        )
        assertTrue(
            findInTree(root, FindQuery(text = "Sign in", resourceId = "com.example:id/title")).isEmpty()
        )
    }

    // -- matchesQuery: clickableOnly / ancestors -----------------------------------

    @Test
    fun clickableOnlyAcceptsNodeOrClickableAncestor() {
        val found = findInTree(root, FindQuery(textContains = "sign in", clickableOnly = true))
        // subtitle excluded: neither it nor any ancestor is clickable.
        // label included: its parent (signIn) is clickable.
        assertEquals(listOf(signIn, label), found)
        assertTrue(matchesQuery(label, FindQuery(text = "Sign in", clickableOnly = true), ancestorsClickable = true))
        assertFalse(matchesQuery(label, FindQuery(text = "Sign in", clickableOnly = true), ancestorsClickable = false))
        assertTrue(matchesQuery(signIn, FindQuery(clickableOnly = true)))
    }

    @Test
    fun emptyQueryMatchesEveryNode() {
        assertEquals(6, findInTree(root, FindQuery()).size)
    }

    // -- findInTree: order + caps ----------------------------------------------------

    @Test
    fun findIsPreOrderAndRespectsMaxResults() {
        // signIn (parent) precedes label (child) in the pre-order walk.
        assertEquals(listOf(signIn, label), findInTree(root, FindQuery(textContains = "sign in", maxResults = 2)))
        assertEquals(1, findInTree(root, FindQuery(textContains = "sign in", maxResults = 1)).size)
        // maxResults below 1 is coerced up to 1, not to "unlimited".
        assertEquals(1, findInTree(root, FindQuery(maxResults = 0)).size)
    }

    @Test
    fun findCapsAtMaxFindResults() {
        val many = UiNode(
            bounds = RectI(0, 0, 10, 10),
            children = (1..250).map { UiNode(bounds = RectI(0, 0, 1, 1), text = "hit $it") }
        )
        val found = findInTree(many, FindQuery(textContains = "hit", maxResults = 10_000))
        assertEquals(Limits.MAX_FIND_RESULTS, found.size)
    }

    @Test
    fun flattenTreeIsPreOrderIncludingRoot() {
        assertEquals(
            listOf(root, signIn, label, subtitle, settings, title),
            flattenTree(root)
        )
    }

    // -- Limits -----------------------------------------------------------------------

    @Test
    fun limitsCapsAreTheFrozenValues() {
        assertEquals(8712, Limits.PORT_DEFAULT)
        assertEquals(256 * 1024, Limits.MAX_BODY_BYTES)
        assertEquals(50, Limits.MAX_BATCH_ACTIONS)
        assertEquals(60_000L, Limits.MAX_SHELL_TIMEOUT_MS)
        assertEquals(32_000, Limits.MAX_OUTPUT_CHARS)
        assertEquals(200, Limits.MAX_FIND_RESULTS)
        assertEquals(8 * 1024 * 1024, Limits.MAX_SCREENSHOT_BYTES)
    }

    // -- Serialization -------------------------------------------------------------------- 

    @Test
    fun uiNodeToJsonEscapesAndNestsChildren() {
        val n = UiNode(
            bounds = RectI(0, 0, 10, 20), text = "a\"b", contentDesc = "d",
            resourceId = "id/1", className = "Btn", packageName = "com.example",
            clickable = true,
            children = listOf(UiNode(bounds = RectI(1, 2, 3, 4), text = "kid"))
        )
        val j = n.toJson()
        assertTrue(j.contains(""""text":"a\"b""""))
        assertTrue(j.contains(""""id":"id/1""""))
        assertTrue(j.contains(""""cls":"Btn""""))
        assertTrue(j.contains(""""clickable":true"""))
        assertTrue(j.contains(""""cx":5,"cy":10"""))
        assertTrue(j.contains(""""children":[{"bounds":"""))
        assertTrue(j.contains(""""text":"kid""""))
        // Leaf nodes omit the children key entirely.
        assertFalse(label.toJson().contains("children"))
    }

    @Test
    fun windowAndResultToJson() {
        val w = WindowInfo(
            packageName = "com.example", className = "MainActivity", title = "Home",
            bounds = RectI(0, 0, 100, 200), nodes = listOf(title)
        )
        val wj = w.toJson()
        assertTrue(wj.startsWith("""{"package":"com.example","class":"MainActivity","title":"Home","bounds":"""))
        assertTrue(wj.contains(""""nodes":[{"bounds":"""))

        assertEquals(
            """{"ok":true,"action":"tap","message":"","durationMs":0}""",
            ActionResult(ok = true, action = "tap").toJson()
        )
        val withData = ActionResult(ok = false, action = "shell", message = "boom", data = mapOf("exit" to "1"), durationMs = 5)
        assertTrue(withData.toJson().contains(""""data":{"exit":"1"}"""))
        assertTrue(withData.toJson().contains(""""durationMs":5"""))
    }

    @Test
    fun shellResultOkIffZeroExitAndNotTimedOut() {
        assertTrue(ShellResult("o", "", 0).ok)
        assertFalse(ShellResult("o", "", 1).ok)
        assertFalse(ShellResult("o", "", 0, timedOut = true).ok)
        assertEquals("local", ShellResult("", "", 0).via)
    }

    @Test
    fun findReturnsNodeWhoseBoundsCenterIsTheTapPoint() {
        // The first find() hit's bounds center is exactly where a
        // click_text dispatcher would tap: signIn (10,10,400,60) -> (205,35).
        val hit = findInTree(root, FindQuery(text = "Sign in", clickableOnly = true)).first()
        assertEquals(signIn, hit)
        assertEquals(205, hit.bounds.centerX())
        assertEquals(35, hit.bounds.centerY())
        assertEquals(205 to 35, hit.bounds.centerX() to hit.bounds.centerY())
    }

    @Test
    fun remoteActionEnumCoversContract() {
        // Guards against accidental renames of the frozen enum values.
        assertEquals(
            listOf(
                "TAP", "LONG_PRESS", "DOUBLE_TAP", "SWIPE", "TYPE_TEXT", "KEY",
                "CLICK_TEXT", "CLICK_DESC", "CLICK_ID", "FIND", "DUMP", "LAUNCH", "PACKAGE",
                "SHELL", "SCREENSHOT_PATH", "SCREENSHOT", "WAIT", "BATCH_OPEN", "BATCH_CLOSE",
                "GLOBAL", "SET_TEXT", "SCROLL_NODE", "SCROLL_TO_TEXT", "WAIT_UNTIL",
                "PINCH", "DRAG", "STATUS"
            ),
            RemoteAction.values().map { it.name }
        )
    }
}
