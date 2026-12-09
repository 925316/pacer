package org.pacer.motion

import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Lifecycle of a single listener registration, modelled as three states so that a
 * registration cancelled *before it ever delivered* can never deliver afterwards.
 *
 * This closes the "register then immediately remove still receives a callback" race
 * (a cheap thing a target app can probe for): a sink that has been [cancel]led is
 * rejected at delivery time even if a delivery snapshot was already taken.
 *
 * PENDING  - registered, no delivery yet
 * ACTIVE   - at least one delivery has happened (it is a live, working registration)
 * CANCELLED- removed; must never be delivered to again
 */
class RegistrationGate {

    enum class State { PENDING, ACTIVE, CANCELLED }

    private val state = AtomicReference(State.PENDING)

    /** PENDING -> ACTIVE after the first successful delivery; other states unchanged. */
    fun commit() {
        state.compareAndSet(State.PENDING, State.ACTIVE)
    }

    /** Marks the registration removed; it will no longer accept a delivery. */
    fun cancel() {
        state.set(State.CANCELLED)
    }

    fun isCancelled(): Boolean = state.get() == State.CANCELLED

    fun isActive(): Boolean = state.get() == State.ACTIVE

    /** True while the registration may still receive a delivery (PENDING or ACTIVE). */
    fun accepts(): Boolean = state.get() != State.CANCELLED
}

/**
 * A set of live sinks with per-sink [RegistrationGate]s, shared by the SDK pumps.
 *
 * Sinks are keyed by identity (two listeners are distinct even if equal), a cancelled
 * sink stops receiving immediately, and a cancelled entry is pruned on the next delivery.
 * Delivery is [deliver]-driven so each pump does not reimplement the gate checks.
 */
class SinkRegistry<T : Any> {

    private class Entry<T : Any>(val sink: T) {
        val gate = RegistrationGate()
    }

    private val entries = Collections.synchronizedMap(IdentityHashMap<T, Entry<T>>())

    /** Adds [sink]; returns false if it was already present. Starts it in PENDING. */
    fun add(sink: T): Boolean = synchronized(entries) {
        if (entries.containsKey(sink)) return false
        entries[sink] = Entry(sink)
        true
    }

    /** Cancels [sink] so it can no longer receive a delivery (in-flight or future). */
    fun cancel(sink: T) {
        synchronized(entries) { entries[sink]?.gate?.cancel() }
    }

    /** Cancels then drops [sink]. */
    fun remove(sink: T) {
        synchronized(entries) {
            entries[sink]?.gate?.cancel()
            entries.remove(sink)
        }
    }

    fun isEmpty(): Boolean = synchronized(entries) { entries.isEmpty() }

    fun size(): Int = synchronized(entries) { entries.size }

    /** Current live sinks (excluding ones already cancelled by an in-flight [remove]). */
    fun snapshot(): List<T> = synchronized(entries) { entries.keys.toList() }

    /**
     * Delivers to every non-cancelled sink, committing each from PENDING to ACTIVE on its
     * first delivery, and pruning entries that were cancelled before this call.
     */
    fun deliver(action: (T) -> Unit) {
        val list = synchronized(entries) { entries.values.toList() }
        for (e in list) {
            if (e.gate.isCancelled()) {
                synchronized(entries) { entries.remove(e.sink, e) }
                continue
            }
            e.gate.commit()
            action(e.sink)
        }
    }
}
