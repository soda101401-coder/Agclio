import { constants } from 'node:fs'
import { open } from 'node:fs/promises'
import { basename, dirname, isAbsolute } from 'node:path'
import { getSystemErrorName } from 'node:util'

const RENAME_NOREPLACE = 1

/** An optional Linux replacement for a link-based publish that reports EXDEV.
 * Keep both names in one already opened directory. The kernel, not a separate
 * access/stat precheck, decides whether the destination is still absent. */
export async function tryPublishSameDirectoryAfterExdev(
  from        ,
  to        ,
  linkError         ,
)                   {
  if (process.platform !== 'linux' ||
      (linkError                                )?.code !== 'EXDEV' ||
      from === to || !isAbsolute(from) || !isAbsolute(to) ||
      dirname(from) !== dirname(to)) return false

  // Loading this optional platform entry point must not affect normal link
  // publication, or silently downgrade to an overwriting rename on musl.
  let rename
  let errno
  try {
    const koffi = (await import('koffi')).default
    const lib = koffi.load('libc.so.6')
    rename = lib.func('int renameat2(int, const char *, int, const char *, unsigned int)')
    errno = () => koffi.errno()
  } catch {
    return false
  }

  const parent = await open(dirname(to), constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW)
  try {
    if (rename(parent.fd, basename(from), parent.fd, basename(to), RENAME_NOREPLACE) === 0) return true
    const err = -errno()
    const code = err < 0 ? getSystemErrorName(err) : 'EIO'
    if (code === 'EXDEV' || code === 'ENOSYS' || code === 'ENOTSUP' || code === 'EOPNOTSUPP' || code === 'EINVAL') return false
    throw Object.assign(new Error(`renameat2 ${code}: '${from}' -> '${to}'`), {
      code, errno: err, syscall: 'renameat2', path: from, dest: to,
    })
  } finally {
    // This descriptor is read-only. The caller retains its existing parent fsync.
    // A close error must not report an already completed publish as failed.
    await parent.close().catch(() => undefined)
  }
}
