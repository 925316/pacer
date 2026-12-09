package org.pacer.motion

/**
 * Snapshot-style undo/redo stack. T is the whole immutable state of an edit session.
 *
 * The pointer invariant is [entries]: `entries[cursor]` is ALWAYS the current state. That is
 * what makes [undo]/[redo] symmetrical: undo just walks the pointer left and returns the new
 * current state, redo walks it right. Nothing is ever mutated in place, so a caller can hand
 * out [undo] results freely without them ever changing underfoot.
 *
 * Deliberately in-memory and not persisted: undo is a "this editing session" affordance, not
 * part of the route. Restarting or reopening the page starts from a fresh [reset].
 *
 * Pure Kotlin, no Android types, so it is unit-testable on the JVM.
 */
class UndoStack<T>(private val capacity: Int = 50) {

    private val entries = ArrayList<T>()
    private var cursor = -1

    /** True when there is a previous snapshot to go back to (never on an empty/fresh stack). */
    val canUndo: Boolean get() = cursor > 0

    /** True when an undone snapshot is still available to move forward to. */
    val canRedo: Boolean get() = cursor < entries.size - 1

    /**
     * Establish a baseline and drop all history. Call after loading/switching the underlying
     * data so undo never jumps to a state from before the switch.
     */
    fun reset(current: T) {
        entries.clear()
        entries.add(current)
        cursor = 0
    }

    /**
     * Record a new current state. Any redo tail is discarded first, then the state is appended
     * and the cursor moves to it. When the capacity is exceeded the OLDEST entry is evicted; the
     * cursor is recomputed against the new size so it still points at "current" (size - 1).
     */
    fun push(snapshot: T) {
        while (entries.size > cursor + 1) entries.removeAt(entries.size - 1)
        entries.add(snapshot)
        if (entries.size > capacity) entries.removeAt(0)
        cursor = entries.size - 1
    }

    /** Step back one state and return it, or null when [canUndo] is false. */
    fun undo(): T? = if (canUndo) entries[--cursor] else null

    /** Step forward one state and return it, or null when [canRedo] is false. */
    fun redo(): T? = if (canRedo) entries[++cursor] else null
}
