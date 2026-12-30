package com.sickworm.intellij.jugg.project.change

import java.io.File

/** Watches project files and reports normalized change batches. */
interface IFileChangeMonitor : AutoCloseable {
    fun startListen(listener: FileChangesListener)

    /** Ensures asynchronous host writes for [changedFiles] are visible on disk before inspection. */
    fun flushPendingWrites(changedFiles: List<File>) = Unit

    /** Flushes any debounced monitor events immediately so callers observe recent changes. */
    fun flushPendingChanges() = Unit

    override fun close() = Unit
}

/** Receives changed/deleted file paths and monitor overflow signals. */
interface FileChangesListener {
    fun onFileChanges(changedFiles: List<File>, deletedFiles: List<File>)

    fun onOverflow() = Unit
}
