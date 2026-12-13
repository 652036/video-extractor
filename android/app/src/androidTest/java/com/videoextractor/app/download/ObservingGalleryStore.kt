package com.videoextractor.app.download

import android.content.Context
import com.videoextractor.app.core.IsoBmffValidator
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Test decorator over [AndroidMediaStoreGalleryStore] (via [GalleryStore]) that exposes
 * deterministic synchronization hooks for open, stream write/flush, ISO-BMFF validation,
 * completion, and cleanup without altering production MediaStore behavior.
 */
internal class ObservingGalleryStore(
    private val delegate: GalleryStore,
    private val onOpen: (MediaDownloader.OutputTarget?) -> Unit = {},
    private val onWrite: (Int) -> Unit = {},
    private val onFlush: () -> Unit = {},
    private val onValidateIsoBmff: (
        MediaDownloader.OutputTarget,
        Long,
        IsoBmffValidator.ValidationResult,
    ) -> Unit = { _, _, _ -> },
    private val onMarkComplete: (MediaDownloader.OutputTarget, String) -> Unit = { _, _ -> },
    private val onCleanup: (MediaDownloader.OutputTarget) -> Unit = {},
) : GalleryStore {
    constructor(
        context: Context,
        onOpen: (MediaDownloader.OutputTarget?) -> Unit = {},
        onWrite: (Int) -> Unit = {},
        onFlush: () -> Unit = {},
        onValidateIsoBmff: (
            MediaDownloader.OutputTarget,
            Long,
            IsoBmffValidator.ValidationResult,
        ) -> Unit = { _, _, _ -> },
        onMarkComplete: (MediaDownloader.OutputTarget, String) -> Unit = { _, _ -> },
        onCleanup: (MediaDownloader.OutputTarget) -> Unit = {},
    ) : this(
        delegate = AndroidMediaStoreGalleryStore(context),
        onOpen = onOpen,
        onWrite = onWrite,
        onFlush = onFlush,
        onValidateIsoBmff = onValidateIsoBmff,
        onMarkComplete = onMarkComplete,
        onCleanup = onCleanup,
    )

    val openCount = AtomicInteger(0)
    val writeCallCount = AtomicInteger(0)
    val flushCount = AtomicInteger(0)
    val validateCount = AtomicInteger(0)
    val markCompleteCount = AtomicInteger(0)
    val cleanupCount = AtomicInteger(0)
    val openedTargets = CopyOnWriteArrayList<MediaDownloader.OutputTarget>()
    val lastValidationResult = AtomicReference<IsoBmffValidator.ValidationResult?>(null)

    override fun open(displayName: String, mimeType: String): MediaDownloader.OutputTarget? {
        openCount.incrementAndGet()
        val target = delegate.open(displayName, mimeType)
        if (target == null) {
            onOpen(null)
            return null
        }
        val wrappedStream = ObservingOutputStream(
            delegate = target.stream,
            onWrite = { count ->
                writeCallCount.incrementAndGet()
                onWrite(count)
            },
            onFlush = {
                flushCount.incrementAndGet()
                onFlush()
            },
        )
        val wrappedTarget = target.copy(
            stream = wrappedStream,
            cleanup = {
                try {
                    target.cleanup()
                } finally {
                    cleanupCount.incrementAndGet()
                    onCleanup(target)
                }
            },
        )
        openedTargets.add(wrappedTarget)
        onOpen(wrappedTarget)
        return wrappedTarget
    }

    override fun validateIsoBmff(
        target: MediaDownloader.OutputTarget,
        expectedLength: Long,
    ): IsoBmffValidator.ValidationResult {
        validateCount.incrementAndGet()
        val result = delegate.validateIsoBmff(target, expectedLength)
        lastValidationResult.set(result)
        onValidateIsoBmff(target, expectedLength, result)
        return result
    }

    override fun markComplete(target: MediaDownloader.OutputTarget, mimeType: String) {
        markCompleteCount.incrementAndGet()
        delegate.markComplete(target, mimeType)
        onMarkComplete(target, mimeType)
    }

    private class ObservingOutputStream(
        private val delegate: OutputStream,
        private val onWrite: (Int) -> Unit,
        private val onFlush: () -> Unit,
    ) : OutputStream() {
        override fun write(b: Int) {
            delegate.write(b)
            onWrite(1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            onWrite(len)
        }

        override fun flush() {
            delegate.flush()
            onFlush()
        }

        override fun close() {
            delegate.close()
        }
    }
}
