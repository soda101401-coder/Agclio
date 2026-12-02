package ai.antigem.data.local

import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.nio.file.Path

internal fun syncDirectory(path: Path) {
    val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
    val fd = Os.open(path.toString(), flags, 0)
    try {
        if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) {
            throw IOException("Expected a directory: $path")
        }
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}
