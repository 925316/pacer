package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UndoStackTest {

    @Test
    fun `fresh stack has nothing to undo or redo`() {
        val stack = UndoStack<Int>()
        assertFalse(stack.canUndo)
        assertFalse(stack.canRedo)
        assertNull(stack.undo())
        assertNull(stack.redo())
    }

    @Test
    fun `reset establishes a baseline that cannot be undone past`() {
        val stack = UndoStack<String>()
        stack.reset("base")
        assertFalse(stack.canUndo)
        assertFalse(stack.canRedo)
        assertNull(stack.undo())
        assertNull(stack.redo())
    }

    @Test
    fun `push then undo walks back one snapshot at a time to the baseline`() {
        val stack = UndoStack<Int>()
        stack.reset(0)
        stack.push(1)
        stack.push(2)
        // Current is 2; undo returns the PREVIOUS state, 1.
        assertEquals(1, stack.undo())
        assertEquals(0, stack.undo())
        assertFalse(stack.canUndo)
        assertNull(stack.undo())
    }

    @Test
    fun `redo restores undone states and stops at the newest`() {
        val stack = UndoStack<Int>()
        stack.reset(0)
        stack.push(1)
        stack.push(2)
        assertEquals(1, stack.undo())
        assertEquals(2, stack.redo())
        assertFalse(stack.canRedo)
        assertNull(stack.redo())
    }

    @Test
    fun `push after undo discards the redo tail`() {
        val stack = UndoStack<Int>()
        stack.reset(0)
        stack.push(1)
        stack.push(2)
        assertEquals(1, stack.undo()) // now at 1, redo tail holds 2
        stack.push(9)                 // 2 is discarded, new current is 9
        assertFalse(stack.canRedo)
        assertNull(stack.redo())
        assertEquals(1, stack.undo()) // previous is 1
        assertEquals(0, stack.undo()) // then the baseline
        assertFalse(stack.canUndo)
    }

    @Test
    fun `capacity eviction drops the oldest and keeps the cursor on the current state`() {
        val stack = UndoStack<Int>(capacity = 3)
        stack.reset(0)   // [0]
        stack.push(1)    // [0,1]
        stack.push(2)    // [0,1,2]
        stack.push(3)    // [1,2,3], oldest (0) evicted; current is 3
        // Current state must still be 3, so the first undo returns 2.
        assertEquals(2, stack.undo())
        assertEquals(1, stack.undo())
        assertFalse(stack.canUndo) // 1 is now the oldest = baseline, cannot go further
        assertNull(stack.undo())
    }

    @Test
    fun `reset clears all history`() {
        val stack = UndoStack<Int>()
        stack.reset(0)
        stack.push(1)
        stack.push(2)
        stack.undo()
        stack.reset(100)
        assertFalse(stack.canUndo)
        assertFalse(stack.canRedo)
        assertNull(stack.undo())
        assertNull(stack.redo())
    }

    @Test
    fun `works with snapshot list payloads`() {
        val stack = UndoStack<List<Int>>()
        stack.reset(listOf(0))
        stack.push(listOf(0, 1))
        stack.push(listOf(0, 1, 2))
        assertEquals(listOf(0, 1), stack.undo())
        assertEquals(listOf(0), stack.undo())
        assertFalse(stack.canUndo)
        assertEquals(listOf(0, 1), stack.redo())
    }
}
