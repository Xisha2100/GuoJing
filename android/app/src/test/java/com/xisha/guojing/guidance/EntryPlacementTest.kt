package com.xisha.guojing.guidance

import org.junit.Assert.assertEquals
import org.junit.Test

class EntryPlacementTest {
    private val portrait = EntryArea(400, 800, 100, 60, 10)

    @Test
    fun dragging_is_relative_and_clamped_to_keep_the_whole_entry_inside_the_safe_area() {
        val start = EntryDock(right = true, vertical = 0.5f)
        assertEquals(EntryPosition(290, 370), portrait.position(start))
        assertEquals(EntryPosition(200, 400), portrait.move(start, -90f, 30f))
        assertEquals(EntryPosition(10, 10), portrait.move(start, -600f, -1000f))
        assertEquals(EntryPosition(290, 730), portrait.move(start, 500f, 1000f))
    }

    @Test
    fun closest_edge_and_relative_height_survive_rotation_and_font_size_changes() {
        val start = EntryDock()
        val left = portrait.snap(EntryPosition(149, 550), start)
        assertEquals(EntryDock(right = false, vertical = 0.75f), left)
        val landscape = EntryArea(800, 400, 140, 80, 10)
        assertEquals(EntryPosition(10, 235), landscape.position(left))
        val right = landscape.snap(EntryPosition(360, 310), left)
        assertEquals(EntryPosition(290, 730), portrait.position(right))
    }

    @Test
    fun tiny_displays_shrink_the_margin_and_keep_the_previous_edge_when_there_is_no_travel() {
        val start = EntryDock(right = false, vertical = 0.75f)
        val compact = EntryArea(108, 65, 100, 80, 10)
        val point = compact.move(start, 50f, 50f)
        assertEquals(EntryPosition(4, 0), point)
        assertEquals(start, compact.snap(point, start))
    }
}
