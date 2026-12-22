package com.rawr.camera.integration

/**
 * Orders native still completions by the journal's publication order
 * (base/single DNG, merged DNG, JPEG). Native writers may complete out of
 * order, so coordinator stores early events per request and only exposes the
 * next journal target. No thread is owned here: the existing completion poll
 * drives both offers and [next].
 */
internal class StillPublicationQueue {
    internal enum class OfferResult { Accepted, Duplicate, NoTarget }

    internal sealed interface Target {
        val name: String

        data class Dng(override val name: String, val merged: Boolean) : Target
        data class Jpeg(override val name: String) : Target
    }

    internal data class DngCompletion(val displayName: String, val success: Boolean, val error: String)

    internal data class JpegCompletion(val success: Boolean, val error: String, val filmFallbackMemory: Boolean)

    internal sealed interface Ready {
        data class Dng(val completion: DngCompletion) : Ready
        data class Jpeg(val completion: JpegCompletion) : Ready
    }

    private class Pending(targets: List<Target>) {
        val order = ArrayDeque<Target>()
        val targetsByName = HashMap<String, Target>()
        var mergedTarget: Target.Dng? = null
        val dng = HashMap<String, DngCompletion>()
        val deliveredDng = HashSet<String>()
        var jpegTarget: Target.Jpeg? = null
        var jpeg: JpegCompletion? = null
        var jpegDelivered = false

        init {
            for (target in targets) {
                order.addLast(target)
                targetsByName[target.name] = target
                when (target) {
                    is Target.Dng -> if (target.merged) mergedTarget = target
                    is Target.Jpeg -> jpegTarget = target
                }
            }
        }
    }

    private val pending = HashMap<Long, Pending>()

    fun begin(requestId: Long, targets: List<Target>) {
        pending[requestId] = Pending(targets)
    }

    /** Adds a DNG target discovered after begin(), e.g. promoted DNG after film-memory JPEG fallback. */
    fun expectFallbackDng(requestId: Long, displayName: String, merged: Boolean): Boolean {
        val p = pending[requestId] ?: return false
        if (p.targetsByName.containsKey(displayName) || displayName in p.deliveredDng) return false
        val target = Target.Dng(displayName, merged)
        p.targetsByName[displayName] = target
        if (merged) p.mergedTarget = target
        // A DNG discovered before the JPEG is published still precedes it.
        val jpegPosition = if (!p.jpegDelivered) p.order.indexOfFirst { it is Target.Jpeg } else -1
        if (jpegPosition >= 0) p.order.add(jpegPosition, target) else p.order.addLast(target)
        return true
    }

    fun offerDng(requestId: Long, completion: DngCompletion): OfferResult {
        val p = pending[requestId] ?: return OfferResult.NoTarget
        val target = p.targetsByName[completion.displayName]?.takeIf { it is Target.Dng }
            ?: (if (!completion.success && completion.displayName == "merged") p.mergedTarget else null)
            ?: return OfferResult.NoTarget
        val name = target.name
        if (name in p.deliveredDng || p.dng.containsKey(name)) return OfferResult.Duplicate
        // Recovery failures may use the literal alias "merged"; normalize it to
        // the journal target so downstream publication and logs see one name.
        p.dng[name] = completion.copy(displayName = name)
        return OfferResult.Accepted
    }

    fun offerJpeg(requestId: Long, completion: JpegCompletion): OfferResult {
        val p = pending[requestId] ?: return OfferResult.NoTarget
        if (p.jpegTarget == null) return OfferResult.NoTarget
        if (p.jpegDelivered || p.jpeg != null) return OfferResult.Duplicate
        p.jpeg = completion
        return OfferResult.Accepted
    }

    fun next(requestId: Long): Ready? {
        val p = pending[requestId] ?: return null
        while (true) {
            val head = p.order.firstOrNull() ?: return null
            when (head) {
                is Target.Dng -> {
                    val completion = p.dng.remove(head.name) ?: return null
                    p.order.removeFirst()
                    p.deliveredDng.add(head.name)
                    return Ready.Dng(completion)
                }
                is Target.Jpeg -> {
                    val completion = p.jpeg ?: return null
                    p.jpeg = null
                    p.order.removeFirst()
                    p.jpegDelivered = true
                    return Ready.Jpeg(completion)
                }
            }
        }
    }

    fun forget(requestId: Long) {
        pending.remove(requestId)
    }
}
