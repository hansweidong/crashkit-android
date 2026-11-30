package com.yj.crashkit.internal

import com.yj.crashkit.util.KitLog
import java.io.File

/**
 * `1.4.10` 起默认 dump 目录从 `cacheDir/crash` 搬到 `noBackupFilesDir/crashkit`。
 *
 * cache 会被系统在存储紧张时清掉，也会被 Files by Google「清理垃圾」、传音 Phone Master、
 * 小米清理等工具一键清空。pending、ExitInfo 游标、ANR 去重标记都在里面：清掉后待补报的崩溃丢失，
 * 游标归零还会把历史 ANR 再报一遍。
 *
 * 迁移只在启动时同步做一次，只搬「还有用的」：pending json、它们引用的 dump / log、
 * 控制文件和遗留的 native dump。其余旧 dump 已经报过了，直接删。
 * 主进程的旧目录下还挂着子进程的分段目录，那些留给子进程自己下次启动时搬，主进程不碰。
 */
internal object DumpDirMigration {
    private const val TAG = "DumpDirMigration"

    private val CONTROL_FILES = listOf(
        CrashFiles.NATIVE_CRASH_DUMP,
        "anr_marks.txt",
        "exitinfo_cursor.txt",
        NativeSession.FILE,
    )

    /**
     * @param subDirsAreOtherProcesses 主进程为 true：旧目录下除 `pending` 外的子目录是其它进程的。
     * @return 搬过去的 pending 条数
     */
    fun migrate(oldDir: File, newDir: File, subDirsAreOtherProcesses: Boolean): Int {
        if (!oldDir.isDirectory || oldDir.absolutePath == newDir.absolutePath) {
            return 0
        }
        if (!newDir.exists() && !newDir.mkdirs()) {
            KitLog.e(TAG, "mkdir $newDir failed")
            return 0
        }
        var moved = 0
        try {
            val oldPending = File(oldDir, CrashFiles.PENDING_DIR)
            val newPending = File(newDir, CrashFiles.PENDING_DIR)
            val referenced = HashSet<String>()
            val pendingFiles = oldPending.listFiles().orEmpty().filter { it.isFile }
            if (pendingFiles.isNotEmpty() && !newPending.exists()) {
                newPending.mkdirs()
            }
            for (f in pendingFiles) {
                referenced.addAll(PendingStore.referencedNames(f))
                if (move(f, File(newPending, f.name))) {
                    moved++
                }
            }
            for (child in oldDir.listFiles().orEmpty()) {
                if (!child.isFile) {
                    continue
                }
                if (child.name in referenced || child.name in CONTROL_FILES) {
                    move(child, File(newDir, child.name))
                } else {
                    child.delete()
                }
            }
            oldPending.delete()
            if (!subDirsAreOtherProcesses) {
                deleteTree(oldDir)
            } else {
                // 子进程都搬完以后才会空，空了顺手删掉
                oldDir.delete()
            }
            KitLog.i(TAG, "migrated pending=$moved from $oldDir to $newDir")
        } catch (t: Throwable) {
            KitLog.e(TAG, "migrate", t)
        }
        return moved
    }

    private fun move(src: File, dest: File): Boolean {
        if (dest.exists()) {
            // 新目录已有同名（不该发生），保留新的
            src.delete()
            return false
        }
        if (src.renameTo(dest)) {
            return true
        }
        return try {
            src.copyTo(dest, overwrite = false)
            src.delete()
            true
        } catch (t: Throwable) {
            KitLog.w(TAG, "move ${src.name}", t)
            false
        }
    }

    private fun deleteTree(dir: File) {
        try {
            dir.deleteRecursively()
        } catch (_: Throwable) {
        }
    }
}
